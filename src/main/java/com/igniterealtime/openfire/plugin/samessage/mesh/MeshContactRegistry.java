package com.igniterealtime.openfire.plugin.samessage.mesh;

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

/**
 * Tracks who is currently reachable on the mesh, built passively from situational-awareness
 * beacons.
 *
 * <p>ATAK clients beacon their position every few seconds to a minute, carrying a callsign and a
 * team. That is enough to maintain a live roster without transmitting anything, which matters on a
 * bandwidth-limited link: the bridge is a pure listener as far as presence is concerned.</p>
 *
 * <p>Expiry is driven by each event's own CoT {@code stale} time plus a grace period rather than a
 * fixed timeout, because clients choose their own beacon interval — a fixed timeout would evict
 * slow beaconers and keep dead fast ones.</p>
 */
public class MeshContactRegistry {

    private static final Logger Log = LoggerFactory.getLogger(MeshContactRegistry.class);

    /** Notified as contacts appear and disappear, so rooms can add and remove virtual occupants. */
    public interface Listener {
        void onContactAppeared(MeshContact contact);

        void onContactUpdated(MeshContact contact, String previousCallsign, String previousTeam);

        void onContactExpired(MeshContact contact);
    }

    private final Map<String, MeshContact> contacts = new ConcurrentHashMap<>();
    private final List<Listener> listeners = new CopyOnWriteArrayList<>();

    private volatile long graceMillis = 60_000L;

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
     * @return the contact, or null if the event was not usable
     */
    public MeshContact observe(CotEvent event) {
        if (event == null || !event.isSituationalAwareness()) return null;
        if (event.uid == null || event.uid.isBlank()) return null;

        String callsign = attr(event, "contact", "callsign");
        String team = attr(event, "__group", "name");
        String role = attr(event, "__group", "role");

        long now = System.currentTimeMillis();
        // A beacon with no stale time of its own still has to expire eventually; fall back to the
        // grace period alone rather than treating it as valid forever.
        long expiresAt = (event.staleTime > 0 ? event.staleTime : now) + graceMillis;

        boolean[] created = {false};
        String[] previous = new String[2];

        MeshContact contact = contacts.compute(event.uid, (uid, existing) -> {
            if (existing == null) {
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

        if (created[0]) {
            Log.debug("mesh contact appeared: {}", contact);
            notifyAppeared(contact);
        } else if (changed(previous[0], contact.callsign) || changed(previous[1], contact.team)) {
            // A callsign or team change matters: it is a rename or a re-tasking, and the room
            // roster has to follow it.
            Log.debug("mesh contact updated: {} (was {}/{})", contact, previous[0], previous[1]);
            notifyUpdated(contact, previous[0], previous[1]);
        }
        return contact;
    }

    /**
     * Records that a contact is alive because they said something, even without a position beacon.
     * A GeoChat message is proof of presence, and on a quiet or lossy link it may be the only
     * evidence for a while.
     *
     * @return the contact, created if this is the first thing heard from them
     */
    public MeshContact touch(String uid, String callsign) {
        if (uid == null || uid.isBlank()) return null;

        long now = System.currentTimeMillis();
        boolean[] created = {false};
        String[] previous = new String[2];

        MeshContact contact = contacts.compute(uid, (key, existing) -> {
            if (existing == null) {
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
                        Log.warn("listener failed on contact expiry for {}", contact.uid, e);
                    }
                }
            }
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
