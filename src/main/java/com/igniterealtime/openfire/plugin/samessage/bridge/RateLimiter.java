package com.igniterealtime.openfire.plugin.samessage.bridge;

import java.util.concurrent.atomic.AtomicLong;

/**
 * A token bucket protecting the radio link from the far faster network on the other side.
 *
 * <p>A busy MUC room can produce messages orders of magnitude faster than a MANET radio can carry
 * them. The bridge sheds the excess rather than queueing it, on the reasoning that a chat message
 * delivered minutes late is worse than useless — it is actively misleading in a tactical context —
 * and an unbounded queue would eventually take the server down with it.</p>
 *
 * <p>Refill is continuous rather than per-window so that a burst does not have to wait for a
 * window boundary, and the bucket allows a short burst up to its capacity, which matches how
 * people actually type.</p>
 */
public class RateLimiter {

    private final AtomicLong permitsPerMinute = new AtomicLong();
    private final AtomicLong dropped = new AtomicLong();

    private double tokens;
    private long lastRefillNanos;

    public RateLimiter(int permitsPerMinute) {
        setRate(permitsPerMinute);
        this.tokens = this.permitsPerMinute.get();
        this.lastRefillNanos = System.nanoTime();
    }

    public final void setRate(int newPermitsPerMinute) {
        permitsPerMinute.set(Math.max(1, newPermitsPerMinute));
    }

    public int rate() {
        return (int) permitsPerMinute.get();
    }

    /**
     * Takes one permit if available.
     *
     * @return true if the caller may transmit
     */
    public synchronized boolean tryAcquire() {
        long capacity = permitsPerMinute.get();
        long now = System.nanoTime();
        double elapsedMinutes = (now - lastRefillNanos) / 60_000_000_000d;
        lastRefillNanos = now;

        tokens = Math.min(capacity, tokens + elapsedMinutes * capacity);
        if (tokens >= 1d) {
            tokens -= 1d;
            return true;
        }
        dropped.incrementAndGet();
        return false;
    }

    public long droppedCount() {
        return dropped.get();
    }
}
