package com.igniterealtime.openfire.plugin.samessage.bridge;

import com.igniterealtime.openfire.plugin.samessage.LogSafe;
import com.igniterealtime.openfire.plugin.samessage.SAMessageProperties;
import com.igniterealtime.openfire.plugin.samessage.cot.GeoChatMessage;
import com.igniterealtime.openfire.plugin.samessage.mesh.KnownContact;
import com.igniterealtime.openfire.plugin.samessage.mesh.KnownContacts;
import com.igniterealtime.openfire.plugin.samessage.mesh.MeshContact;
import com.igniterealtime.openfire.plugin.samessage.mesh.MeshContactRegistry;
import org.jivesoftware.openfire.XMPPServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.xmpp.packet.JID;
import org.xmpp.packet.Message;
import org.xmpp.packet.PacketError;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

/**
 * One-to-one chat between XMPP users and mesh operators. Outbound messages go out as directed
 * GeoChat; an operator's reply arrives over TCP through the unicast listener, which works only once
 * {@link MeshContactBeacon} has announced the XMPP user as an ATAK contact. Receipts in both
 * directions go through {@link MeshRetryQueue} and {@link XmppReadTracker} when they are set.
 */
public class DirectMessageBridge implements MeshDirectory {

    private static final Logger Log = LoggerFactory.getLogger(DirectMessageBridge.class);

    private final MeshContactRegistry contacts;
    private final GeoChatEgress egress;
    private final MucInjector injector;
    private final MeshRosterGroup roster;
    private final MeshContactBeacon beacon;

    private volatile MeshRetryQueue retries;
    private volatile XmppReadTracker reads;

    /** Runs messages held back behind a first beacon; null sends everything at once. */
    private volatile ScheduledExecutorService scheduler;
    private volatile KnownContacts known;
    private volatile HeldMessages held;
    private volatile long firstMessageDelayMillis;

    /**
     * Messages held back behind a newly announced user's beacon, in the order they were sent, per
     * user. Guarded by itself. One scheduled task drains each queue, so the scheduler's ordering of
     * separate timers, which rounding can invert, never decides the order on the air.
     */
    private final Map<JID, List<Runnable>> holding = new HashMap<>();

    private final AtomicLong toMesh = new AtomicLong();
    private final AtomicLong toXmpp = new AtomicLong();
    private final AtomicLong undeliverable = new AtomicLong();

    public DirectMessageBridge(MeshContactRegistry contacts, GeoChatEgress egress,
                               MucInjector injector, MeshRosterGroup roster,
                               MeshContactBeacon beacon) {
        this.contacts = contacts;
        this.egress = egress;
        this.injector = injector;
        this.roster = roster;
        this.beacon = beacon;
    }

    /**
     * Holds a user's messages back for a while after the beacon that first announces them, so the
     * operator's client has made the contact before the message arrives: WinTAK received a message
     * sent hard on the heels of the beacon but did not notify the operator of it.
     *
     * @param scheduler runs the held messages, in order; null sends at once
     * @param delayMillis how long after the beacon; 0 sends at once
     */
    public void setFirstMessageDelay(ScheduledExecutorService scheduler, long delayMillis) {
        this.scheduler = scheduler;
        this.firstMessageDelayMillis = Math.max(0, delayMillis);
        // A queue whose drain was scheduled on a previous, now stopped, scheduler would hold its
        // user's messages forever; send what it has rather than lose it.
        List<JID> orphaned;
        synchronized (holding) {
            orphaned = new ArrayList<>(holding.keySet());
        }
        orphaned.forEach(this::release);
    }

    /** Wires up delivery assurance; either may be null, which leaves that direction as plain delivery. */
    public void setDeliveryAssurance(MeshRetryQueue retries, XmppReadTracker reads) {
        this.retries = retries;
        this.reads = reads;
    }

    /** Wires up the operators kept while off the air and the messages waiting for them; either may be null. */
    public void setKnownContacts(KnownContacts known, HeldMessages held) {
        this.known = known;
        this.held = held;
    }

    /**
     * The operator behind {@code <callsign>@mesh.<domain>[/<uid hash>]}. The resource, a hash of the
     * CoT UID, never changes, so when present it decides on its own: a message to an address whose
     * callsign has since changed still reaches its operator. Only if two operators' hashes collide
     * does the node choose between them. Without a resource the node, recomputed from each contact
     * because it is a lossy rendering of the callsign, decides, and the first match wins.
     */
    @Override
    public MeshContact lookup(JID meshJid) {
        return match(meshJid, contacts.all(), c -> c.uid, MeshContact::displayName);
    }

