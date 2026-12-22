package com.igniterealtime.openfire.plugin.samessage.bridge;

import com.igniterealtime.openfire.plugin.samessage.LogSafe;
import com.igniterealtime.openfire.plugin.samessage.cot.GeoChatMessage;
import com.igniterealtime.openfire.plugin.samessage.cot.GeoChatReceipt;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.xmpp.packet.JID;
import org.xmpp.packet.Message;
import org.xmpp.packet.Packet;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Predicate;

/**
 * XMPP → mesh delivery assurance: messages sent onto the radio wait here for the mesh's receipts.
 * Until a read receipt arrives they are retransmitted, unchanged, with a doubling interval; each
 * receipt is passed on to the XMPP sender as XEP-0184 or XEP-0333.
 */
public class MeshRetryQueue {

    private static final Logger Log = LoggerFactory.getLogger(MeshRetryQueue.class);

    /** Ceiling on messages awaiting receipts; the oldest is dropped past it. */
    static final int MAX_PENDING = 500;

    /** The longest the interval grows to, however many retransmits have gone unanswered. */
    static final long MAX_INTERVAL_MILLIS = 300_000L;

    /** How soon a retransmit the rate limiter refused is tried again. */
    static final long REFUSED_DELAY_MILLIS = 5_000L;

    /** Retransmits a message exactly as first sent; false if it did not leave. */
    public interface Transmitter {
        boolean retransmit(GeoChatMessage message);
    }

    /** Brings a one-to-one message's sender up to date before it is retransmitted. */
    public interface SenderRefresher {
        /**
         * @param writer the XMPP user who wrote the message
         * @return true if the new sender was only now beaconed, so the message should wait a tick for
         *         the mesh to know them
         */
        boolean refresh(GeoChatMessage message, JID writer);
    }

    /** Who sent a message from XMPP, and which acknowledgements their client asked for. */
    public record Origin(JID user, JID contactJid, String xmppId, boolean wantsReceipt, boolean markable) {

        /** The origin of a one-to-one message, read from the stanza the user sent. */
        public static Origin of(Message message) {
            return new Origin(message.getFrom(), message.getTo(), message.getID(),
                XmppReceipts.requestsReceipt(message), XmppReceipts.isMarkable(message));
        }
    }

    private static final class Pending {
        final GeoChatMessage message;
        final Origin origin;
        final boolean retransmit;
        final long firstSent;
        /** The one-to-one recipient's UID; null for a room message, which never pauses. */
        final String recipientUid;
        long interval;
        long nextAt;
        int attempts;
        boolean delivered;
        /** Time spent with the recipient off the air, which does not count against the window. */
        long offAirMillis;
        long lastChecked;

        Pending(GeoChatMessage message, Origin origin, boolean retransmit, String recipientUid,
                long now, long interval) {
            this.message = message;
            this.origin = origin;
            this.retransmit = retransmit;
            this.recipientUid = recipientUid;
            this.firstSent = now;
            this.lastChecked = now;
            this.interval = interval;
            this.nextAt = now + interval;
        }
    }

    private final Transmitter transmitter;
    private final Consumer<Packet> xmpp;
    private final LongSupplier clock;

    /** Message id → the message awaiting its read receipt, oldest first. Guarded by {@code this}. */
    private final Map<String, Pending> pending = new LinkedHashMap<>();

    private volatile boolean retryDirect = true;
    private volatile boolean retryRooms;
    private volatile boolean forwardReceipts = true;
    private volatile long intervalMillis = 20_000L;
    private volatile long windowMillis = 1_800_000L;

    /** Set by the manager; leaves every message as first sent by default. */
    private volatile SenderRefresher senderRefresher = (message, writer) -> false;

    /** Whether a one-to-one recipient is on the air; retransmits to one who is not wait for them. */
    private volatile Predicate<String> onAir = uid -> true;

    /** Longest a message waits for its recipient to come back; 0 waits as long as they are known. */
    private volatile long offAirLimitMillis;

    private final AtomicLong retransmits = new AtomicLong();
    private final AtomicLong confirmedRead = new AtomicLong();
    private final AtomicLong confirmedDelivered = new AtomicLong();
    private final AtomicLong gaveUp = new AtomicLong();

    public MeshRetryQueue(Transmitter transmitter, Consumer<Packet> xmpp, LongSupplier clock) {
        this.transmitter = transmitter;
        this.xmpp = xmpp;
        this.clock = clock;
    }

