package com.igniterealtime.openfire.plugin.samessage.bridge;

import com.igniterealtime.openfire.plugin.samessage.LogSafe;
import com.igniterealtime.openfire.plugin.samessage.RoomBinding;
import com.igniterealtime.openfire.plugin.samessage.RoomBindingStore;
import com.igniterealtime.openfire.plugin.samessage.Sha256;
import com.igniterealtime.openfire.plugin.samessage.cot.CotEvent;
import com.igniterealtime.openfire.plugin.samessage.cot.GeoChatMessage;
import com.igniterealtime.openfire.plugin.samessage.cot.GeoChatReceipt;
import com.igniterealtime.openfire.plugin.samessage.cot.TakFrame;
import com.igniterealtime.openfire.plugin.samessage.cot.TakMessage;
import com.igniterealtime.openfire.plugin.samessage.mesh.MeshContact;
import com.igniterealtime.openfire.plugin.samessage.mesh.MeshContactRegistry;
import com.igniterealtime.openfire.plugin.samessage.net.MulticastTransport;
import com.igniterealtime.openfire.plugin.samessage.net.ProtocolNegotiator;
import org.jivesoftware.openfire.XMPPServer;
import org.jivesoftware.openfire.user.User;
import org.jivesoftware.openfire.user.UserManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.xmpp.packet.JID;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * XMPP → mesh: turns room messages and one-to-one messages into GeoChat on the radio. Each XMPP
 * user appears to ATAK under a stable synthetic UID derived from their bare JID, and is resolved
 * back from that UID when an operator replies.
 */
public class GeoChatEgress {

    private static final Logger Log = LoggerFactory.getLogger(GeoChatEgress.class);

    /** Length of the JID hash in the synthetic UID. 12 hex digits is ample against collisions. */
    private static final int UID_HASH_LENGTH = 12;

    /** Above this many accounts the directory is not indexed up front; users are still indexed as they speak. */
    private static final int MAX_INDEXED_USERS = 5000;

    private final RoomBindingStore bindings;
    private final MeshContactRegistry contacts;
    private final MulticastTransport transport;
    private final ProtocolNegotiator negotiator;
    private final LoopGuard loopGuard;
    private final RateLimiter globalLimiter;

    /** Per-room limiters, created on demand for rooms that set their own cap. */
    private final Map<String, RateLimiter> roomLimiters = new ConcurrentHashMap<>();

    /** Synthetic UID → the XMPP user it stands for; the inverse of {@link #uidFor}, which is a hash. */
    private final Map<String, JID> byUid = new ConcurrentHashMap<>();

    /** Where transmitted messages wait for their receipts; null until delivery assurance is wired up. */
    private volatile MeshRetryQueue retries;

    private volatile String uidPrefix = "OPENFIRE";
    private volatile String flowTag = "Openfire-SAMessage";
    private volatile String remarksSourcePrefix = "BAO.F.ATAK";

    private final AtomicLong sent = new AtomicLong();
    private final AtomicLong droppedRate = new AtomicLong();
    private final AtomicLong droppedTransport = new AtomicLong();

    public GeoChatEgress(RoomBindingStore bindings, MeshContactRegistry contacts,
                         MulticastTransport transport, ProtocolNegotiator negotiator,
                         LoopGuard loopGuard, int globalRatePerMinute) {
        this.bindings = bindings;
        this.contacts = contacts;
        this.transport = transport;
        this.negotiator = negotiator;
        this.loopGuard = loopGuard;
        this.globalLimiter = new RateLimiter(globalRatePerMinute);
    }

    public void setRetryQueue(MeshRetryQueue retries) {
        this.retries = retries;
    }

    public void configure(String uidPrefix, String flowTag, String remarksSourcePrefix, int globalRatePerMinute) {
        this.uidPrefix = uidPrefix;
        this.flowTag = flowTag;
        this.remarksSourcePrefix = remarksSourcePrefix;
        this.globalLimiter.setRate(globalRatePerMinute);
    }

