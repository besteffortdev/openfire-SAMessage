package com.igniterealtime.openfire.plugin.samessage.bridge;

import com.igniterealtime.openfire.plugin.samessage.LogSafe;
import com.igniterealtime.openfire.plugin.samessage.mesh.ContactStore;
import com.igniterealtime.openfire.plugin.samessage.mesh.MeshContact;
import org.dom4j.DocumentException;
import org.dom4j.DocumentHelper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.xmpp.packet.Message;
import org.xmpp.packet.Packet;
import org.xmpp.packet.PacketError;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Predicate;

/**
 * One-to-one messages from XMPP to operators who are off the air, waiting for their beacon to come
 * back. They go out in the order they were written, through the usual path, so they are retransmitted
 * until read like any other. A message that waits too long, or whose operator is forgotten, goes back
 * to its sender as an error. Stored, so a restart does not lose them.
 */
public class HeldMessages {

    private static final Logger Log = LoggerFactory.getLogger(HeldMessages.class);

    /** Most messages waiting for one operator; one more is refused at once, not dropped later. */
    static final int MAX_PER_CONTACT = 100;

    /** Most messages waiting in all. */
    static final int MAX_TOTAL = 1000;

    private static final long HOUR_MILLIS = 60 * 60 * 1000L;

    /** What became of a message offered to {@link #hold}. */
    public enum Outcome { HELD, FULL }

    /** What became of one held message when its operator was back. */
    public enum Result {
        /** On the air: it is no longer held. */
        SENT,
        /** The sender's own beacon has just gone out; try again once it has settled. */
        WAIT,
        /** It could not go now, for instance past the outbound limit; try at the next tick. */
        RETRY_LATER
    }

    /** Sends one held message to an operator who is back on the air. */
    public interface Sender {
        Result send(MeshContact recipient, Message stanza);
    }

    private record Held(String id, String contactUid, long heldAt, Message stanza) {
    }

    /** Contact UID → their messages, oldest first. Guarded by {@code this}. */
    private final Map<String, Deque<Held>> byContact = new LinkedHashMap<>();
    private int total;

    /** Serialises the scheduler's sending with expiry and returns, which may run on other threads. */
    private final Object sending = new Object();

    private final Consumer<Packet> xmpp;
    private final LongSupplier clock;
    private final AtomicLong sequence = new AtomicLong();
    private final AtomicBoolean releaseScheduled = new AtomicBoolean();

    private volatile ContactStore store = ContactStore.NONE;
    private volatile long maxAgeMillis = 72 * HOUR_MILLIS;
    private volatile Function<String, MeshContact> onAir = uid -> null;
    private volatile Sender sender;
    private volatile ScheduledExecutorService scheduler;
    private volatile long settleMillis;

    private final AtomicLong heldCount = new AtomicLong();
    private final AtomicLong releasedCount = new AtomicLong();
    private final AtomicLong returnedCount = new AtomicLong();

    public HeldMessages(Consumer<Packet> xmpp, LongSupplier clock) {
        this.xmpp = xmpp;
        this.clock = clock;
    }

    /** @param maxAgeHours how long a message waits before it goes back to its sender; 0 waits as long as the operator is known */
    public void configure(int maxAgeHours) {
        this.maxAgeMillis = Math.max(0, maxAgeHours) * HOUR_MILLIS;
    }

    /**
     * Connects the queue to the bridge.
     *
     * @param onAir        the live contact for a UID, or null while they are off the air
     * @param sender       sends one message to a contact who is back
     * @param scheduler    where sending runs; null only sends from {@link #release()} calls
     * @param settleMillis how long to wait after a sender's first beacon before their message follows it
     */
    public void wire(Function<String, MeshContact> onAir, Sender sender,
                     ScheduledExecutorService scheduler, long settleMillis) {
        this.onAir = onAir;
        this.sender = sender;
        this.scheduler = scheduler;
        this.settleMillis = Math.max(0, settleMillis);
    }

    /** Reads the stored messages, so those held before a restart still go out. */
    public void load(ContactStore source) {
        this.store = source == null ? ContactStore.NONE : source;
        int loaded = 0;
        for (ContactStore.HeldRow row : store.loadHeld()) {
            Message stanza = parse(row.stanzaXml());
            if (stanza == null) {
                store.deleteHeld(row.id());
                continue;
            }
            synchronized (this) {
                byContact.computeIfAbsent(row.contactUid(), k -> new ArrayDeque<>())
                    .addLast(new Held(row.id(), row.contactUid(), row.heldAt(), stanza));
                total++;
            }
            loaded++;
        }
        if (loaded > 0) Log.info("{} message(s) are still waiting for mesh operators to come back", loaded);
    }

    /**
     * Holds a message for an operator who is off the air, or who already has messages waiting, which
     * must go first.
     */
    public Outcome hold(String contactUid, Message stanza) {
        long now = clock.getAsLong();
        Held held;
        synchronized (this) {
            Deque<Held> queue = byContact.get(contactUid);
            if (total >= MAX_TOTAL || (queue != null && queue.size() >= MAX_PER_CONTACT)) return Outcome.FULL;
            // Zero-padded, so the stored rows sort into the order they were written.
            held = new Held(String.format("%015d-%09d", now, sequence.incrementAndGet()), contactUid, now,
                stanza.createCopy());
            byContact.computeIfAbsent(contactUid, k -> new ArrayDeque<>()).addLast(held);
            total++;
        }
        store.saveHeld(new ContactStore.HeldRow(held.id(), contactUid, now, stanza.toXML()));
        heldCount.incrementAndGet();
        Log.debug("holding a message from {} until {} is back on the air", stanza.getFrom(), LogSafe.text(contactUid));
        // The operator may be back already, with older messages still ahead of this one.
        if (onAir.apply(contactUid) != null) requestRelease(0);
        return Outcome.HELD;
    }

