package com.igniterealtime.openfire.plugin.samessage.bridge;

import com.igniterealtime.openfire.plugin.samessage.LogSafe;
import com.igniterealtime.openfire.plugin.samessage.Sha256;
import com.igniterealtime.openfire.plugin.samessage.cot.GeoChatMessage;
import com.igniterealtime.openfire.plugin.samessage.cot.GeoChatReceipt;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.xmpp.packet.JID;
import org.xmpp.packet.Message;
import org.xmpp.packet.Packet;
import org.xmpp.packet.PacketError;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * Mesh → XMPP delivery assurance: operators' one-to-one messages stay tracked until the XMPP user's
 * client acknowledges them, and only then does the operator get a delivered and a read receipt. A
 * message Openfire bounces is redelivered, and one the operator retransmits is answered, not repeated.
 */
public class XmppReadTracker {

    private static final Logger Log = LoggerFactory.getLogger(XmppReadTracker.class);

    /** Ceiling on tracked messages; the oldest is forgotten past it. */
    static final int MAX_TRACKED = 5000;

    /** How long a message is remembered: for its receipts, and to recognise a late retransmit. */
    static final long TRACK_MILLIS = 24L * 60 * 60 * 1000;

    static final long FIRST_REDELIVERY_MILLIS = 60_000L;
    static final long MAX_REDELIVERY_MILLIS = 900_000L;

    /** Bounce conditions that redelivering cannot cure. */
    private static final Set<PacketError.Condition> PERMANENT = Set.of(
        PacketError.Condition.item_not_found, PacketError.Condition.forbidden,
        PacketError.Condition.not_allowed, PacketError.Condition.not_acceptable,
        PacketError.Condition.bad_request, PacketError.Condition.registration_required,
        PacketError.Condition.jid_malformed);

    /** Transmits a receipt onto the mesh; false if it did not leave. */
    public interface ReceiptSender {
        boolean send(GeoChatReceipt receipt);
    }

    private static final class Inbound {
        final String key;
        final GeoChatMessage message;
        final Message stanza;
        final JID recipient;
        final String ackerUid;
        final String ackerCallsign;
        final long seq;
        final long received;
        boolean delivered;
        boolean read;
        long redeliverAt;
        long redeliverInterval = FIRST_REDELIVERY_MILLIS;

        Inbound(String key, GeoChatMessage message, Message stanza, String ackerUid, String ackerCallsign,
                long seq, long received) {
            this.key = key;
            this.message = message;
            this.stanza = stanza;
            this.recipient = stanza.getTo().asBareJID();
            this.ackerUid = ackerUid;
            this.ackerCallsign = ackerCallsign;
            this.seq = seq;
            this.received = received;
        }
    }

    private final ReceiptSender receipts;
    private final Consumer<Packet> xmpp;
    private final LongSupplier clock;

    /** Sender UID and message id → the message, oldest first. Guarded by {@code this}. */
    private final Map<String, Inbound> byKey = new LinkedHashMap<>();
    /** The stanza id the XMPP user's client acknowledges by → the same message. */
    private final Map<String, Inbound> byId = new HashMap<>();
    private long nextSeq;

    private volatile boolean enabled = true;

    private final AtomicLong deliveredSent = new AtomicLong();
    private final AtomicLong readSent = new AtomicLong();
    private final AtomicLong repeats = new AtomicLong();
    private final AtomicLong redeliveries = new AtomicLong();