    /** The remembered operator behind a mesh address, by the same rule as {@link #lookup}; null if none. */
    public KnownContact knownFor(JID meshJid) {
        KnownContacts k = known;
        return k == null ? null : match(meshJid, k.all(), c -> c.uid, KnownContact::displayName);
    }

    private static <T> T match(JID meshJid, Collection<T> candidates,
                               Function<T, String> uidOf, Function<T, String> nameOf) {
        if (meshJid == null || meshJid.getNode() == null) return null;

        String node = meshJid.getNode();
        String resource = meshJid.getResource();
        boolean byResource = resource != null && !resource.isBlank();
        T firstMatch = null;

        for (T candidate : candidates) {
            String uid = uidOf.apply(candidate);
            boolean nodeMatches = node.equals(MeshComponent.nodeFor(uid, nameOf.apply(candidate)));
            if (byResource) {
                if (!resource.equals(MeshComponent.resourceFor(uid))) continue;
                if (nodeMatches) return candidate;
            } else if (!nodeMatches) {
                continue;
            }
            if (firstMatch == null) firstMatch = candidate;
        }
        return firstMatch;
    }

    @Override
    public Hold holdForReturn(JID meshJid, Message message) {
        HeldMessages queue = held;
        if (queue == null) return Hold.UNKNOWN;
        MeshContact live = lookup(meshJid);
        String uid = live != null ? live.uid : null;
        if (uid == null) {
            KnownContact remembered = knownFor(meshJid);
            if (remembered == null) return Hold.UNKNOWN;
            uid = remembered.uid;
        }
        return queue.hold(uid, message) == HeldMessages.Outcome.HELD ? Hold.HELD : Hold.FULL;
    }

    @Override
    public boolean hasHeld(MeshContact contact) {
        HeldMessages queue = held;
        return queue != null && contact != null && queue.hasHeld(contact.uid);
    }

    @Override
    public String knownName(JID meshJid) {
        KnownContact remembered = knownFor(meshJid);
        return remembered == null ? null : remembered.displayName();
    }

    @Override
    public boolean searchEnabled() {
        return SAMessageProperties.SEARCH.getValue();
    }

    /** This server's users, and of those only the ones the contact list is shared with. */
    @Override
    public boolean maySearch(JID user) {
        if (user == null || user.getNode() == null) return false;
        try {
            if (!XMPPServer.getInstance().isLocal(user)) return false;
        } catch (RuntimeException e) {
            return false;
        }
        return MeshRosterGroup.inAudience(SAMessageProperties.ROSTER_VISIBLE_TO.getValue(), user);
    }

    /** Everyone on the air, and everyone remembered, once each. */
    @Override
    public List<MeshSearch.Entry> searchable() {
        Map<String, MeshSearch.Entry> byUid = new LinkedHashMap<>();
        for (MeshContact c : contacts.all()) {
            JID jid = injector == null ? null : injector.jidFor(c.uid, c.displayName());
            if (jid != null) byUid.put(c.uid, new MeshSearch.Entry(jid.toBareJID(), c.displayName(), c.team, true, c.lastSeen));
        }
        KnownContacts k = known;
        if (k != null) {
            for (KnownContact c : k.all()) {
                if (byUid.containsKey(c.uid)) continue;
                JID jid = injector == null ? null : injector.jidFor(c.uid, c.displayName());
                if (jid != null) byUid.put(c.uid, new MeshSearch.Entry(jid.toBareJID(), c.displayName(), c.team(), false, c.lastSeen()));
            }
        }
        return new ArrayList<>(byUid.values());
    }

    /**
     * Sends one message that waited for its operator to come back. Its sender is announced first, and
     * if that took a new beacon the message waits for it to settle, as a first message always does.
     */
    public HeldMessages.Result releaseHeld(MeshContact recipient, Message stanza) {
        JID sender = stanza.getFrom();
        if (sender == null || stanza.getBody() == null) return HeldMessages.Result.SENT;   // nothing to send
        if (beacon != null && beacon.markActive(sender.asBareJID()) && firstMessageDelayMillis > 0) {
            return HeldMessages.Result.WAIT;
        }
        return transmitAndTrack(sender, recipient, stanza.getBody(), stanza)
            ? HeldMessages.Result.SENT : HeldMessages.Result.RETRY_LATER;
    }

