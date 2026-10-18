package com.igniterealtime.openfire.plugin.samessage.mesh;

import com.igniterealtime.openfire.plugin.samessage.LogSafe;
import com.igniterealtime.openfire.plugin.samessage.cot.CotEvent;
import org.dom4j.Element;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Tracks who is currently reachable on the mesh, built passively from situational-awareness
 * beacons.
 *
 * <p>ATAK clients beacon their position every few seconds to a minute, carrying a callsign and a
 * team. That is enough to maintain a live roster without transmitting anything, which matters on a
 * bandwidth-limited link: the bridge is a pure listener as far as presence is concerned.</p>
 *
 * <p>Expiry is driven by each event's own CoT stale <em>interval</em> plus a grace period rather
 * than a fixed timeout, because clients choose their own beacon interval — a fixed timeout would
 * evict slow beaconers and keep dead fast ones. The interval is measured from our clock on
 * receipt, never from the sender's absolute stale timestamp; see {@link #staleIntervalOf}.</p>
 *
 * <h2>Bounded, because every input is invented by whoever sends it</h2>
 * A UID and a stale interval are just fields in an unauthenticated datagram. Without limits, a
 * flood of beacons with random UIDs and a stale time a century out became contacts that never
 * expired — each one a room occupant and, with roster sharing on, an entry pushed to every user's
 * contact list. Both are now capped: {@link #MAX_CONTACTS} on how many are tracked, and
 * {@link #MAX_STALE_INTERVAL_MILLIS} on how long one beacon can keep a contact alive.
 */
public class MeshContactRegistry {

    private static final Logger Log = LoggerFactory.getLogger(MeshContactRegistry.class);

    /**
     * Most contacts tracked at once. A tactical mesh is dozens of operators, a large one a few
     * hundred; past this point the growth is a flood, not a deployment.
     *
     * <p>When full, <em>new</em> contacts are refused and existing ones keep updating. Evicting the
     * oldest instead would hand a flood the power to push real operators out of the rooms; refusing
     * costs only newcomers, and only until the flood's contacts expire.</p>
     */
    static final int MAX_CONTACTS = 500;

    /**
     * Longest stale interval honoured from a beacon. Well beyond any beacon rate ATAK offers, so a
     * real contact is never cut short, while a sender asking to be remembered for years is
     * remembered for an hour.
     */
    static final long MAX_STALE_INTERVAL_MILLIS = 60 * 60 * 1000L;

    /** Notified as contacts appear and disappear, so rooms can add and remove virtual occupants. */
    public interface Listener {
        void onContactAppeared(MeshContact contact);

        void onContactUpdated(MeshContact contact, String previousCallsign, String previousTeam);

        void onContactExpired(MeshContact contact);
    }

    private final Map<String, MeshContact> contacts = new ConcurrentHashMap<>();
    private final List<Listener> listeners = new CopyOnWriteArrayList<>();

    private volatile long graceMillis = 60_000L;

    /** Set while new contacts are being refused, so the warning is one line rather than a flood. */
    private final AtomicBoolean atCapacity = new AtomicBoolean();

    public void addListener(Listener listener) {
        listeners.add(listener);
    }

    public void setGraceSeconds(int seconds) {
        this.graceMillis = Math.max(0, seconds) * 1000L;
    }

    /**
     * Folds a situational-awareness event into the roster. Ignores anything that is not an SA
     * event or carries no usable UID.
     *
     * @return the contact, or null if the event was not usable or the registry is full
     */
    public MeshContact observe(CotEvent event) {
        if (event == null || !event.isSituationalAwareness()) return null;
        if (event.uid == null || event.uid.isBlank()) return null;

        String callsign = attr(event, "contact", "callsign");
        String team = attr(event, "__group", "name");
        String role = attr(event, "__group", "role");

        long now = System.currentTimeMillis();
        long expiresAt = now + staleIntervalOf(event) + graceMillis;

        boolean[] created = {false};
        String[] previous = new String[2];

        MeshContact contact = contacts.compute(event.uid, (uid, existing) -> {
            if (existing == null) {
                if (contacts.size() >= MAX_CONTACTS) return null;
                created[0] = true;
                existing = new MeshContact(uid);
            } else {
                previous[0] = existing.callsign;
                previous[1] = existing.team;
            }
            if (callsign != null && !callsign.isBlank()) existing.callsign = callsign;
            if (team != null && !team.isBlank()) existing.team = team;
            if (role != null && !role.isBlank()) existing.role = role;
            existing.lastSeen = now;
            existing.expiresAt = expiresAt;
            existing.lat = event.lat;
            existing.lon = event.lon;
            return existing;
        });
        if (contact == null) {
            refused();
            return null;
        }

        if (created[0]) {
            Log.debug("mesh contact appeared: {}", contact);
            notifyAppeared(contact);
        } else if (changed(previous[0], contact.callsign) || changed(previous[1], contact.team)) {
            // A callsign or team change matters: it is a rename or a re-tasking, and the room
            // roster has to follow it.
            Log.debug("mesh contact updated: {} (was {}/{})", contact, LogSafe.text(previous[0]),
                LogSafe.text(previous[1]));
            notifyUpdated(contact, previous[0], previous[1]);
        }
        return contact;
    }

    /**
     * How long the sender considers its own report valid, as a duration.
     *
     * <p>Deliberately a duration and not the event's absolute {@code stale} timestamp. Those
     * timestamps are stamped by the <em>sender's</em> clock, and mesh devices routinely have no
     * time source at all — measured live, a WinTAK client was 44 minutes behind the Openfire host,
     * so every beacon it sent was already stale on arrival. Anchoring to the absolute value made
     * each 3-second beacon re-create the contact and every sweep evict it again, flapping the
     * occupant in and out of the room; a clock skewed the other way would have kept a dead contact
     * in the roster forever. Taking only the interval keeps the client's intent — which is the part
     * it actually knows — and measures it against our own clock, which we trust.</p>
     *
     * <p>Zero when the event carries no usable interval, leaving expiry to the grace period alone.
     * That covers a missing stale time and also a sender whose start/stale are inverted or equal.
     * Note that ATAK's interval can be very short: the observed client sends
     * {@code stale = start + 3s}, matching its beacon rate, so the grace period is doing most of
     * the work in practice and should not be trimmed to nothing.</p>
     *
     * <p>Capped at {@link #MAX_STALE_INTERVAL_MILLIS}. Uncapped, the sender alone decided how long
     * a contact outlived its last beacon — up to forever.</p>
     */
    private static long staleIntervalOf(CotEvent event) {
        if (event.startTime <= 0 || event.staleTime <= event.startTime) return 0L;
        return Math.min(event.staleTime - event.startTime, MAX_STALE_INTERVAL_MILLIS);
    }

    /**
     * Records that a contact is alive because they said something, even without a position beacon.
     * A GeoChat message is proof of presence, and on a quiet or lossy link it may be the only
     * evidence for a while.
     *
     * @return the contact, created if this is the first thing heard from them; null for a blank
     *         UID, or when the registry is full and this would be a new contact
     */
    public MeshContact touch(String uid, String callsign) {
        if (uid == null || uid.isBlank()) return null;

        long now = System.currentTimeMillis();
        boolean[] created = {false};
        String[] previous = new String[2];

        MeshContact contact = contacts.compute(uid, (key, existing) -> {
            if (existing == null) {
                if (contacts.size() >= MAX_CONTACTS) return null;
                created[0] = true;
                existing = new MeshContact(key);
            } else {
                previous[0] = existing.callsign;
                previous[1] = existing.team;
            }
            if (callsign != null && !callsign.isBlank()) existing.callsign = callsign;
            existing.lastSeen = now;
            // No stale time to work from here, so extend by the grace period only. A real beacon
            // will replace this with the client's own figure.
            existing.expiresAt = Math.max(existing.expiresAt, now + graceMillis);
            return existing;
        });
        if (contact == null) {
            refused();
            return null;
        }

        if (created[0]) {
            Log.debug("mesh contact appeared via chat: {}", contact);
            notifyAppeared(contact);
        } else if (changed(previous[0], contact.callsign)) {
            notifyUpdated(contact, previous[0], previous[1]);
        }
        return contact;
    }

    /** Evicts contacts whose beacons have stopped. Called periodically. */
    public void sweep() {
        long now = System.currentTimeMillis();
        for (MeshContact contact : new ArrayList<>(contacts.values())) {
            if (!contact.isExpired(now)) continue;
            if (contacts.remove(contact.uid, contact)) {
                Log.debug("mesh contact expired: {}", contact);
                for (Listener l : listeners) {
                    try {
                        l.onContactExpired(contact);
                    } catch (Exception e) {
                        Log.warn("listener failed on contact expiry for {}", LogSafe.text(contact.uid), e);
                    }
                }
            }
        }
        if (contacts.size() < MAX_CONTACTS && atCapacity.compareAndSet(true, false)) {
            Log.info("mesh contacts are below the limit of {} again; new contacts are accepted", MAX_CONTACTS);
        }
    }

    public MeshContact get(String uid) {
        return uid == null ? null : contacts.get(uid);
    }

    public Collection<MeshContact> all() {
        return new ArrayList<>(contacts.values());
    }

    public int size() {
        return contacts.size();
    }

    /**
     * Contacts on one ATAK team, matched case-insensitively — team names arrive with inconsistent
     * capitalisation across client versions.
     */
    public List<MeshContact> onTeam(String team) {
        if (team == null) return List.of();
        String wanted = team.strip().toLowerCase(Locale.ROOT);
        List<MeshContact> out = new ArrayList<>();
        for (MeshContact c : contacts.values()) {
            if (c.team != null && c.team.strip().toLowerCase(Locale.ROOT).equals(wanted)) out.add(c);
        }
        return out;
    }

    public void clear() {
        contacts.clear();
        atCapacity.set(false);
    }

    /** True while new contacts are being refused because {@link #MAX_CONTACTS} are tracked. */
    public boolean isAtCapacity() {
        return atCapacity.get();
    }

    private void refused() {
        if (atCapacity.compareAndSet(false, true)) {
            Log.warn("tracking {} mesh contacts, the most allowed; new contacts are ignored until "
                + "some expire. A real mesh is rarely this large — a flood of invented UIDs looks "
                + "exactly like this", MAX_CONTACTS);
        }
    }

    private void notifyAppeared(MeshContact contact) {
        for (Listener l : listeners) {
            try {
                l.onContactAppeared(contact);
            } catch (Exception e) {
                Log.warn("listener failed on contact appearance for {}", contact.uid, e);
            }
        }
    }

    private void notifyUpdated(MeshContact contact, String previousCallsign, String previousTeam) {
        for (Listener l : listeners) {
            try {
                l.onContactUpdated(contact, previousCallsign, previousTeam);
            } catch (Exception e) {
                Log.warn("listener failed on contact update for {}", contact.uid, e);
            }
        }
    }

    private static boolean changed(String before, String after) {
        return before != null && after != null && !before.equals(after);
    }

    private static String attr(CotEvent event, String element, String attribute) {
        Element el = event.detailChild(element);
        return el == null ? null : el.attributeValue(attribute);
    }
}
