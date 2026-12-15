package com.igniterealtime.openfire.plugin.samessage.bridge;

import com.igniterealtime.openfire.plugin.samessage.LogSafe;
import com.igniterealtime.openfire.plugin.samessage.SAMessageProperties;
import com.igniterealtime.openfire.plugin.samessage.cot.CotEvent;
import com.igniterealtime.openfire.plugin.samessage.cot.CotXml;
import com.igniterealtime.openfire.plugin.samessage.cot.GeoChatMessage;
import com.igniterealtime.openfire.plugin.samessage.cot.TakFrame;
import com.igniterealtime.openfire.plugin.samessage.cot.TakMessage;
import com.igniterealtime.openfire.plugin.samessage.mesh.RelayedIdentities;
import com.igniterealtime.openfire.plugin.samessage.net.MulticastTransport;
import com.igniterealtime.openfire.plugin.samessage.net.ProtocolNegotiator;
import com.igniterealtime.openfire.plugin.samessage.net.UnicastCotServer;
import org.dom4j.DocumentHelper;
import org.dom4j.Element;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.xmpp.packet.JID;

import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * Announces XMPP users on the mesh as ATAK contacts: while they are in a private conversation, and,
 * when switched on, while they occupy a bridged room. Beacons carry no position and go out at the
 * negotiated TAK protocol version, so a protobuf mesh receives them as protobuf. A user who sends as
 * an operator a TAK Server relays is not announced as a contact of their own; while they are in a
 * conversation, that operator's relayed beacon is re-sent with the bridge as its reply address.
 */
public class MeshContactBeacon {

    private static final Logger Log = LoggerFactory.getLogger(MeshContactBeacon.class);

    /** Friendly ground unit — the only family ATAK accepts as a contact. */
    private static final String TYPE_CONTACT = "a-f-G-U-C";

    /** ATAK's "reachable only through a server" endpoint, advertised when there is no unicast listener. */
    private static final String NO_ENDPOINT = "*:-1:stcp";

    /** Ceiling on simultaneously announced users, so a busy server cannot flood the segment. */
    static final int MAX_ANNOUNCED = 200;

    private final MulticastTransport transport;
    private final ProtocolNegotiator negotiator;
    private final GeoChatEgress egress;
    private final LoopGuard loopGuard;

    /** Guards the two announcement sets, so the cap and the withdrawals see one consistent picture. */
    private final Object lock = new Object();

    /** Bare JID → when that user was last part of a private conversation. */
    private final Map<JID, Long> active = new ConcurrentHashMap<>();

    /** Bare JIDs announced because they occupy a bridged room. */
    private final Set<JID> inRooms = ConcurrentHashMap.newKeySet();

    /** Relayed operator UID → when a user last conversed as them; their beacon is re-sent meanwhile. */
    private final Map<String, Long> relayedActive = new ConcurrentHashMap<>();

    /** Relayed operator UID → the {@code time} of the last relayed beacon copied, so an echo of our copy is not copied. */
    private final Map<String, Long> lastCopied = new ConcurrentHashMap<>();

    /** Who occupies a bridged room right now; supplied by the manager, which can see MUC. */
    private volatile Supplier<Collection<JID>> roomOccupants = List::of;

    /** Room occupants refused at the last sync, so a full table is logged when it changes, not every sweep. */
    private int lastRefused;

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

    /** Where the bare JIDs of XMPP users in bridged rooms come from. */
    public void setRoomOccupants(Supplier<Collection<JID>> source) {
        this.roomOccupants = source == null ? List::of : source;
    }

    public boolean isEnabled() {
        return SAMessageProperties.MESH_PRESENCE.getValue();
    }

    /** Whether occupants of bridged rooms are announced too; only ever on top of {@link #isEnabled}. */
    public boolean roomsEnabled() {
        return isEnabled() && SAMessageProperties.MESH_PRESENCE_ROOMS.getValue();
    }

    /** Whether there is a socket to beacon on; until there is, the next sweep announces everyone. */
    boolean onAir() {
        return transport != null && transport.isRunning();
    }

