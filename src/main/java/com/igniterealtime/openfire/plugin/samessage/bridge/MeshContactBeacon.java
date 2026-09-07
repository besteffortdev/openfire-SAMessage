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
 * Announces XMPP users onto the mesh as ATAK contacts, so an operator's client has someone to hold
 * a one-to-one conversation with.
 *
 * <h2>Why a contact is required</h2>
 * A team conversation exists because the team exists, so a message into one displays even from a
 * sender the receiving client has never heard of — which is why bridged rooms worked long before
 * any of this. A private conversation is <em>with a person</em>, and ATAK will not open one for a
 * UID that is not in its contact list. Contacts come from situational-awareness beacons and from
 * nothing else, so without this the private path is silently one-way: the message is transmitted,
 * correctly addressed, and dropped on arrival.
 *
 * <h2>What this costs, and the bargain it strikes</h2>
 * The original design refused to beacon XMPP users at all, on the grounds that accounts have no
 * position and the radio link should not carry recurring traffic for them. That reasoning still
 * holds for the whole account directory, so this beacons only users who are <em>actually in a
 * conversation</em> — {@link #markActive} is called when a private message crosses in either
 * direction, and a user stops being announced once they have been quiet for
 * {@code activeTtlSeconds}. Traffic is therefore proportional to conversations in progress rather
 * than to the size of the server.
 *
 * <p>Beacons carry no position, exactly as an ATAK client with no GPS fix does. They are still map
 * markers — on a mesh a contact and a marker are the same object, and no CoT type or detail
 * separates them — which is why {@link SAMessageProperties#MESH_TEAM} puts them on their own team:
 * an operator can then hide that team in ATAK's overlay manager and keep the contacts without the
 * icons.</p>
 */
public class MeshContactBeacon {

    private static final Logger Log = LoggerFactory.getLogger(MeshContactBeacon.class);

    /** Friendly ground unit — the only family ATAK accepts as a contact. */
    private static final String TYPE_CONTACT = "a-f-G-U-C";

    /**
     * What we advertise when there is no unicast listener to point at. ATAK's form for "reachable
     * only through a server", which on a mesh means not reachable at all — the operator's reply
     * will have nowhere to go, so the listener failing to bind degrades private chat to one-way
     * rather than breaking the contact entirely.
     */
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
     * Records that a user is in a private conversation and should be visible to operators.
     *
     * <p>Called for both directions. The outbound case is the one that matters for a first
     * message: the contact has to exist before the GeoChat carrying it is parsed, so the beacon
     * goes out ahead of the message rather than on the next scheduled sweep.</p>
     */
    public void markActive(JID user) {
        if (user == null || !isEnabled()) return;
        JID bare = user.asBareJID();

        boolean isNew = active.put(bare, System.currentTimeMillis()) == null;
        if (isNew) {
            if (active.size() > MAX_ANNOUNCED) {
                // Drop the newcomer rather than an established conversation: the cap is a
                // safety valve, and silently unannouncing someone mid-conversation is worse.
                active.remove(bare);
                Log.warn("not announcing {} on the mesh: already announcing {} users",
                    bare, MAX_ANNOUNCED);
                return;
            }
            Log.info("announcing {} on the mesh as an ATAK contact", bare);
            send(bare, staleSeconds);
        }
    }

    /**
     * Re-announces every active user and forgets those who have gone quiet.
     *
     * <p>Runs on the plugin scheduler. ATAK expires a contact at its {@code stale} time, so this
     * has to run comfortably more often than {@link #staleSeconds} or contacts flicker.</p>
     */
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

    public int announcedCount() {
        return active.size();
    }

    public Stats stats() {
        return new Stats(isEnabled(), active.size(), team, endpoint(), beacons.get(), failures.get());
    }

    public record Stats(boolean enabled, int announced, String team, String endpoint,
                        long beacons, long failures) {
    }

    // ── the wire ────────────────────────────────────────────────────────────────

    private String endpoint() {
        UnicastCotServer server = unicast;
        String advertised = server == null ? null : server.advertisedEndpoint();
        return advertised == null ? NO_ENDPOINT : advertised;
    }

    private void send(JID user, int stale) {
        try {
            CotEvent event = contactEvent(user, stale);
            // Our own beacon must be recognised if it echoes back, or the bridge would list its
            // own users as mesh contacts and inject them into rooms as occupants.
            loopGuard.remember(event.uid);

            byte[] payload = TakFrame.encode(negotiator.negotiatedVersion(), TakMessage.of(event));
            if (payload.length == 0 || !transport.send(MulticastTransport.Channel.SA, payload)) {
                failures.incrementAndGet();
                return;
            }
            beacons.incrementAndGet();
        } catch (Exception e) {
            failures.incrementAndGet();
            Log.warn("could not beacon {} onto the mesh: {}", user, e.getMessage());
        }
    }

    /**
     * Builds the situational-awareness event that makes one XMPP user a contact.
     *
     * <p>The UID and callsign come from {@link GeoChatEgress} rather than being derived here.
     * They have to be byte-identical to the ones its private messages carry — ATAK ties an
     * incoming GeoChat to a conversation by the sender's UID, so a beacon announcing a different
     * UID would create a contact that never receives anything.</p>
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
        // No position, and none invented. An ATAK client with no GPS fix beacons exactly this, so
        // it is a shape the receiving client already handles.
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

        // Honest self-identification: an operator inspecting the contact sees a gateway rather
        // than being misled into thinking there is a person with a device out there.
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
