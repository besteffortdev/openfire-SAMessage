package com.igniterealtime.openfire.plugin.samessage.bridge;

import com.igniterealtime.openfire.plugin.samessage.SAMessageProperties;
import com.igniterealtime.openfire.plugin.samessage.cot.CotEvent;
import com.igniterealtime.openfire.plugin.samessage.cot.CotXml;
import com.igniterealtime.openfire.plugin.samessage.cot.GeoChatMessage;
import com.igniterealtime.openfire.plugin.samessage.cot.TakFrame;
import com.igniterealtime.openfire.plugin.samessage.cot.TakMessage;
import com.igniterealtime.openfire.plugin.samessage.net.MulticastTransport;
import com.igniterealtime.openfire.plugin.samessage.net.ProtocolNegotiator;
import com.igniterealtime.openfire.plugin.samessage.net.UnicastCotServer;
import org.dom4j.DocumentHelper;
import org.dom4j.Element;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.xmpp.packet.JID;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Announces XMPP users on the mesh as ATAK contacts while they are in a private conversation. ATAK
 * opens a private conversation only with a known contact, so without this an operator cannot reply.
 * Beacons carry no position and go out only for users who have chatted within the active TTL.
 */
public class MeshContactBeacon {

    private static final Logger Log = LoggerFactory.getLogger(MeshContactBeacon.class);

    /** Friendly ground unit — the only family ATAK accepts as a contact. */
    private static final String TYPE_CONTACT = "a-f-G-U-C";

    /** ATAK's "reachable only through a server" endpoint, advertised when there is no unicast listener. */
    private static final String NO_ENDPOINT = "*:-1:stcp";

    /** Ceiling on simultaneously announced users, so a busy server cannot flood the segment. */
    private static final int MAX_ANNOUNCED = 200;

    private final MulticastTransport transport;
    private final ProtocolNegotiator negotiator;
    private final GeoChatEgress egress;
    private final LoopGuard loopGuard;

    /** Bare JID → when that user was last part of a private conversation. */
    private final Map<JID, Long> active = new ConcurrentHashMap<>();

    private volatile UnicastCotServer unicast;
    private volatile String team = "White";
    private volatile String role = "Team Member";
    private volatile int staleSeconds = 180;
    private volatile int activeTtlSeconds = 900;
    /** Injected rather than read from properties so the event builder stays unit-testable. */
    private volatile String flowTag = "Openfire-SAMessage";

    private final AtomicLong beacons = new AtomicLong();
    private final AtomicLong failures = new AtomicLong();

    public MeshContactBeacon(MulticastTransport transport, ProtocolNegotiator negotiator,
                             GeoChatEgress egress, LoopGuard loopGuard) {
        this.transport = transport;
        this.negotiator = negotiator;
        this.egress = egress;
        this.loopGuard = loopGuard;
    }

    public void configure(String team, String role, int staleSeconds, int activeTtlSeconds,
                          String flowTag) {
        if (team != null && !team.isBlank()) this.team = team.strip();
        if (role != null && !role.isBlank()) this.role = role.strip();
        if (staleSeconds > 0) this.staleSeconds = staleSeconds;
        if (activeTtlSeconds > 0) this.activeTtlSeconds = activeTtlSeconds;
        if (flowTag != null && !flowTag.isBlank()) this.flowTag = flowTag.strip();
    }

    /** The listener whose address is advertised; null means private replies cannot be delivered. */
    public void setUnicastServer(UnicastCotServer unicast) {
        this.unicast = unicast;
    }

    public boolean isEnabled() {
        return SAMessageProperties.MESH_PRESENCE.getValue();
    }

    /**
     * Records that a user is in a private conversation. A newly active user is beaconed at once, so
     * the contact exists before the first message reaches the operator.
     */
    public void markActive(JID user) {
        if (user == null || !isEnabled()) return;
        JID bare = user.asBareJID();

        boolean isNew = active.put(bare, System.currentTimeMillis()) == null;
        if (isNew) {
            if (active.size() > MAX_ANNOUNCED) {
                // Refuse the newcomer: unannouncing someone mid-conversation would be worse.
                active.remove(bare);
                Log.warn("not announcing {} on the mesh: already announcing {} users",
                    bare, MAX_ANNOUNCED);
                return;
            }
            Log.info("announcing {} on the mesh as an ATAK contact", bare);
            send(bare, staleSeconds);
        }
    }

