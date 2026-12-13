package com.igniterealtime.openfire.plugin.samessage.mesh;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.LongSupplier;
import java.util.function.Predicate;

/**
 * Every operator the bridge has heard, kept after their beacon goes stale so they stay in contact
 * lists and messages to them can wait for their return. A contact is forgotten when it has been off
 * the air for longer than the retention period, or when an admin forgets it; one on the air is never
 * forgotten. {@link MeshContactRegistry} still says who is on the air right now.
 */
public class KnownContacts {

    private static final Logger Log = LoggerFactory.getLogger(KnownContacts.class);

    /** Most operators remembered. A newcomer past it is treated as before: gone when off the air. */
    public static final int MAX_KNOWN = 1000;

    /** A last-seen time moved by less than this is not written; retention is counted in days. */
    static final long LAST_SEEN_WRITE_STEP_MILLIS = 5 * 60 * 1000L;

    private static final long DAY_MILLIS = 24 * 60 * 60 * 1000L;

    /** Told when a contact is forgotten, so it leaves contact lists and its held messages return. */
    public interface Listener {
        void onContactForgotten(KnownContact contact);
    }

    private final Map<String, KnownContact> byUid = new ConcurrentHashMap<>();
    private final List<Listener> listeners = new CopyOnWriteArrayList<>();
    private final LongSupplier clock;

    private volatile ContactStore store = ContactStore.NONE;
    private volatile boolean enabled = true;
    private volatile long retentionMillis;
    private volatile boolean warnedFull;

    public KnownContacts(LongSupplier clock) {
        this.clock = clock;
    }

    public void addListener(Listener listener) {
        listeners.add(listener);
    }

    /**
     * Applies the settings.
     *
     * @param enabled       whether operators are kept once off the air
     * @param retentionDays how long off the air before an operator is forgotten; 0 keeps them
     */
    public void configure(boolean enabled, int retentionDays) {
        this.enabled = enabled;
        this.retentionMillis = Math.max(0, retentionDays) * DAY_MILLIS;
    }

    public boolean isEnabled() {
        return enabled;
    }

    /** Reads the stored contacts; those already in memory win, as they are newer. */
    public void load(ContactStore source) {
        this.store = source == null ? ContactStore.NONE : source;
        if (!enabled) return;
        int loaded = 0;
        for (KnownContact c : store.loadContacts()) {
            if (byUid.size() >= MAX_KNOWN) break;
            if (byUid.putIfAbsent(c.uid, c) == null) loaded++;
        }
        if (loaded > 0) Log.info("remembered {} mesh contact(s) from before the restart", loaded);
    }

    /**
     * Records what a live beacon says about an operator, adding them if new.
     *
     * @return the display name they had before, if this beacon renamed them; otherwise null
     */
    public String remember(MeshContact live) {
        if (!enabled || live == null) return null;
        KnownContact known = byUid.get(live.uid);
        if (known != null) return known.update(live);

        if (byUid.size() >= MAX_KNOWN) {
            if (!warnedFull) {
                warnedFull = true;
                Log.warn("{} mesh contacts are already remembered; newer ones leave contact lists "
                    + "when they go off the air. Forget old ones on the ATAK Bridge page.", MAX_KNOWN);
            }
            return null;
        }
        long now = clock.getAsLong();
        KnownContact added = new KnownContact(live.uid, live.callsign, live.team, live.role,
            now, Math.max(live.lastSeen, now));
        added.dirty = true;
        byUid.putIfAbsent(live.uid, added);
        return null;
    }

    /** Whether this operator is kept in contact lists while off the air. */
    public boolean contains(String uid) {
        return uid != null && byUid.containsKey(uid);
    }

    public KnownContact get(String uid) {
        return uid == null ? null : byUid.get(uid);
    }

    public Collection<KnownContact> all() {
        return byUid.values();
    }

    public int size() {
        return byUid.size();
    }

    /** True once {@link #MAX_KNOWN} are remembered and newcomers are no longer kept. */
    public boolean isFull() {
        return byUid.size() >= MAX_KNOWN;
    }

    /**
     * Forgets one operator who is off the air: they leave contact lists and their held messages go
     * back to the senders.
     *
     * @return false if they are unknown or on the air
     */
    public boolean forget(String uid, Predicate<String> onAir) {
        if (uid == null || onAir.test(uid)) return false;
        KnownContact gone = byUid.remove(uid);
        if (gone == null) return false;
        store.deleteContact(uid);
        Log.info("forgot the mesh contact {}", gone);
        notifyForgotten(gone);
        return true;
    }

    /** Forgets every operator off the air that the test picks; returns how many. */
    public int forgetAll(Predicate<KnownContact> which, Predicate<String> onAir) {
        int forgotten = 0;
        for (KnownContact c : new ArrayList<>(byUid.values())) {
            if (which.test(c) && forget(c.uid, onAir)) forgotten++;
        }
        if (byUid.size() < MAX_KNOWN) warnedFull = false;
        return forgotten;
    }

    /** Forgets whoever has been off the air past the retention period. Runs on the scheduler. */
    public int sweep(Predicate<String> onAir) {
        long keep = retentionMillis;
        if (!enabled || keep <= 0) return 0;
        long cutoff = clock.getAsLong() - keep;
        return forgetAll(c -> c.lastSeen() < cutoff, onAir);
    }

    /**
     * Stops keeping operators: those off the air are forgotten as if their time ran out, and those on
     * the air are dropped quietly, so they leave contact lists when they go off the air, as before.
     */
    public void disable(Predicate<String> onAir) {
        enabled = false;
        forgetAll(c -> true, onAir);
        for (KnownContact c : new ArrayList<>(byUid.values())) {
            byUid.remove(c.uid);
            store.deleteContact(c.uid);
        }
    }

    /**
     * Writes what changed: new and renamed contacts, and last-seen times that moved enough to matter.
     * Takes the live registry's last-seen times first. Runs on the scheduler, off the receive thread.
     */
    public void flush(MeshContactRegistry live) {
        if (live != null) {
            for (MeshContact c : live.all()) {
                KnownContact known = byUid.get(c.uid);
                if (known != null) known.seen(c.lastSeen);
            }
        }
        for (KnownContact c : byUid.values()) {
            if (c.dirty || c.lastSeen() - c.storedLastSeen >= LAST_SEEN_WRITE_STEP_MILLIS) {
                store.saveContact(c);
            }
        }
    }

    /** Called when a beacon goes stale: the exact last-seen time is worth writing then. */
    public void wentOffAir(MeshContact live) {
        KnownContact known = live == null ? null : byUid.get(live.uid);
        if (known == null) return;
        known.seen(live.lastSeen);
        known.dirty = true;
    }

    private void notifyForgotten(KnownContact contact) {
        for (Listener l : listeners) {
            try {
                l.onContactForgotten(contact);
            } catch (RuntimeException e) {
                // One listener's failure must not keep the contact in the others' state.
                Log.warn("a listener failed while {} was being forgotten", contact, e);
            }
        }
    }
}
