package com.igniterealtime.openfire.plugin.samessage.bridge;

import com.igniterealtime.openfire.plugin.samessage.LogSafe;
import com.igniterealtime.openfire.plugin.samessage.RoomBinding;
import com.igniterealtime.openfire.plugin.samessage.RoomBindingStore;
import com.igniterealtime.openfire.plugin.samessage.cot.CotEvent;
import com.igniterealtime.openfire.plugin.samessage.cot.GeoChatMessage;
import com.igniterealtime.openfire.plugin.samessage.mesh.MeshContact;
import com.igniterealtime.openfire.plugin.samessage.mesh.MeshContactRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Mesh → XMPP: turns a GeoChat message off the radio into a groupchat message in every MUC room
 * bound to that ATAK conversation.
 */
public class GeoChatIngress {

    private static final Logger Log = LoggerFactory.getLogger(GeoChatIngress.class);

    private final RoomBindingStore bindings;
    private final MeshContactRegistry contacts;
    private final MucInjector injector;
    private final LoopGuard loopGuard;

    /** Null until direct messaging is wired up; the room path does not depend on it. */
    private volatile DirectMessageBridge direct;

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

    /**
     * Handles one event received on the chat multicast group.
     *
     * @return true if it was relayed into at least one room
     */
    public boolean handle(CotEvent event) {
        if (event == null) return false;

        // Receipts share the chat channel with real messages. They are correlation artefacts for
        // ATAK's own UI, meaningless to an XMPP client, and relaying them would fill rooms with
        // noise — so they are recognised and dropped rather than falling through as "not chat".
        if (event.isChatReceipt()) return false;

        GeoChatMessage message = GeoChatMessage.parse(event);
        if (message == null) return false;

        if (loopGuard.isOwnTraffic(event)) {
            droppedOwn.incrementAndGet();
            Log.trace("dropping our own message echoed back: {}", LogSafe.text(event.uid));
            return false;
        }
        if (loopGuard.isDuplicate(event.uid)) {
            droppedDuplicate.incrementAndGet();
            Log.trace("dropping duplicate/retransmit: {}", LogSafe.text(event.uid));
            return false;
        }

        // Hearing from someone is proof they are on the air, even if their position beacon has
        // not arrived yet — on a lossy link chat may be the first thing we get from a contact.
        MeshContact contact = contacts.touch(message.senderUid, message.senderCallsign);
        if (contact == null && contacts.isAtCapacity()) {
            // Refused as a new contact, so refused as a speaker too. Relaying it would join the
            // sender to the room anyway, as an occupant with no contact behind it — one that no
            // expiry ever removes, which is exactly the unbounded growth the cap exists to stop.
            Log.debug("dropping a message from {}: the mesh contact limit is reached",
                LogSafe.text(message.senderCallsign));
            return false;
        }

        // A message naming one of our users is a private conversation, and is answered here rather
        // than falling through. Deliberately ahead of the room lookup: an operator's reply carries
        // our callsign as its chatroom, which on an unlucky day is also the name of a bound room —
        // and putting a private message into a room shows it to everyone in it.
        DirectMessageBridge dm = direct;
        if (dm != null && dm.isAddressedToUs(message)) {
            if (dm.deliver(message, contact)) {
                delivered.incrementAndGet();
                return true;
            }
            return false;
        }

        List<RoomBinding> targets = bindings.forChatroom(message.chatroom);
        if (targets.isEmpty()) {
            droppedUnbound.incrementAndGet();
            Log.debug("no room is bound to ATAK chatroom '{}'; dropping message from {}",
                LogSafe.text(message.chatroom), LogSafe.text(message.senderCallsign));
            return false;
        }

        boolean any = false;
        for (RoomBinding binding : targets) {
            if (!binding.ingressActive()) continue;
            String nickname = nicknameFor(message, contact);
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

    /**
     * The MUC nickname a mesh operator appears under. Prefers the callsign carried on the message
     * itself, falls back to what the contact registry knows, and finally to the raw UID — a
     * message from an unnamed contact should still be readable rather than silently dropped.
     */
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