    /**
     * Records that a user is in a private conversation. A newly announced user is beaconed at once,
     * so the contact exists before the first message reaches the operator.
     *
     * @return true if this call beaconed a newly announced user
     */
    public boolean markActive(JID user) {
        if (user == null) return false;
        JID bare = user.asBareJID();
        // Ahead of the switch: a relayed operator's beacon is the TAK Server's, not an announcement.
        RelayedIdentities.Identity relayed = egress.relayedIdentityOf(bare);
        if (relayed != null) return markRelayedActive(relayed);
        if (!isEnabled()) return false;

        synchronized (lock) {
            boolean wasAnnounced = isAnnounced(bare);
            active.put(bare, System.currentTimeMillis());
            if (wasAnnounced) return false;

            if (announced().size() > MAX_ANNOUNCED) {
                // Refuse the newcomer: unannouncing someone mid-conversation would be worse.
                active.remove(bare);
                Log.warn("not announcing {} on the mesh: already announcing {} users",
                    bare, MAX_ANNOUNCED);
                return false;
            }
            Log.info("announcing {} on the mesh as an ATAK contact", bare);
            send(bare, staleSeconds);
            return true;
        }
    }

    /**
     * Records that a user is conversing as a relayed operator. The first time, the operator's latest
     * relayed beacon goes out at once with the bridge as its reply address, so the operator's reply
     * comes here rather than to a TAK Server the mesh cannot reach.
     *
     * @return true if this call sent that beacon
     */
    private boolean markRelayedActive(RelayedIdentities.Identity relayed) {
        if (relayedActive.put(relayed.uid(), System.currentTimeMillis()) != null) return false;
        Log.info("re-sending the relayed beacon of {} with this bridge as its reply address", relayed);
        return copy(relayed.beacon());
    }

    /**
     * Re-sends a beacon a TAK Server just relayed, with the bridge as reply address, if a user is
     * conversing as that operator or is online with the operator's callsign as nickname. Sent
     * straight after the original, so it is the one ATAK keeps.
     */
    public void onRelayedBeacon(CotEvent beacon) {
        if (beacon == null || beacon.uid == null) return;
        // Claimed while the user is online, so the operator can be written to before the user writes.
        JID online = egress.onlineUserFor(beacon.uid);
        if (online != null && relayedActive.put(beacon.uid, System.currentTimeMillis()) == null) {
            Log.info("re-sending the relayed beacon of {} with this bridge as its reply address — {} is online",
                LogSafe.text(beacon.uid), online);
        }
        if (!relayedActive.containsKey(beacon.uid)) return;
        // The same time again is our own copy coming back through the TAK Server.
        Long previous = lastCopied.put(beacon.uid, beacon.sendTime);
        if (previous != null && previous == beacon.sendTime) return;
        copy(beacon);
    }

    /** Whether this relayed operator's beacons are being re-sent with the bridge as reply address. */
    public boolean isCopying(String uid) {
        return uid != null && relayedActive.containsKey(uid);
    }

    /**
     * Stops re-sending this relayed operator's beacons, when the operator is deleted from the admin
     * console; the TAK Server's own beacons then stand. No "gone" beacon is sent, which would take the
     * operator off the map.
     *
     * @return true if their beacons were being re-sent
     */
    public boolean stopCopying(String uid) {
        if (uid == null) return false;
        lastCopied.remove(uid);
        return relayedActive.remove(uid) != null;
    }

    /** Sends a relayed beacon with only the reply address changed, and our marker added; true if it left. */
    boolean copy(CotEvent original) {
        String endpoint = endpoint();
        if (original == null || !onAir() || NO_ENDPOINT.equals(endpoint)) return false;
        CotEvent copy = withEndpoint(original, endpoint, flowTag);
        lastCopied.put(original.uid, original.sendTime);
        return transmit(copy, LogSafe.text(original.uid));
    }