    @Override
    public String statusOf(MeshContact contact) {
        return MeshPresenceBridge.statusOf(contact);
    }

    @Override
    public boolean directMessagesEnabled() {
        return SAMessageProperties.DIRECT_MESSAGES.getValue();
    }

    @Override
    public boolean rosterSharingActive() {
        return roster != null && roster.isEnabled();
    }

    @Override
    public boolean sendDirect(JID sender, MeshContact recipient, String body) {
        return send(sender, recipient, body, null);
    }

    @Override
    public boolean sendDirect(MeshContact recipient, Message message) {
        return send(message.getFrom(), recipient, message.getBody(), message);
    }

    /**
     * Announces the sender, then transmits, at once or after the first-message delay. A held message
     * counts as sent; if it then fails, the stanza, when there is one, is returned to its sender.
     */
    private boolean send(JID sender, MeshContact recipient, String body, Message stanza) {
        if (recipient == null) return false;

        if (hold(sender, () -> sendHeld(sender, recipient, body, stanza))) return true;
        return transmitAndTrack(sender, recipient, body, stanza);
    }

    /** Sends a message that was held back, returning it to its sender if it cannot go. */
    private void sendHeld(JID sender, MeshContact recipient, String body, Message stanza) {
        try {
            if (transmitAndTrack(sender, recipient, body, stanza) || stanza == null) return;
            XMPPServer.getInstance().getPacketRouter().route(MeshComponent.bounceOf(stanza,
                PacketError.Condition.resource_constraint, "the message could not be transmitted on the mesh"));
        } catch (RuntimeException e) {
            // A one-shot task: an exception would vanish into its future unseen.
            Log.warn("could not send a held message from {} to the mesh", sender, e);
        }
    }

    /**
     * Announces the sender, since ATAK discards a private message from a UID it has never seen
     * beacon, and holds the message back if that beacon only just went out, or if earlier messages
     * from the same user are still held.
     *
     * @return true if the message was queued; false to send it at once
     */
    private boolean hold(JID sender, Runnable send) {
        if (beacon == null || sender == null) return false;
        JID bare = sender.asBareJID();
        synchronized (holding) {
            // Under the lock, so a second message cannot slip out ahead of a first still being held.
            boolean beaconedNow = beacon.markActive(bare);
            List<Runnable> queue = holding.get(bare);
            if (queue != null) {
                queue.add(send);
                return true;
            }
            ScheduledExecutorService held = scheduler;
            long delay = firstMessageDelayMillis;
            if (!beaconedNow || delay <= 0 || held == null) return false;
            try {
                held.schedule(() -> release(bare), delay, TimeUnit.MILLISECONDS);
            } catch (RejectedExecutionException e) {
                // The bridge is stopping: better sent now than lost.
                Log.debug("could not hold a first message back; sending it at once", e);
                return false;
            }
            queue = new ArrayList<>();
            queue.add(send);
            holding.put(bare, queue);
            return true;
        }
    }

    /**
     * Sends a user's held messages in order. The queue stays in place until it is empty, so a
     * message sent meanwhile joins its end and cannot overtake the ones still waiting.
     */
    private void release(JID bare) {
        while (true) {
            Runnable next;
            synchronized (holding) {
                List<Runnable> queue = holding.get(bare);
                if (queue == null) return;
                if (queue.isEmpty()) {
                    holding.remove(bare);
                    return;
                }
                next = queue.remove(0);
            }
            next.run();
        }
    }

    /**
     * Brings a message about to be retransmitted under its writer's relayed operator, once there is
     * one. The operator's beacon is claimed as for a first message, or their receipts and replies
     * would go to the TAK Server instead of the bridge.
     *
     * @return true if that beacon only just went out, so the message should wait for it to settle
     */
    public boolean refreshSender(GeoChatMessage message, JID writer) {
        if (!egress.refreshSender(message, writer)) return false;
        return beacon != null && beacon.markActive(writer) && firstMessageDelayMillis > 0;
    }

