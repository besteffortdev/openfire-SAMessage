package com.igniterealtime.openfire.plugin.samessage.net;

import com.igniterealtime.openfire.plugin.samessage.LogSafe;
import com.igniterealtime.openfire.plugin.samessage.cot.CotEvent;
import com.igniterealtime.openfire.plugin.samessage.cot.GeoChatMessage;
import com.igniterealtime.openfire.plugin.samessage.cot.TakControl;
import com.igniterealtime.openfire.plugin.samessage.cot.TakFrame;
import com.igniterealtime.openfire.plugin.samessage.cot.TakMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Chooses the TAK protocol version to transmit at: the highest one every peer heard recently can
 * decode, so one XML-only client moves the whole segment to XML. Also builds our own announcement.
 */
public class ProtocolNegotiator {

    private static final Logger Log = LoggerFactory.getLogger(ProtocolNegotiator.class);

    /** Versions this bridge can decode. Version 0 (XML) is mandatory for everyone and implicit. */
    public static final int OUR_MIN_VERSION = 1;
    public static final int OUR_MAX_VERSION = 1;

    /** A peer is forgotten after this many silent announcement intervals; tolerates two lost beacons. */
    private static final int PEER_TIMEOUT_MULTIPLIER = 3;

    /** Most peers tracked at once, since every new UID counts as one; a new peer is ignored when full. */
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

    /** Applies the {@code protocolVersion} setting: "auto", "0" or "1"; anything else means auto. */
    public void setProtocolVersion(String setting) {
        if (setting == null || setting.isBlank() || "auto".equalsIgnoreCase(setting.trim())) {
            forcedVersion = -1;
            return;
        }
        try {
            int v = Integer.parseInt(setting.trim());
            forcedVersion = (v == TakFrame.VERSION_XML || v == TakFrame.VERSION_PROTOBUF) ? v : -1;
        } catch (NumberFormatException notANumber) {
            forcedVersion = -1;
        }
        if (forcedVersion < 0) Log.warn("unrecognised protocolVersion '{}'; negotiating automatically", setting);
    }

    public void setAnnounceIntervalSeconds(int seconds) {
        this.announceIntervalSeconds = Math.max(1, seconds);
    }

    /**
     * Records what a received frame says about its sender. Every frame counts, not just announcements:
     * a sender's framing shows what it can produce.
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

        peers.put(uid, new Peer(capabilityOf(peers.get(uid), frame, uid), System.currentTimeMillis()));
    }

    /**
     * What a peer that sent no announcement can decode: what it announced before, or else what its
     * framing shows. Guessing low wastes bytes, guessing high loses messages, so XML means XML-only.
     */
    private static TakControl capabilityOf(Peer known, TakFrame.Decoded frame, String uid) {
        if (known != null) return known.control();
        if (frame.version() == TakFrame.VERSION_XML) return XmlOnly.forUid(uid);
        return new TakControl(1, 1, uid);
    }

    /** The capability of a peer that has only sent XML; a plain TakControl reads a zero version as 1. */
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
     * The version to transmit at now: the highest every live peer can decode, capped at ours. With no
     * peers heard yet, protobuf.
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

    /** Live peers and the version ranges they claim. */
    public Map<String, String> peerVersions() {
        expire();
        Map<String, String> out = new LinkedHashMap<>();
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

    /** Whether a frame from this UID may be recorded: always for a known peer, for a new one only below the cap. */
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
     * The stable contact UID behind a frame. A chat event's own uid is unique per message, so the
     * sender's UID is taken out of it; otherwise every message would count as a new peer.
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