    /** A copy of a beacon whose contact is reached at this endpoint; position and times are kept. */
    static CotEvent withEndpoint(CotEvent original, String endpoint, String flowTag) {
        CotEvent copy = new CotEvent();
        copy.version = original.version;
        copy.type = original.type;
        copy.uid = original.uid;
        copy.how = original.how;
        copy.access = original.access;
        copy.qos = original.qos;
        copy.opex = original.opex;
        copy.sendTime = original.sendTime;
        copy.startTime = original.startTime;
        copy.staleTime = original.staleTime;
        copy.lat = original.lat;
        copy.lon = original.lon;
        copy.hae = original.hae;
        copy.ce = original.ce;
        copy.le = original.le;
        Element detail = original.detail == null ? DocumentHelper.createElement("detail") : original.detail.createCopy();
        Element contact = detail.element("contact");
        if (contact == null) contact = detail.addElement("contact");
        contact.addAttribute("endpoint", endpoint);
        if (flowTag != null && !flowTag.isEmpty()) {
            Element flowTags = detail.element("_flow-tags_");
            if (flowTags == null) flowTags = detail.addElement("_flow-tags_");
            flowTags.addAttribute(flowTag, CotXml.formatTime(System.currentTimeMillis()));
        }
        copy.detail = detail;
        return copy;
    }

    /**
     * Stops re-sending relayed beacons for conversations quiet longer than the TTL, or all of them once
     * sending as relayed operators is off; the TAK Server's own beacons then stand.
     */
    private void expireRelayed() {
        long expiry = System.currentTimeMillis() - (activeTtlSeconds * 1000L);
        boolean off = !egress.relayedEnabled();
        relayedActive.entrySet().removeIf(entry -> {
            if (!off && entry.getValue() >= expiry) return false;
            lastCopied.remove(entry.getKey());
            if (off) {
                Log.info("no longer re-sending the relayed beacon of {} — sending as relayed operators is off",
                    LogSafe.text(entry.getKey()));
            } else {
                Log.info("no longer re-sending the relayed beacon of {} — the conversation has been quiet for {}s",
                    LogSafe.text(entry.getKey()), activeTtlSeconds);
            }
            return true;
        });
    }

    /**
     * Brings the room announcements in line with who is in a bridged room now: a newcomer is beaconed
     * at once, and someone who has left every bridged room is withdrawn unless a conversation holds them.
     */
    public void syncRooms() {
        if (!onAir()) return;
        synchronized (lock) {
            reconcileRooms();
        }
    }

    /** Re-announces every announced user and expires those who have gone. Runs on the scheduler. */
    public void beacon() {
        synchronized (lock) {
            expireRelayed();
            if (!isEnabled()) {
                if (!active.isEmpty() || !inRooms.isEmpty()) withdrawAllLocked();
                return;
            }
            withdrawRelayed();
            Set<JID> justSent = reconcileRooms();
            expireConversations();
            for (JID user : announced()) {
                if (!justSent.contains(user)) send(user, staleSeconds);
            }
        }
    }

    /** Expires every announced contact. Called on shutdown so operators' lists do not keep ghosts. */
    public void withdrawAll() {
        synchronized (lock) {
            withdrawAllLocked();
        }
    }

    private void withdrawAllLocked() {
        for (JID user : announced()) {
            send(user, 0);
        }
        active.clear();
        inRooms.clear();
        // Relayed operators are neither withdrawn, which would take them off the map, nor forgotten:
        // a settings save must not cut off the operator's reply mid-conversation.
    }

    /**
     * Withdraws users announced before a TAK Server relayed their operator identity, so the mesh does
     * not keep a second contact for them.
     */
    private void withdrawRelayed() {
        for (JID user : announced()) {
            if (!egress.sendsAsRelayed(user)) continue;
            active.remove(user);
            inRooms.remove(user);
            Log.info("no longer announcing {} on the mesh — they send as an operator a TAK Server relays", user);
            send(user, 0);
        }
    }

