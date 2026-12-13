package com.igniterealtime.openfire.plugin.samessage.mesh;

import com.igniterealtime.openfire.plugin.samessage.LogSafe;

/**
 * An operator the bridge has heard and keeps in contact lists after their beacon goes stale, so
 * messages to them can wait for their return. Remembered until the retention period runs out or an
 * admin forgets them; {@link KnownContacts} owns every instance.
 */
public final class KnownContact {

    /** Stable contact UID, the key; the same as the live {@link MeshContact}'s. */
    public final String uid;

    /** When the bridge first heard this operator. Epoch millis. */
    public final long firstSeen;

    private volatile String callsign;
    private volatile String team;
    private volatile String role;
    private volatile long lastSeen;

    /** The last-seen time last written to the store; a write is skipped while the two are close. */
    volatile long storedLastSeen;

    /** Whether a field other than last-seen changed since the last write. */
    volatile boolean dirty;

    public KnownContact(String uid, String callsign, String team, String role, long firstSeen, long lastSeen) {
        this.uid = uid;
        this.callsign = callsign;
        this.team = team;
        this.role = role;
        this.firstSeen = firstSeen;
        this.lastSeen = lastSeen;
    }

    public String callsign() {
        return callsign;
    }

    public String team() {
        return team;
    }

    public String role() {
        return role;
    }

    /** When this operator was last heard. Epoch millis. */
    public long lastSeen() {
        return lastSeen;
    }

    /** The callsign, or the UID before one is known: the same rule as {@link MeshContact#displayName()}. */
    public String displayName() {
        return callsign == null || callsign.isBlank() ? uid : callsign;
    }

    /**
     * Copies what a live beacon says.
     *
     * @return the previous display name if this changed it, otherwise null
     */
    String update(MeshContact live) {
        String before = displayName();
        if (!same(callsign, live.callsign) || !same(team, live.team) || !same(role, live.role)) {
            callsign = live.callsign;
            team = live.team;
            role = live.role;
            dirty = true;
        }
        seen(live.lastSeen);
        return before.equals(displayName()) ? null : before;
    }

    /** Moves last-seen forward; it never goes back, whatever order beacons are processed in. */
    void seen(long when) {
        if (when > lastSeen) lastSeen = when;
    }

    private static boolean same(String a, String b) {
        return a == null ? b == null : a.equals(b);
    }

    /** A log-safe rendering: the callsign and UID arrived in an unauthenticated datagram. */
    @Override
    public String toString() {
        return "KnownContact[" + LogSafe.text(displayName()) + " (" + LogSafe.text(uid) + ")]";
    }
}