    public synchronized boolean hasHeld(String contactUid) {
        Deque<Held> queue = byContact.get(contactUid);
        return queue != null && !queue.isEmpty();
    }

    public synchronized int count(String contactUid) {
        Deque<Held> queue = byContact.get(contactUid);
        return queue == null ? 0 : queue.size();
    }

    public synchronized int total() {
        return total;
    }

    /** Sends what is waiting for anyone back on the air, soon, on the scheduler. */
    public void requestRelease(long delayMillis) {
        ScheduledExecutorService s = scheduler;
        if (s == null || !releaseScheduled.compareAndSet(false, true)) return;
        try {
            s.schedule(() -> {
                releaseScheduled.set(false);
                release();
            }, Math.max(0, delayMillis), TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException e) {
            // Stopping: the messages stay stored and go out after the restart.
            releaseScheduled.set(false);
        }
    }

    /**
     * Sends, in order, the messages of every operator who is back on the air. Stops at the first
     * message that cannot go yet, so none overtakes another. Runs on the scheduler.
     */
    public void release() {
        Sender s = sender;
        if (s == null) return;
        synchronized (sending) {
            for (String uid : waitingContacts()) {
                MeshContact live = onAir.apply(uid);
                if (live == null) continue;
                if (!releaseFor(uid, live, s)) return;
            }
        }
    }

    /** @return false if the outbound side refused, so nobody else should be tried this time */
    private boolean releaseFor(String uid, MeshContact live, Sender s) {
        while (true) {
            Held next;
            synchronized (this) {
                Deque<Held> queue = byContact.get(uid);
                next = queue == null ? null : queue.peekFirst();
            }
            if (next == null) return true;

            Result result;
            try {
                result = s.send(live, next.stanza());
            } catch (RuntimeException e) {
                Log.warn("could not send a held message to {}; it stays held", live, e);
                return false;
            }
            switch (result) {
                case SENT -> {
                    remove(next);
                    releasedCount.incrementAndGet();
                }
                case WAIT -> {
                    requestRelease(settleMillis);
                    return true;        // this sender's beacon is settling; others may go meanwhile
                }
                default -> {
                    return false;
                }
            }
        }
    }

    /** Returns to their senders the messages that have waited longer than the limit. Runs on the scheduler. */
    public void expire() {
        long limit = maxAgeMillis;
        if (limit <= 0) return;
        long cutoff = clock.getAsLong() - limit;
        long hours = limit / HOUR_MILLIS;
        synchronized (sending) {
            for (Held h : matching(h -> h.heldAt() < cutoff)) {
                giveBack(h, "not delivered: the operator did not come back on the air within "
                    + hours + " hour" + (hours == 1 ? "" : "s"));
            }
        }
    }

    /** Returns every message waiting for one operator, for instance when they are forgotten. */
    public int returnAll(String contactUid, String reason) {
        synchronized (sending) {
            List<Held> theirs = matching(h -> h.contactUid().equals(contactUid));
            for (Held h : theirs) giveBack(h, reason);
            return theirs.size();
        }
    }

    private void giveBack(Held h, String reason) {
        remove(h);
        returnedCount.incrementAndGet();
        try {
            xmpp.accept(MeshComponent.bounceOf(h.stanza(), PacketError.Condition.recipient_unavailable, reason));
        } catch (RuntimeException e) {
            Log.warn("could not return a held message to {}", h.stanza().getFrom(), e);
        }
    }

    private synchronized List<String> waitingContacts() {
        return new ArrayList<>(byContact.keySet());
    }

    private synchronized List<Held> matching(Predicate<Held> test) {
        List<Held> out = new ArrayList<>();
        for (Deque<Held> queue : byContact.values()) {
            for (Held h : queue) {
                if (test.test(h)) out.add(h);
            }
        }
        return out;
    }

    private void remove(Held h) {
        boolean removed;
        synchronized (this) {
            Deque<Held> queue = byContact.get(h.contactUid());
            removed = queue != null && queue.remove(h);
            if (removed) total--;
            if (queue != null && queue.isEmpty()) byContact.remove(h.contactUid());
        }
        if (removed) store.deleteHeld(h.id());
    }

    private static Message parse(String xml) {
        try {
            return new Message(DocumentHelper.parseText(xml).getRootElement(), true);
        } catch (DocumentException | RuntimeException e) {
            Log.warn("dropping a stored held message that could not be read back", e);
            return null;
        }
    }

    public Stats stats() {
        return new Stats(total(), heldCount.get(), releasedCount.get(), returnedCount.get());
    }

    /**
     * @param waiting  held now
     * @param held     held since the plugin started
     * @param released sent once their operator was back
     * @param returned given back to their senders
     */
    public record Stats(int waiting, long held, long released, long returned) {
    }
}