    /** Re-announces every active user and expires those who have gone quiet. Runs on the scheduler. */
    public void beacon() {
        if (!isEnabled()) {
            if (!active.isEmpty()) withdrawAll();
            return;
        }
        long now = System.currentTimeMillis();
        long expiry = now - (activeTtlSeconds * 1000L);

        for (Map.Entry<JID, Long> entry : active.entrySet()) {
            if (entry.getValue() < expiry) {
                active.remove(entry.getKey());
                Log.info("no longer announcing {} on the mesh — the conversation has been quiet "
                    + "for {}s", entry.getKey(), activeTtlSeconds);
                send(entry.getKey(), 0);          // stale immediately, so ATAK drops it now
                continue;
            }
            send(entry.getKey(), staleSeconds);
        }
    }

    /** Expires every announced contact. Called on shutdown so operators' lists do not keep ghosts. */
    public void withdrawAll() {
        for (JID user : active.keySet()) {
            send(user, 0);
        }
        active.clear();
    }

    public Stats stats() {
        return new Stats(isEnabled(), active.size(), team, endpoint(), beacons.get(), failures.get());
    }

    public record Stats(boolean enabled, int announced, String team, String endpoint,
                        long beacons, long failures) {
    }

    private String endpoint() {
        UnicastCotServer server = unicast;
        String advertised = server == null ? null : server.advertisedEndpoint();
        return advertised == null ? NO_ENDPOINT : advertised;
    }

    private void send(JID user, int stale) {
        try {
            CotEvent event = contactEvent(user, stale);
            // Recognise our own beacon if it echoes back, or our users would come back as mesh contacts.
            loopGuard.remember(event.uid);

            byte[] payload = TakFrame.encode(negotiator.negotiatedVersion(), TakMessage.of(event));
            if (payload.length == 0 || !transport.send(MulticastTransport.Channel.SA, payload)) {
                failures.incrementAndGet();
                return;
            }
            beacons.incrementAndGet();
        } catch (RuntimeException e) {
            // One user's beacon failing must not stop the others, or the sweep that sends them.
            failures.incrementAndGet();
            Log.warn("could not beacon {} onto the mesh", user, e);
        }
    }

    /**
     * Builds the situational-awareness event that makes one XMPP user a contact. Its UID and callsign
     * come from {@link GeoChatEgress}, so they match the ones the user's private messages carry.
     */
    CotEvent contactEvent(JID user, int stale) {
        String callsign = GeoChatEgress.callsignFor(user);
        String uid = egress.uidFor(user, callsign);
        long now = System.currentTimeMillis();

        CotEvent e = new CotEvent();
        e.type = TYPE_CONTACT;
        e.uid = uid;
        e.how = GeoChatMessage.HOW_HUMAN;
        e.sendTime = now;
        e.startTime = now;
        e.staleTime = now + (stale * 1000L);
        // No position, exactly as an ATAK client with no GPS fix beacons.
        e.lat = 0d;
        e.lon = 0d;
        e.hae = CotEvent.UNKNOWN;
        e.ce = CotEvent.UNKNOWN;
        e.le = CotEvent.UNKNOWN;

        Element detail = DocumentHelper.createElement("detail");
        detail.addElement("uid").addAttribute("Droid", callsign);

        Element contact = detail.addElement("contact");
        contact.addAttribute("endpoint", endpoint());
        contact.addAttribute("callsign", callsign);

        Element group = detail.addElement("__group");
        group.addAttribute("name", team);
        group.addAttribute("role", role);

        // Identifies the contact as a gateway rather than a person with a device.
        Element takv = detail.addElement("takv");
        takv.addAttribute("device", "Openfire");
        takv.addAttribute("platform", flowTag);
        takv.addAttribute("os", System.getProperty("os.name", "unknown"));
        takv.addAttribute("version", "1");

        if (!flowTag.isEmpty()) {
            detail.addElement("_flow-tags_").addAttribute(flowTag, CotXml.formatTime(now));
        }

        e.detail = detail;
        return e;
    }
}
