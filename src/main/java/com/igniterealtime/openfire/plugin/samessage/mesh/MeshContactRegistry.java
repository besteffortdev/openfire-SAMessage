package com.igniterealtime.openfire.plugin.samessage.mesh;

import com.igniterealtime.openfire.plugin.samessage.LogSafe;
import com.igniterealtime.openfire.plugin.samessage.cot.CotEvent;
import org.dom4j.Element;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Tracks who is on the mesh, built passively from situational-awareness beacons and chat. A contact
 * expires after its beacon's own stale interval plus a grace period, measured on our clock. The
 * number of contacts and the interval one beacon can claim are both capped.
 */
public class MeshContactRegistry {

    private static final Logger Log = LoggerFactory.getLogger(MeshContactRegistry.class);

    /** Most contacts tracked at once; when full, newcomers are refused rather than operators evicted. */
    static final int MAX_CONTACTS = 500;

    /** Longest stale interval honoured from one beacon, well beyond any rate ATAK offers. */
    static final long MAX_STALE_INTERVAL_MILLIS = 60 * 60 * 1000L;

    /** Notified as contacts appear and disappear, so rooms can add and remove virtual occupants. */
    public interface Listener {
        void onContactAppeared(MeshContact contact);

        /** The callsign, team or role changed, or a team or role became known; the previous team may be null. */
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
     * Folds a situational-awareness event into the roster.
     *
     * @return the contact, or null if the event was not usable or the registry is full
     */
    public MeshContact observe(CotEvent event) {
        return observe(event, null);
    }

    /**
     * Folds a situational-awareness event into the roster, remembering which host sent it.
     *
     * @param source the sending host, or null if unknown
     * @return the contact, or null if the event was not usable or the registry is full
     */
    public MeshContact observe(CotEvent event, InetAddress source) {
        if (event == null || !event.isSituationalAwareness()) return null;
        if (event.uid == null || event.uid.isBlank()) return null;

        String callsign = attr(event, "contact", "callsign");
        String team = attr(event, "__group", "name");
        String role = attr(event, "__group", "role");

        long now = System.currentTimeMillis();
        long expiresAt = now + staleIntervalOf(event) + graceMillis;

        return upsert(event.uid, "a beacon", contact -> {
            if (callsign != null && !callsign.isBlank()) contact.callsign = callsign;
            if (team != null && !team.isBlank()) contact.team = team;
            if (role != null && !role.isBlank()) contact.role = role;
            contact.lastSeen = now;
            contact.expiresAt = expiresAt;
            contact.lat = event.lat;
            contact.lon = event.lon;
            if (source != null) contact.source = source;
        });
    }

    /**
     * How long the sender considers its report valid, as a duration measured from receipt: mesh
     * devices' clocks are often far off, so their absolute stale time cannot be trusted. Zero when
     * the event carries no usable interval, and capped at {@link #MAX_STALE_INTERVAL_MILLIS}.
     */
    private static long staleIntervalOf(CotEvent event) {
        if (event.startTime <= 0 || event.staleTime <= event.startTime) return 0L;
        return Math.min(event.staleTime - event.startTime, MAX_STALE_INTERVAL_MILLIS);
    }

    /**
     * Records that a contact is alive because they said something; chat may be the only evidence on
     * a lossy link.
     *
     * @return the contact, created if this is the first thing heard from them; null for a blank
     *         UID, or when the registry is full and this would be a new contact
     */
    public MeshContact touch(String uid, String callsign) {
        if (uid == null || uid.isBlank()) return null;

        long now = System.currentTimeMillis();
        return upsert(uid, "chat", contact -> {
            if (callsign != null && !callsign.isBlank()) contact.callsign = callsign;
            contact.lastSeen = now;
            // No stale time here, so only the grace period; the next beacon brings the client's own figure.
            contact.expiresAt = Math.max(contact.expiresAt, now + graceMillis);
        });
    }

    /**
     * Creates or updates a contact atomically, then tells the listeners whether it appeared or was
     * renamed or re-tasked. A new contact is refused, and null returned, when the registry is full.
     */
    private MeshContact upsert(String uid, String heardVia, Consumer<MeshContact> update) {
        boolean[] created = {false};
        String[] previous = new String[3];

        MeshContact contact = contacts.compute(uid, (key, existing) -> {
            MeshContact target = existing;
            if (target == null) {
                if (contacts.size() >= MAX_CONTACTS) return null;
                created[0] = true;
                target = new MeshContact(key);
            } else {
                previous[0] = target.callsign;
                previous[1] = target.team;
                previous[2] = target.role;
            }
            update.accept(target);
            return target;
        });

        if (contact == null) {
            refused();
        } else if (created[0]) {
            Log.debug("mesh contact appeared via {}: {}", heardVia, contact);
            notifyListeners("appearance", contact, l -> l.onContactAppeared(contact));
        } else if (changed(previous[0], contact.callsign) || changed(previous[1], contact.team)
            || changed(previous[2], contact.role)) {
            // A rename or a re-tasking, which the room rosters have to follow. Also the first beacon of
            // someone heard only through chat, which brings the team and role.
            Log.debug("mesh contact updated: {} (was {}/{})", contact, LogSafe.text(previous[0]),
                LogSafe.text(previous[1]));
            notifyListeners("update", contact, l -> l.onContactUpdated(contact, previous[0], previous[1]));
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
                notifyListeners("expiry", contact, l -> l.onContactExpired(contact));
            }
        }
        if (contacts.size() < MAX_CONTACTS && atCapacity.compareAndSet(true, false)) {
            Log.info("mesh contacts are below the limit of {} again; new contacts are accepted", MAX_CONTACTS);
        }
    }

    /**
     * Removes at once every contact whose last beacon came from a host the test matches, as if each
     * had expired, so newly ignored senders leave the rosters without waiting out their stale time.
     *
     * @return how many contacts were removed
     */
    public int removeFrom(Predicate<InetAddress> sourceTest) {
        int removed = 0;
        for (MeshContact contact : new ArrayList<>(contacts.values())) {
            InetAddress source = contact.source;
            if (source == null || !sourceTest.test(source)) continue;
            if (contacts.remove(contact.uid, contact)) {
                removed++;
                Log.debug("mesh contact removed, its sender is now ignored: {}", contact);
                notifyListeners("expiry", contact, l -> l.onContactExpired(contact));
            }
        }
        return removed;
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

    /** Contacts on one ATAK team, matched case-insensitively as ATAK versions differ in capitalisation. */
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

    /** Calls every listener; one that fails is logged and does not stop the others. */
    private void notifyListeners(String change, MeshContact contact, Consumer<Listener> call) {
        for (Listener listener : listeners) {
            try {
                call.accept(listener);
            } catch (RuntimeException e) {
                Log.warn("a listener failed on the {} of {}", change, contact, e);
            }
        }
    }

    private static boolean changed(String before, String after) {
        return after != null && !after.equals(before);
    }

    private static String attr(CotEvent event, String element, String attribute) {
        Element el = event.detailChild(element);
        return el == null ? null : el.attributeValue(attribute);
    }
}