    public void configure(boolean retryDirect, boolean retryRooms, boolean forwardReceipts,
                          int intervalSeconds, int windowSeconds) {
        this.retryDirect = retryDirect;
        this.retryRooms = retryRooms;
        this.forwardReceipts = forwardReceipts;
        if (intervalSeconds > 0) this.intervalMillis = intervalSeconds * 1000L;
        if (windowSeconds > 0) this.windowMillis = windowSeconds * 1000L;
    }

    /**
     * Lets a retransmit follow its writer to their relayed operator. A message written before a TAK
     * Server relayed the writer's operator went out under their own UID, which the mesh may never have
     * seen; once the operator is known, the next retransmit goes as them, with the same message id, so
     * receipts still match. Only until the first receipt: after that the recipient has the message,
     * and a new sender would show it a second time in another conversation.
     */
    public void setSenderRefresher(SenderRefresher refresher) {
        this.senderRefresher = refresher == null ? (message, writer) -> false : refresher;
    }

    /**
     * Pauses retransmits to recipients who are off the air: the window does not run while they are
     * away, and they get the message again as soon as they are back ({@link #resume}).
     *
     * @param onAir          whether a contact UID is on the air
     * @param offAirLimitHours give up on a message whose recipient has been away this long; 0 never
     */
    public void setOnAir(Predicate<String> onAir, int offAirLimitHours) {
        this.onAir = onAir == null ? uid -> true : onAir;
        this.offAirLimitMillis = Math.max(0, offAirLimitHours) * 3_600_000L;
    }

    /**
     * Records a one-to-one message just transmitted. It is tracked even with retries off, so its
     * receipts still reach the sender.
     */
    public void trackDirect(GeoChatMessage message, Origin origin) {
        trackDirect(message, origin, null);
    }

    /** As {@link #trackDirect(GeoChatMessage, Origin)}, naming the recipient, so retries can wait for them. */
    public void trackDirect(GeoChatMessage message, Origin origin, String recipientUid) {
        if (!retryDirect && !(forwardReceipts && origin != null && origin.xmppId() != null)) return;
        track(message, origin, retryDirect, recipientUid);
    }

    /** Records a room message just transmitted; tracked only when room retries are on. */
    public void trackRoom(GeoChatMessage message) {
        if (retryRooms) track(message, null, true, null);
    }

    /** A recipient is back on the air: what they have not acknowledged goes again at the next tick. */
    public synchronized void resume(String recipientUid) {
        if (recipientUid == null) return;
        long now = clock.getAsLong();
        for (Pending p : pending.values()) {
            if (recipientUid.equals(p.recipientUid) && p.retransmit && !p.delivered) p.nextAt = now;
        }
    }

    /** A recipient was forgotten: their messages are no longer retried. */
    public synchronized void forget(String recipientUid) {
        if (recipientUid == null) return;
        for (Iterator<Pending> it = pending.values().iterator(); it.hasNext(); ) {
            Pending p = it.next();
            if (!recipientUid.equals(p.recipientUid)) continue;
            it.remove();
            if (p.retransmit) gaveUp.incrementAndGet();
        }
    }

    private synchronized void track(GeoChatMessage message, Origin origin, boolean retransmit, String recipientUid) {
        if (message == null || message.messageId == null) return;
        if (pending.size() >= MAX_PENDING) {
            Iterator<Map.Entry<String, Pending>> oldest = pending.entrySet().iterator();
            Pending dropped = oldest.next().getValue();
            oldest.remove();
            gaveUp.incrementAndGet();
            Log.warn("{} messages already await a receipt from the mesh; no longer retrying the "
                + "oldest, to '{}'", MAX_PENDING, LogSafe.text(dropped.message.chatroom));
        }
        pending.put(message.messageId,
            new Pending(message, origin, retransmit, recipientUid, clock.getAsLong(), intervalMillis));
    }

    /**
     * Acts on a receipt from the mesh. A read receipt ends the retries; a delivered one slows them to
     * the longest interval, where they serve only to recover a read receipt lost on the air.
     *
     * @return true if the receipt was for one of our messages
     */
    public boolean onReceipt(GeoChatReceipt receipt) {
        if (receipt == null || receipt.messageId == null) return false;
        Pending p;
        boolean read = receipt.kind == GeoChatReceipt.Kind.READ;
        boolean newlyDelivered;
        synchronized (this) {
            p = pending.get(receipt.messageId);
            if (p == null) return false;
            newlyDelivered = !p.delivered;
            p.delivered = true;
            if (read) {
                pending.remove(receipt.messageId);
            } else {
                p.interval = Math.max(p.interval, MAX_INTERVAL_MILLIS);
                p.nextAt = Math.max(p.nextAt, clock.getAsLong() + p.interval);
            }
        }
        if (newlyDelivered) confirmedDelivered.incrementAndGet();
        if (read) {
            confirmedRead.incrementAndGet();
            Log.debug("the mesh read our message {} after {} retransmit(s)", LogSafe.text(receipt.messageId), p.attempts);
        }
        forward(p, newlyDelivered, read);
        return true;
    }