    /**
     * Transmits a room message onto the mesh.
     *
     * @param nickname  the sender's MUC nickname, which becomes their ATAK callsign
     * @param senderJid the sender's real JID, which seeds their stable CoT UID
     * @return true if a datagram was transmitted
     */
    public boolean send(String roomJid, String nickname, JID senderJid, String body) {
        if (body == null || body.isBlank()) return false;

        RoomBinding binding = bindings.forRoom(roomJid);
        if (binding == null || !binding.egressActive()) return false;

        if (!permitted(binding)) {
            droppedRate.incrementAndGet();
            Log.warn("rate limit reached for {}; dropping outbound message from {}", roomJid, nickname);
            return false;
        }

        GeoChatMessage message = new GeoChatMessage();
        message.senderUid = uidFor(senderJid, nickname);
        message.senderCallsign = nickname;
        message.chatroom = binding.chatroom;
        message.chatroomId = binding.chatroom;
        message.source = remarksSourcePrefix + "." + message.senderUid;
        message.text = body;
        message.time = System.currentTimeMillis();

        // Team chat names its recipients, as chatgrp members and marti destinations; a broadcast names none.
        if (!binding.isBroadcast()) {
            for (MeshContact contact : contacts.onTeam(binding.chatroom)) {
                message.memberUids.add(contact.uid);
                message.destinations.add(contact.displayName());
            }
        }
        if (!transmit(message)) return false;
        MeshRetryQueue queue = retries;
        if (queue != null) queue.trackRoom(message);
        return true;
    }

    /**
     * Transmits a one-to-one message to a single operator as a directed GeoChat. Only the
     * server-wide rate limit applies, since the message belongs to no room.
     */
    public boolean sendDirect(JID senderJid, String recipientUid, String recipientCallsign, String body) {
        return sendDirectMessage(senderJid, recipientUid, recipientCallsign, body) != null;
    }

    /** As {@link #sendDirect}, returning the message transmitted, or null if it did not leave. */
    public GeoChatMessage sendDirectMessage(JID senderJid, String recipientUid, String recipientCallsign,
                                            String body) {
        if (body == null || body.isBlank()) return null;
        if (recipientCallsign == null || recipientCallsign.isBlank()) return null;

        if (!globalLimiter.tryAcquire()) {
            droppedRate.incrementAndGet();
            Log.warn("rate limit reached; dropping direct message from {} to {}",
                senderJid, LogSafe.text(recipientCallsign));
            return null;
        }

        String callsign = callsignFor(senderJid);
        GeoChatMessage message = directMessage(uidFor(senderJid, callsign), callsign,
            recipientUid, recipientCallsign, body, remarksSourcePrefix);
        return transmit(message) ? message : null;
    }

    /**
     * Sends a message again exactly as first sent, so a client that already has it sees the same
     * event. Retransmits yield to the rate limit rather than displace new messages.
     */
    public boolean retransmit(GeoChatMessage message) {
        if (!globalLimiter.tryAcquire()) return false;
        return transmit(message);
    }

    /** Transmits a delivery or read receipt for an operator's message; receipts are not rate limited. */
    public boolean transmitReceipt(GeoChatReceipt receipt) {
        CotEvent event = receipt.toCotEvent(flowTag);
        return transmitEvent(event, "receipt " + receipt.kind + " to " + LogSafe.text(receipt.recipientCallsign));
    }

    /** Encodes a message at the negotiated version and sends it on the GeoChat group; true if it left. */
    private boolean transmit(GeoChatMessage message) {
        boolean sentOk = transmitEvent(message.toCotEvent(flowTag),
            "GeoChat from " + message.senderCallsign + " to '" + LogSafe.text(message.chatroom) + "'");
        if (sentOk) sent.incrementAndGet();
        return sentOk;
    }

    private boolean transmitEvent(CotEvent event, String what) {
        // Before transmitting: with loopback or a repeater, the echo can arrive before send returns.
        loopGuard.remember(event.uid);

        int version = negotiator.negotiatedVersion();
        byte[] payload = TakFrame.encode(version, TakMessage.of(event));
        if (payload.length == 0 || !transport.send(MulticastTransport.Channel.CHAT, payload)) {
            droppedTransport.incrementAndGet();
            return false;
        }
        Log.debug("sent {} ({} bytes, protocol v{})", what, payload.length, version);
        return true;
    }