    public XmppReadTracker(ReceiptSender receipts, Consumer<Packet> xmpp, LongSupplier clock) {
        this.receipts = receipts;
        this.xmpp = xmpp;
        this.clock = clock;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public boolean isEnabled() {
        return enabled;
    }

    /**
     * Delivers an operator's message to an XMPP user, asking their client to acknowledge it. A message
     * already delivered is not delivered again; the operator is re-sent what has been acknowledged.
     *
     * @param chat     the stanza to route; its id is set here
     * @param ackerUid the XMPP user's synthetic UID, which signs the receipts
     * @return true if routed, false if it repeated a message already delivered
     */
    public boolean deliver(GeoChatMessage message, Message chat, String ackerUid, String ackerCallsign) {
        String key = keyOf(message);
        if (key == null) {
            xmpp.accept(chat);
            return true;
        }
        synchronized (this) {
            Inbound known = byKey.get(key);
            if (known != null) {
                repeats.incrementAndGet();
                resendState(known);
                return false;
            }
            chat.setID("atak-" + Sha256.hexPrefix(key, 16));
            XmppReceipts.request(chat);
            Inbound in = new Inbound(key, message, chat.createCopy(), ackerUid, ackerCallsign,
                nextSeq++, clock.getAsLong());
            remember(in);
        }
        xmpp.accept(chat);
        return true;
    }

    /** Answers an operator's retransmit of a message already delivered; true if it was one. */
    public boolean repeated(GeoChatMessage message) {
        String key = keyOf(message);
        if (key == null) return false;
        synchronized (this) {
            Inbound known = byKey.get(key);
            if (known == null) return false;
            repeats.incrementAndGet();
            resendState(known);
            return true;
        }
    }

    /**
     * Acts on a receipt or chat marker an XMPP user's client sent. Only the message's own recipient
     * can acknowledge it, and a displayed marker covers their earlier messages from that operator too.
     *
     * @return true if it acknowledged a tracked message
     */
    public boolean onUserAck(Message ack) {
        if (ack == null || ack.getFrom() == null) return false;
        JID from = ack.getFrom().asBareJID();
        boolean matched = false;
        for (XmppReceipts.Ack a : XmppReceipts.acksIn(ack)) {
            synchronized (this) {
                Inbound in = byId.get(a.id());
                if (in == null || !in.recipient.equals(from)) continue;
                matched = true;
                if (!a.read()) {
                    markDelivered(in);
                    continue;
                }
                for (Inbound earlier : byKey.values()) {
                    if (earlier.seq <= in.seq && earlier.recipient.equals(in.recipient)
                        && sameSender(earlier, in)) {
                        markRead(earlier);
                    }
                }
            }
        }
        return matched;
    }

    /**
     * Acts on an error Openfire returned for a message we delivered: redelivers later unless the
     * condition is permanent.
     *
     * @return true if the error was for a tracked message
     */
    public synchronized boolean onBounce(Message error) {
        if (error == null || error.getID() == null) return false;
        Inbound in = byId.get(error.getID());
        if (in == null) return false;
        PacketError.Condition condition = error.getError() == null ? null : error.getError().getCondition();
        if (condition != null && PERMANENT.contains(condition)) {
            in.redeliverAt = 0;
            Log.warn("a message from {} could not be delivered to {} ({}); not retrying",
                LogSafe.text(in.message.senderCallsign), in.recipient, condition);
            return true;
        }
        in.redeliverAt = clock.getAsLong() + in.redeliverInterval;
        Log.info("a message from {} to {} was returned ({}); delivering it again in {}s",
            LogSafe.text(in.message.senderCallsign), in.recipient, condition, in.redeliverInterval / 1000);
        return true;
    }

    /** Redelivers bounced messages that are due, and forgets old ones. Runs on the scheduler. */
    public void sweep() {
        long now = clock.getAsLong();
        List<Message> redeliver = new ArrayList<>();
        synchronized (this) {
            for (Iterator<Inbound> it = byKey.values().iterator(); it.hasNext(); ) {
                Inbound in = it.next();
                if (now - in.received >= TRACK_MILLIS) {
                    it.remove();
                    byId.remove(in.stanza.getID());
                    continue;
                }
                if (in.redeliverAt > 0 && in.redeliverAt <= now && !in.delivered) {
                    redeliver.add(in.stanza.createCopy());
                    in.redeliverInterval = Math.min(in.redeliverInterval * 2, MAX_REDELIVERY_MILLIS);
                    in.redeliverAt = now + in.redeliverInterval;
                }
            }
        }
        for (Message m : redeliver) {
            redeliveries.incrementAndGet();
            xmpp.accept(m);
        }
    }

    private void remember(Inbound in) {
        if (byKey.size() >= MAX_TRACKED) {
            Iterator<Inbound> oldest = byKey.values().iterator();
            Inbound dropped = oldest.next();
            oldest.remove();
            byId.remove(dropped.stanza.getID());
        }
        byKey.put(in.key, in);
        byId.put(in.stanza.getID(), in);
    }

    private void markDelivered(Inbound in) {
        in.redeliverAt = 0;
        if (in.delivered) return;
        in.delivered = true;
        if (send(in, GeoChatReceipt.Kind.DELIVERED)) deliveredSent.incrementAndGet();
    }

    private void markRead(Inbound in) {
        markDelivered(in);
        if (in.read) return;
        in.read = true;
        if (send(in, GeoChatReceipt.Kind.READ)) readSent.incrementAndGet();
    }

    /** Re-sends the furthest acknowledgement reached, since the operator evidently missed it. */
    private void resendState(Inbound in) {
        if (in.read) {
            send(in, GeoChatReceipt.Kind.READ);
        } else if (in.delivered) {
            send(in, GeoChatReceipt.Kind.DELIVERED);
        }
    }

    private boolean send(Inbound in, GeoChatReceipt.Kind kind) {
        try {
            return receipts.send(GeoChatReceipt.forMessage(kind, in.message, in.ackerUid, in.ackerCallsign));
        } catch (RuntimeException e) {
            // A lost receipt is recovered when the operator retransmits; it must not fail the caller.
            Log.warn("could not send a {} receipt to {}", kind, LogSafe.text(in.message.senderCallsign), e);
            return false;
        }
    }

    private static boolean sameSender(Inbound a, Inbound b) {
        return a.message.senderUid != null && a.message.senderUid.equals(b.message.senderUid);
    }

    private static String keyOf(GeoChatMessage message) {
        if (message == null || message.messageId == null || message.messageId.isBlank()) return null;
        return message.senderUid + "|" + message.messageId;
    }

    public synchronized Stats stats() {
        int unread = 0;
        for (Inbound in : byKey.values()) {
            if (!in.read) unread++;
        }
        return new Stats(byKey.size(), unread, deliveredSent.get(), readSent.get(), repeats.get(),
            redeliveries.get());
    }

    public record Stats(int tracked, int awaitingRead, long deliveredSent, long readSent, long repeats,
                        long redeliveries) {
    }
}