    /** Passes what the mesh acknowledged on to the XMPP sender: delivered first, then read. */
    private void forward(Pending p, boolean delivered, boolean read) {
        Origin o = p.origin;
        if (!forwardReceipts || o == null || o.user() == null || o.contactJid() == null) return;
        JID to = o.user().asBareJID();
        if (delivered) send(XmppReceipts.ackFor(o.contactJid(), to, o.xmppId(), false, o.wantsReceipt(), o.markable()));
        if (read) send(XmppReceipts.ackFor(o.contactJid(), to, o.xmppId(), true, o.wantsReceipt(), o.markable()));
    }

    private void send(Message ack) {
        if (ack == null || xmpp == null) return;
        try {
            xmpp.accept(ack);
        } catch (RuntimeException e) {
            // Only the tick on the sender's screen is lost; the mesh has the message either way.
            Log.warn("could not pass a mesh receipt on to {}", ack.getTo(), e);
        }
    }

    /** Retransmits whatever is due and gives up on what has waited past the window. Runs on the scheduler. */
    public void tick() {
        long now = clock.getAsLong();
        for (Pending p : due(now)) {
            // Left due, so it goes at the next tick.
            if (refreshSender(p)) continue;
            boolean sent = transmitter.retransmit(p.message);
            synchronized (this) {
                if (!pending.containsKey(p.message.messageId)) continue;    // a receipt arrived meanwhile
                if (sent) {
                    p.attempts++;
                    retransmits.incrementAndGet();
                    p.interval = Math.min(p.interval * 2, Math.max(MAX_INTERVAL_MILLIS, intervalMillis));
                    p.nextAt = now + p.interval;
                } else {
                    p.nextAt = now + REFUSED_DELAY_MILLIS;
                }
            }
        }
    }

    /** Brings the sender of an unacknowledged one-to-one message up to date; true if it should wait. */
    private boolean refreshSender(Pending p) {
        boolean unacknowledged;
        synchronized (this) {
            unacknowledged = !p.delivered;
        }
        if (!unacknowledged || p.recipientUid == null || p.origin == null || p.origin.user() == null) return false;
        try {
            return senderRefresher.refresh(p.message, p.origin.user());
        } catch (RuntimeException e) {
            // The retransmit goes as first sent: no worse than before.
            Log.warn("could not bring the sender of message {} up to date", LogSafe.text(p.message.messageId), e);
            return false;
        }
    }

    /**
     * Takes the expired entries out, and returns those due a retransmit. Time with the recipient off
     * the air is not counted against the window, and nothing is sent to them meanwhile.
     */
    private synchronized List<Pending> due(long now) {
        List<Pending> due = new ArrayList<>();
        long offAirLimit = offAirLimitMillis;
        for (Iterator<Pending> it = pending.values().iterator(); it.hasNext(); ) {
            Pending p = it.next();
            boolean away = p.recipientUid != null && !onAir.test(p.recipientUid);
            if (away) p.offAirMillis += Math.max(0, now - p.lastChecked);
            p.lastChecked = now;

            boolean windowSpent = now - p.firstSent - p.offAirMillis >= windowMillis;
            boolean awayTooLong = away && offAirLimit > 0 && p.offAirMillis >= offAirLimit;
            if (windowSpent || awayTooLong) {
                it.remove();
                if (p.retransmit) {
                    gaveUp.incrementAndGet();
                    Log.info("no read receipt from the mesh for message {} to '{}' after {} retransmit(s); "
                        + "giving up", LogSafe.text(p.message.messageId), LogSafe.text(p.message.chatroom), p.attempts);
                }
                continue;
            }
            if (!away && p.retransmit && p.nextAt <= now) due.add(p);
        }
        return due;
    }

    public synchronized int pendingCount() {
        return pending.size();
    }

    public Stats stats() {
        return new Stats(pendingCount(), retransmits.get(), confirmedDelivered.get(), confirmedRead.get(), gaveUp.get());
    }

    public record Stats(int pending, long retransmits, long delivered, long read, long gaveUp) {
    }
}