    /**
     * Builds the GeoChat that carries a private message to one operator. It is private because the
     * chatroom is the recipient's callsign, {@code chatgrp} names both parties and {@code marti/dest}
     * addresses it; ATAK needs all three.
     */
    static GeoChatMessage directMessage(String senderUid, String senderCallsign,
                                        String recipientUid, String recipientCallsign,
                                        String body, String remarksSourcePrefix) {
        GeoChatMessage message = new GeoChatMessage();
        message.senderUid = senderUid;
        message.senderCallsign = senderCallsign;
        message.chatroom = recipientCallsign;
        // Keyed by the recipient's UID where known; a callsign-only contact stays addressable.
        message.chatroomId = recipientUid == null || recipientUid.isBlank()
            ? recipientCallsign : recipientUid;
        message.source = remarksSourcePrefix + "." + senderUid;
        message.text = body;
        message.time = System.currentTimeMillis();
        if (recipientUid != null && !recipientUid.isBlank()) message.memberUids.add(recipientUid);
        message.destinations.add(recipientCallsign);
        return message;
    }

    /**
     * The callsign an XMPP user has in a direct message: their account name, since there is no room
     * nickname to borrow. Shared with {@link MeshContactBeacon} so the beacon and the message match.
     */
    static String callsignFor(JID senderJid) {
        if (senderJid == null || senderJid.getNode() == null || senderJid.getNode().isBlank()) {
            return "openfire";
        }
        return senderJid.getNode();
    }

    /**
     * Learns the accounts on this server, so an operator can start a conversation with someone who
     * has not spoken on the mesh yet. Skipped on a large directory, where enumerating is slow.
     */
    public void indexUsers() {
        try {
            UserManager users = UserManager.getInstance();
            int count = users.getUserCount();
            if (count > MAX_INDEXED_USERS) {
                Log.info("{} accounts is too many to index up front; mesh operators will be able "
                    + "to reply to XMPP users, but not to open a conversation first", count);
                return;
            }
            for (User user : users.getUsers()) {
                JID jid = XMPPServer.getInstance().createJID(user.getUsername(), null);
                byUid.put(uidFor(jid, user.getUsername()), jid.asBareJID());
            }
            Log.debug("indexed {} account(s) for direct messages from the mesh", byUid.size());
        } catch (RuntimeException e) {
            // Users are still indexed as they speak, so this only delays who can be messaged first.
            Log.warn("could not index accounts for direct messages from the mesh", e);
        }
    }

    /** The XMPP user a synthetic UID stands for, or null if it is not one of ours. */
    public JID userFor(String syntheticUid) {
        if (syntheticUid == null) return null;
        return byUid.get(syntheticUid);
    }

    private boolean permitted(RoomBinding binding) {
        if (!globalLimiter.tryAcquire()) return false;
        if (binding.egressMaxPerMinute <= 0) return true;

        RateLimiter roomLimiter = roomLimiters.compute(binding.roomJid, (jid, existing) -> {
            if (existing == null) return new RateLimiter(binding.egressMaxPerMinute);
            // Pick up an admin's edit without having to restart the bridge.
            if (existing.rate() != binding.egressMaxPerMinute) existing.setRate(binding.egressMaxPerMinute);
            return existing;
        });
        return roomLimiter.tryAcquire();
    }

    /**
     * The stable CoT UID for an XMPP user, {@code <prefix>.<12 hex of sha-256(bare JID)>}, recorded so
     * a reply can be routed back. Hashed so account names are not broadcast in clear.
     */
    String uidFor(JID senderJid, String nickname) {
        String seed = senderJid != null ? senderJid.toBareJID() : "nick:" + nickname;
        String uid = uidPrefix + "." + Sha256.hexPrefix(seed, UID_HASH_LENGTH);
        if (senderJid != null) byUid.put(uid, senderJid.asBareJID());
        return uid;
    }

    public Stats stats() {
        return new Stats(sent.get(), droppedRate.get(), droppedTransport.get(), globalLimiter.rate());
    }

    public record Stats(long sent, long droppedRateLimited, long droppedTransport, int ratePerMinute) {
    }
}