    /** Returns the users it beaconed, so the sweep that called it does not send them twice. */
    private Set<JID> reconcileRooms() {
        Set<JID> present = roomsEnabled() ? occupantsNow() : Set.of();

        for (JID user : inRooms) {
            if (present.contains(user)) continue;
            inRooms.remove(user);
            if (active.containsKey(user)) continue;      // still in a private conversation
            Log.info("no longer announcing {} on the mesh — they left the bridged rooms", user);
            send(user, 0);
        }

        Set<JID> beaconed = new HashSet<>();
        int refused = 0;
        for (JID user : present) {
            if (inRooms.contains(user)) continue;
            if (egress.sendsAsRelayed(user)) continue;
            boolean wasAnnounced = active.containsKey(user);
            if (!wasAnnounced && announced().size() >= MAX_ANNOUNCED) {
                refused++;
                continue;
            }
            inRooms.add(user);
            if (wasAnnounced) continue;
            Log.info("announcing {} on the mesh as an ATAK contact: they are in a bridged room", user);
            send(user, staleSeconds);
            beaconed.add(user);
        }
        logRefusals(refused);
        return beaconed;
    }

    private void logRefusals(int refused) {
        if (refused != lastRefused && refused > 0) {
            Log.warn("not announcing {} room occupant(s) on the mesh: already announcing {} users",
                refused, MAX_ANNOUNCED);
        }
        lastRefused = refused;
    }

    /** Drops conversations quiet for longer than the TTL; a user still in a bridged room stays announced. */
    private void expireConversations() {
        long expiry = System.currentTimeMillis() - (activeTtlSeconds * 1000L);
        for (Map.Entry<JID, Long> entry : active.entrySet()) {
            if (entry.getValue() >= expiry) continue;
            JID user = entry.getKey();
            active.remove(user);
            if (inRooms.contains(user)) continue;
            Log.info("no longer announcing {} on the mesh — the conversation has been quiet for {}s",
                user, activeTtlSeconds);
            send(user, 0);          // stale immediately, so ATAK drops it now
        }
    }

    private Set<JID> occupantsNow() {
        Set<JID> present = new HashSet<>();
        for (JID user : roomOccupants.get()) {
            if (user != null) present.add(user.asBareJID());
        }
        return present;
    }

    private boolean isAnnounced(JID user) {
        return active.containsKey(user) || inRooms.contains(user);
    }

    private Set<JID> announced() {
        Set<JID> all = new HashSet<>(active.keySet());
        all.addAll(inRooms);
        return all;
    }

    public Stats stats() {
        return new Stats(isEnabled(), announced().size(), inRooms.size(), team, endpoint(),
            beacons.get(), failures.get());
    }

    public record Stats(boolean enabled, int announced, int inRooms, String team, String endpoint,
                        long beacons, long failures) {
    }

    private String endpoint() {
        UnicastCotServer server = unicast;
        String advertised = server == null ? null : server.advertisedEndpoint();
        return advertised == null ? NO_ENDPOINT : advertised;
    }

    /** Encodes one beacon at the negotiated version and sends it on the SA group. */
    void send(JID user, int stale) {
        try {
            CotEvent event = contactEvent(user, stale);
            // Recognise our own beacon if it echoes back, or our users would come back as mesh contacts.
            loopGuard.remember(event.uid);
            transmit(event, user);
        } catch (RuntimeException e) {
            // One user's beacon failing must not stop the others, or the sweep that sends them.
            failures.incrementAndGet();
            Log.warn("could not beacon {} onto the mesh", user, e);
        }
    }

    /** Encodes an event at the negotiated version and sends it on the SA group; true if it left. */
    private boolean transmit(CotEvent event, Object whom) {
        try {
            byte[] payload = TakFrame.encode(negotiator.negotiatedVersion(), TakMessage.of(event));
            if (payload.length == 0 || !transport.send(MulticastTransport.Channel.SA, payload)) {
                failures.incrementAndGet();
                return false;
            }
            beacons.incrementAndGet();
            return true;
        } catch (RuntimeException e) {
            failures.incrementAndGet();
            Log.warn("could not beacon {} onto the mesh", whom, e);
            return false;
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
