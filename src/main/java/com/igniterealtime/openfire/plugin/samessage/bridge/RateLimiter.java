package com.igniterealtime.openfire.plugin.samessage.bridge;

import java.util.concurrent.atomic.AtomicLong;

/**
 * A token bucket that protects the radio link from the far faster network on the other side. The
 * excess is dropped rather than queued: a chat message delivered minutes late misleads.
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
     * Takes one permit if available. Refill is continuous, so a burst up to the capacity never waits
     * for a window boundary.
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
