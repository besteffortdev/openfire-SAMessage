package com.igniterealtime.openfire.plugin.samessage.bridge;

import com.igniterealtime.openfire.plugin.samessage.RoomBinding;
import com.igniterealtime.openfire.plugin.samessage.RoomBindingStore;
import com.igniterealtime.openfire.plugin.samessage.cot.CotEvent;
import com.igniterealtime.openfire.plugin.samessage.cot.GeoChatMessage;
import com.igniterealtime.openfire.plugin.samessage.cot.TakFrame;
import com.igniterealtime.openfire.plugin.samessage.cot.TakMessage;
import com.igniterealtime.openfire.plugin.samessage.mesh.MeshContact;
import com.igniterealtime.openfire.plugin.samessage.mesh.MeshContactRegistry;
import com.igniterealtime.openfire.plugin.samessage.net.MulticastTransport;
import com.igniterealtime.openfire.plugin.samessage.net.ProtocolNegotiator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.xmpp.packet.JID;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * XMPP → mesh: turns a message posted in a bridged MUC room into a GeoChat event on the radio.
 *
 * <h2>How an XMPP user appears to ATAK operators</h2>
 * As a chat-only contact: a stable synthetic CoT UID derived from their bare JID, with their MUC
 * nickname as the callsign. No situational-awareness beacons are ever emitted for them, so they do
 * not appear on anyone's map and cost no recurring bandwidth — deliberate, because the mesh's
 * capacity is the scarce resource and a VPN user has no meaningful position to report anyway.
 *
 * <p>The UID is derived deterministically rather than randomly so that it survives plugin reloads
 * and server restarts: ATAK correlates messages, receipts and contacts by UID, and a user whose
 * identity changed every restart would fragment into many contacts in every operator's client.</p>
 */
public class GeoChatEgress {

    private static final Logger Log = LoggerFactory.getLogger(GeoChatEgress.class);

    /** Length of the JID hash in the synthetic UID. 12 hex digits is ample against collisions. */
    private static final int UID_HASH_LENGTH = 12;

    private final RoomBindingStore bindings;
    private final MeshContactRegistry contacts;
    private final MulticastTransport transport;
    private final ProtocolNegotiator negotiator;
    private final LoopGuard loopGuard;
    private final RateLimiter globalLimiter;

    /** Per-room limiters, created on demand for rooms that set their own cap. */
    private final Map<String, RateLimiter> roomLimiters = new ConcurrentHashMap<>();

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

    public void configure(String uidPrefix, String flowTag, String remarksSourcePrefix, int globalRatePerMinute) {
        this.uidPrefix = uidPrefix;
        this.flowTag = flowTag;
        this.remarksSourcePrefix = remarksSourcePrefix;
        this.globalLimiter.setRate(globalRatePerMinute);
    }

    /**
     * Transmits a room message onto the mesh.
     *
     * @param roomJid  the bare room JID the message was posted in
     * @param nickname the sender's MUC nickname, which becomes their ATAK callsign
     * @param senderJid the sender's real bare JID, which seeds their stable CoT UID
     * @param body     the message text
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

        // Team chat is addressed: ATAK expects the recipients it knows about to be named, both as
        // chatgrp members and as marti destinations. Those come from the contacts observed on the
        // segment — a broadcast needs neither, which is also why it is the cheapest thing to send.
        if (!binding.isBroadcast()) {
            for (MeshContact contact : contacts.onTeam(binding.chatroom)) {
                message.memberUids.add(contact.uid);
                message.destinations.add(contact.displayName());
            }
        }

        CotEvent event = message.toCotEvent(flowTag);
        // Remember our own UID before transmitting: on a segment with multicast loopback enabled,
        // or a repeater, the echo can arrive before this method returns.
        loopGuard.remember(event.uid);

        int version = negotiator.negotiatedVersion();
        byte[] payload = TakFrame.encode(version, TakMessage.of(event));
        if (payload.length == 0) {
            droppedTransport.incrementAndGet();
            return false;
        }

        if (!transport.send(MulticastTransport.Channel.CHAT, payload)) {
            droppedTransport.incrementAndGet();
            return false;
        }

        sent.incrementAndGet();
        Log.debug("sent GeoChat to '{}' as {} ({} bytes, protocol v{})",
            binding.chatroom, nickname, payload.length, version);
        return true;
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
     * The stable CoT UID for an XMPP user: {@code <prefix>.<12 hex of sha-256(bare JID)>}.
     *
     * <p>Derived from the JID rather than the nickname because the nickname is per-room and can
     * change, while ATAK expects a contact UID to be durable. Hashed rather than embedded so that
     * account names are not broadcast in clear over a shared radio segment — the callsign is the
     * part meant to be human-readable.</p>
     */
    String uidFor(JID senderJid, String nickname) {
        String seed = senderJid != null ? senderJid.toBareJID() : "nick:" + nickname;
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(seed.getBytes(StandardCharsets.UTF_8));
            String hex = HexFormat.of().formatHex(digest).substring(0, UID_HASH_LENGTH);
            return uidPrefix + "." + hex;
        } catch (NoSuchAlgorithmException e) {
            // SHA-256 is mandated by the Java platform; if it is genuinely missing, a readable
            // fallback beats failing to deliver the message.
            return uidPrefix + "." + Integer.toHexString(seed.hashCode());
        }
    }

    public Stats stats() {
        return new Stats(sent.get(), droppedRate.get(), droppedTransport.get(), globalLimiter.rate());
    }

    public record Stats(long sent, long droppedRateLimited, long droppedTransport, int ratePerMinute) {
    }
}