    /** Transmits now and tracks the message for retransmission; false if it could not be sent. */
    private boolean transmitAndTrack(JID sender, MeshContact recipient, String body, Message stanza) {
        GeoChatMessage sent = transmit(sender, recipient, body);
        if (sent == null) return false;
        MeshRetryQueue queue = retries;
        if (queue != null && stanza != null) queue.trackDirect(sent, MeshRetryQueue.Origin.of(stanza), recipient.uid);
        return true;
    }

    private GeoChatMessage transmit(JID sender, MeshContact recipient, String body) {
        GeoChatMessage sent = egress.sendDirectMessage(sender, recipient.uid, recipient.displayName(), body);
        if (sent != null) {
            toMesh.incrementAndGet();
            Log.debug("carried a direct message from {} to {}", sender, LogSafe.text(recipient.displayName()));
        }
        return sent;
    }

    @Override
    public boolean userAcknowledged(Message ack) {
        XmppReadTracker tracker = reads;
        return tracker != null && tracker.onUserAck(ack);
    }

    @Override
    public boolean deliveryFailed(Message error) {
        XmppReadTracker tracker = reads;
        return tracker != null && tracker.onBounce(error);
    }

    /** Answers an operator's retransmit of a message already delivered; true if it was one. */
    public boolean repeated(GeoChatMessage message) {
        XmppReadTracker tracker = reads;
        return tracker != null && tracker.isEnabled() && tracker.repeated(message);
    }

    /**
     * Delivers a GeoChat addressed to one of our XMPP users as an ordinary one-to-one message.
     *
     * @return true if it was delivered, false if this message is not a direct one for us
     */
    public boolean deliver(GeoChatMessage message, MeshContact sender) {
        if (message == null || !directMessagesEnabled()) return false;

        JID recipient = addressee(message);
        if (recipient == null) return false;

        JID from = senderJid(message, sender);
        if (from == null) {
            // Counted, so a message that could not be attributed shows on the status page.
            undeliverable.incrementAndGet();
            Log.warn("a direct message for {} arrived before the mesh component was ready", recipient);
            return false;
        }

        Message chat = new Message();
        chat.setType(Message.Type.chat);
        chat.setFrom(from);
        chat.setTo(recipient);
        chat.setBody(message.text);

        XmppReadTracker tracker = reads;
        if (tracker != null && tracker.isEnabled()) {
            // Receipts come from whoever the operator wrote to: a relayed operator, or the user's own contact.
            GeoChatEgress.Sender us = egress.senderFor(recipient, GeoChatEgress.callsignFor(recipient));
            if (!tracker.deliver(message, chat, us.uid(), us.callsign())) {
                return false;       // a retransmit of a message the user already has
            }
        } else {
            XMPPServer.getInstance().getPacketRouter().route(chat);
        }

        // The recipient is in a conversation, so keep them announced for the operator's next reply.
        if (beacon != null) beacon.markActive(recipient);

        toXmpp.incrementAndGet();
        Log.debug("delivered a direct message from {} to {}", LogSafe.text(message.senderCallsign), recipient);
        return true;
    }

    /**
     * The XMPP user a GeoChat is addressed to, or null. ATAK names the other party in {@code chatgrp}
     * and, for a private conversation, in {@code __chat@id}.
     */
    JID addressee(GeoChatMessage message) {
        for (String uid : message.memberUids) {
            JID user = egress.userFor(uid);
            if (user != null) return user;
        }
        JID user = egress.userFor(message.chatroomId);
        if (user != null) return user;
        // Only as a private conversation's id: team chat lists every member, relayed operators included.
        return egress.relayedUserFor(message.chatroomId);
    }

    /**
     * The mesh address a delivered message appears to come from — the same one the roster shows,
     * so a reply goes back to the same conversation rather than opening a new one.
     */
    private JID senderJid(GeoChatMessage message, MeshContact sender) {
        String uid = sender != null ? sender.uid : message.senderUid;
        String callsign = sender != null ? sender.displayName() : message.senderCallsign;
        return injector.jidFor(uid, callsign);
    }

    /**
     * Whether a GeoChat is a private message to one of our users. Asked before the room bindings, so
     * a private message never lands in a room that happens to share its conversation name.
     */
    public boolean isAddressedToUs(GeoChatMessage message) {
        return message != null && directMessagesEnabled() && addressee(message) != null;
    }

    public Stats stats() {
        return new Stats(toMesh.get(), toXmpp.get(), undeliverable.get());
    }

    public record Stats(long toMesh, long toXmpp, long undeliverable) {
    }
}
