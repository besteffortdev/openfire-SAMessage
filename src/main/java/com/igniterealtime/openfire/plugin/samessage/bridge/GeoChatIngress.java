package com.igniterealtime.openfire.plugin.samessage.bridge;

import com.igniterealtime.openfire.plugin.samessage.LogSafe;
import com.igniterealtime.openfire.plugin.samessage.RoomBinding;
import com.igniterealtime.openfire.plugin.samessage.RoomBindingStore;
import com.igniterealtime.openfire.plugin.samessage.cot.CotEvent;
import com.igniterealtime.openfire.plugin.samessage.cot.GeoChatMessage;
import com.igniterealtime.openfire.plugin.samessage.cot.GeoChatReceipt;
import com.igniterealtime.openfire.plugin.samessage.mesh.MeshContact;
import com.igniterealtime.openfire.plugin.samessage.mesh.MeshContactRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Mesh → XMPP: turns a GeoChat message off the radio into a groupchat message in every MUC room
 * bound to that ATAK conversation, or into a one-to-one message when it names one of our users.
 */
public class GeoChatIngress {

    private static final Logger Log = LoggerFactory.getLogger(GeoChatIngress.class);

    private final RoomBindingStore bindings;
    private final MeshContactRegistry contacts;
    private final MucInjector injector;
    private final LoopGuard loopGuard;

    /** Null until direct messaging is wired up; the room path does not depend on it. */
    private volatile DirectMessageBridge direct;

    /** Null until delivery assurance is wired up; receipts are then dropped as before. */
    private volatile MeshRetryQueue retries;

    private final AtomicLong delivered = new AtomicLong();
    private final AtomicLong droppedOwn = new AtomicLong();
    private final AtomicLong droppedDuplicate = new AtomicLong();
    private final AtomicLong droppedUnbound = new AtomicLong();

    public GeoChatIngress(RoomBindingStore bindings, MeshContactRegistry contacts,
                          MucInjector injector, LoopGuard loopGuard) {
        this.bindings = bindings;
        this.contacts = contacts;
        this.injector = injector;
        this.loopGuard = loopGuard;
    }

    public void setDirect(DirectMessageBridge direct) {
        this.direct = direct;
    }

    public void setRetryQueue(MeshRetryQueue retries) {
        this.retries = retries;
    }

    /**
     * Handles one event received on the chat multicast group.
     *
     * @return true if it was delivered: into at least one room, or to a user as a private message
     */
    public boolean handle(CotEvent event) {
        if (event == null) return false;
        if (event.isChatReceipt()) {
            handleReceipt(event);
            return false;
        }

        GeoChatMessage message = GeoChatMessage.parse(event);
        if (message == null || isEcho(event, message)) return false;

        // Chat proves the sender is on the air, and on a lossy link it may arrive before any beacon.
        MeshContact contact = contacts.touch(message.senderUid, message.senderCallsign);
        if (contact == null && contacts.isAtCapacity()) {
            // Relaying would join the sender to the room anyway, as an occupant no expiry removes.
            Log.debug("dropping a message from {}: the mesh contact limit is reached",
                LogSafe.text(message.senderCallsign));
            return false;
        }

        // Before the room lookup: a reply's chatroom is our callsign, which may also name a bound room.
        DirectMessageBridge dm = direct;
        if (dm != null && dm.isAddressedToUs(message)) {
            boolean sent = dm.deliver(message, contact);
            if (sent) delivered.incrementAndGet();
            return sent;
        }
        return relayToRooms(message, contact);
    }

    /**
     * Passes a receipt for one of our messages to the retry queue. Matched by message id, because a
     * client may reuse our message's uid for its receipt; only our own receipts' echo is dropped.
     */
    private void handleReceipt(CotEvent event) {
        MeshRetryQueue queue = retries;
        if (queue == null || loopGuard.carriesOurFlowTag(event)) return;
        GeoChatReceipt receipt = GeoChatReceipt.parse(event);
        if (receipt != null) queue.onReceipt(receipt);
    }

    /**
     * Whether the event is our own transmission echoed back or a message already relayed; counted
     * either way. A repeated private message is answered with its receipt, since the sender missed it.
     */
    private boolean isEcho(CotEvent event, GeoChatMessage message) {
        if (loopGuard.isOwnTraffic(event)) {
            droppedOwn.incrementAndGet();
            Log.trace("dropping our own message echoed back: {}", LogSafe.text(event.uid));
            return true;
        }
        if (loopGuard.isDuplicate(event.uid)) {
            droppedDuplicate.incrementAndGet();
            Log.trace("dropping duplicate/retransmit: {}", LogSafe.text(event.uid));
            DirectMessageBridge dm = direct;
            if (dm != null) dm.repeated(message);
            return true;
        }
        return false;
    }

    /** Injects the message into every active room bound to its conversation; true if any room took it. */
    private boolean relayToRooms(GeoChatMessage message, MeshContact contact) {
        List<RoomBinding> targets = bindings.forChatroom(message.chatroom);
        if (targets.isEmpty()) {
            droppedUnbound.incrementAndGet();
            Log.debug("no room is bound to ATAK chatroom '{}'; dropping message from {}",
                LogSafe.text(message.chatroom), LogSafe.text(message.senderCallsign));
            return false;
        }

        boolean any = false;
        String nickname = nicknameFor(message, contact);
        for (RoomBinding binding : targets) {
            if (!binding.ingressActive()) continue;
            if (injector.injectMessage(binding.roomJid, nickname, message.senderUid, message.text)) {
                delivered.incrementAndGet();
                any = true;
            }
        }
        if (any) {
            Log.debug("relayed GeoChat from {} in '{}' to {} room(s)",
                LogSafe.text(message.senderCallsign), LogSafe.text(message.chatroom), targets.size());
        }
        return any;
    }

    /** The MUC nickname a mesh operator appears under: the message's callsign, the contact's, or the UID. */
    private static String nicknameFor(GeoChatMessage message, MeshContact contact) {
        if (message.senderCallsign != null && !message.senderCallsign.isBlank()) {
            return message.senderCallsign;
        }
        if (contact != null) return contact.displayName();
        return message.senderUid == null ? "unknown" : message.senderUid;
    }

    /** Counters for the admin console. */
    public Stats stats() {
        return new Stats(delivered.get(), droppedOwn.get(), droppedDuplicate.get(), droppedUnbound.get());
    }

    public record Stats(long delivered, long droppedOwn, long droppedDuplicate, long droppedUnbound) {
    }
}
