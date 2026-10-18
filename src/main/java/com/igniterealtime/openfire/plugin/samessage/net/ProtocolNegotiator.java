package com.igniterealtime.openfire.plugin.samessage.net;

import com.igniterealtime.openfire.plugin.samessage.LogSafe;
import com.igniterealtime.openfire.plugin.samessage.cot.CotEvent;
import com.igniterealtime.openfire.plugin.samessage.cot.GeoChatMessage;
import com.igniterealtime.openfire.plugin.samessage.cot.TakControl;
import com.igniterealtime.openfire.plugin.samessage.cot.TakFrame;
import com.igniterealtime.openfire.plugin.samessage.cot.TakMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Works out which TAK protocol version to transmit at, and announces our own capability.
 *
 * <p>On a mesh there is no server to negotiate with, so the protocol is consensual: everyone
 * broadcasts a {@link TakControl} at least once a minute saying what they can decode, and a sender
 * transmits at the highest version <em>every</em> peer it knows about supports. One old
 * XML-only client on the segment therefore drags the whole group down to XML — which is the
 * intended behaviour, and the reason this class exists rather than the bridge simply always
 * sending protobuf.</p>
 *
 * <p>Peers are forgotten after {@link #PEER_TIMEOUT_MULTIPLIER} missed announcements so that a
 * client which has left for good does not pin the segment to XML forever.</p>
 */
public class ProtocolNegotiator {

    private static final Logger Log = LoggerFactory.getLogger(ProtocolNegotiator.class);

    /** Versions this bridge can decode. Version 0 (XML) is mandatory for everyone and implicit. */
    public static final int OUR_MIN_VERSION = 1;
    public static final int OUR_MAX_VERSION = 1;

    /**
     * A peer is dropped after this many announcement intervals of silence. Three tolerates two
     * lost beacons — ordinary on a radio link — without holding a departed client against us
     * indefinitely.
     */
    private static final int PEER_TIMEOUT_MULTIPLIER = 3;

    /**
     * Most peers tracked at once. Every SA beacon with a fresh UID is a "peer", so without a bound
     * a flood of random UIDs grew this map for as long as the timeout window — minutes at line rate.
     * A new peer is ignored when full; at worst that keeps the bridge at protobuf for a real
     * XML-only newcomer until the flood's entries time out.
     */
    static final int MAX_PEERS = 1000;

    private record Peer(TakControl control, long lastSeen) {
    }

    private final Map<String, Peer> peers = new ConcurrentHashMap<>();
    private final String ourUid;

    /** Set when the admin has pinned a version rather than letting it negotiate; -1 means auto. */
    private volatile int forcedVersion = -1;

    private volatile int announceIntervalSeconds = 60;

    public ProtocolNegotiator(String ourUid) {
        this.ourUid = ourUid;
    }

    /**
     * Applies the {@code protocolVersion} setting: "auto", "0" or "1". Anything unrecognised falls
     * back to auto rather than refusing to run.
     */
    public void setProtocolVersion(String setting) {
        if (setting == null || setting.isBlank() || "auto".equalsIgnoreCase(setting.trim())) {
            forcedVersion = -1;
            return;
        }
        try {
            int v = Integer.parseInt(setting.trim());
            forcedVersion = (v == TakFrame.VERSION_XML || v == TakFrame.VERSION_PROTOBUF) ? v : -1;
        } catch (NumberFormatException e) {
            forcedVersion = -1;
        }
        if (forcedVersion < 0) Log.warn("unrecognised protocolVersion '{}'; negotiating automatically", setting);
    }

    public void setAnnounceIntervalSeconds(int seconds) {
        this.announceIntervalSeconds = Math.max(1, seconds);
    }

    /**
     * Records what a received frame tells us about its sender. Every datagram is evidence, not
     * just explicit announcements: a peer that sent decodable protobuf can evidently produce it,
     * and the spec expects announcements to be piggybacked on ordinary traffic anyway.
     */
    public void observe(TakFrame.Decoded frame) {
        if (frame == null || frame.message() == null) return;

        TakControl control = frame.control();
        CotEvent event = frame.event();
        String uid = uidOf(control, event);
        if (uid == null || uid.isEmpty() || uid.equals(ourUid)) return;
        if (!hasRoomFor(uid)) return;

        if (control != null) {
            Peer previous = peers.put(uid, new Peer(control, System.currentTimeMillis()));
            if (previous == null || previous.control().maxVersion() != control.maxVersion()) {
                Log.debug("peer {} announces TAK protocol {}..{}", LogSafe.text(uid), control.minVersion(),
                    control.maxVersion());
            }
            return;
        }

        // No announcement attached. Refresh the peer's timestamp if we already know it; otherwise
        // infer a capability from the framing it used. A version-0 sender might still understand
        // protobuf and simply not have said so — but assuming it does not is the safe direction,
        // since guessing too high loses messages while guessing too low only wastes bytes.
        Peer existing = peers.get(uid);
        TakControl capability = existing != null ? existing.control()
            : frame.version() == TakFrame.VERSION_XML ? XmlOnly.forUid(uid)
            : new TakControl(1, 1, uid);
        peers.put(uid, new Peer(capability, System.currentTimeMillis()));
    }

    /**
     * Stand-in capability for a peer that has only ever sent XML and never announced itself.
     * {@link TakControl} cannot express "version 0 only" — the protocol defines a zero in either
     * version field as meaning 1 — so the two accessors are overridden rather than faked with
     * {@code new TakControl(0, 0, uid)}, which would read back as protobuf support.
     */
    private static final class XmlOnly extends TakControl {
        static XmlOnly forUid(String uid) {
            XmlOnly c = new XmlOnly();
            c.contactUid = uid;
            return c;
        }

        @Override
        public int minVersion() {
            return TakFrame.VERSION_XML;
        }

        @Override
        public int maxVersion() {
            return TakFrame.VERSION_XML;
        }
    }

    /**
     * The version to transmit at right now: the highest every live peer can decode, capped at what
     * we can produce. With no peers heard from yet, protobuf — the segment is presumably modern,
     * and a first message in the wrong format is cheap to correct once announcements arrive.
     */
    public int negotiatedVersion() {
        if (forcedVersion >= 0) return forcedVersion;

        expire();
        int best = OUR_MAX_VERSION;
        for (Peer peer : peers.values()) {
            int peerMax = peer.control().maxVersion();
            if (peerMax < best) best = peerMax;
        }
        return Math.max(TakFrame.VERSION_XML, Math.min(best, OUR_MAX_VERSION));
    }

    /** Our own capability announcement, to broadcast periodically. */
    public TakMessage announcement() {
        return TakMessage.of(new TakControl(OUR_MIN_VERSION, OUR_MAX_VERSION, ourUid));
    }

    /** Live peers and the versions they claim, for the admin console. */
    public Map<String, String> peerVersions() {
        expire();
        Map<String, String> out = new java.util.LinkedHashMap<>();
        for (Map.Entry<String, Peer> e : peers.entrySet()) {
            TakControl c = e.getValue().control();
            out.put(e.getKey(), c.minVersion() + ".." + c.maxVersion());
        }
        return out;
    }

    public int peerCount() {
        expire();
        return peers.size();
    }

    /**
     * Whether a frame from this UID may be recorded: always for a known peer, and for a new one
     * only below {@link #MAX_PEERS}. Expiry runs only once the map looks full, so the ordinary
     * per-datagram path stays a single lookup.
     */
    private boolean hasRoomFor(String uid) {
        if (peers.containsKey(uid) || peers.size() < MAX_PEERS) return true;
        expire();
        return peers.size() < MAX_PEERS;
    }

    private void expire() {
        long cutoff = System.currentTimeMillis()
            - (long) announceIntervalSeconds * PEER_TIMEOUT_MULTIPLIER * 1000L;
        peers.entrySet().removeIf(e -> e.getValue().lastSeen() < cutoff);
    }

    /**
     * The stable contact UID behind a frame.
     *
     * <p>The GeoChat case is the one that matters: a chat event's {@code uid} is the composite
     * {@code GeoChat.<sender>.<room>.<messageId>}, which is unique per message. Using it directly
     * would register a brand-new "peer" for every chat message ever received — an unbounded map,
     * and a negotiated version computed from thousands of phantom peers.</p>
     */
    private static String uidOf(TakControl control, CotEvent event) {
        if (control != null && control.contactUid != null && !control.contactUid.isEmpty()) {
            return control.contactUid;
        }
        if (event == null || event.uid == null) return null;
        if (event.uid.startsWith("GeoChat.")) {
            return GeoChatMessage.senderUidFromEventUid(event.uid);
        }
        return event.uid;
    }
}
