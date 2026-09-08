package com.igniterealtime.openfire.plugin.samessage.mesh;

import com.igniterealtime.openfire.plugin.samessage.LogSafe;

/**
 * One ATAK operator the bridge has heard from on the mesh, assembled from their situational
 * awareness beacons.
 *
 * <p>Contacts exist so that XMPP users can see who is actually reachable on the radio side, and so
 * that team-scoped chat can be addressed to real UIDs. They are discovered passively — nothing is
 * transmitted to build this list.</p>
 */
public class MeshContact {

    /** Stable contact UID, e.g. {@code ANDROID-352…} or a WinTAK machine SID. */
    public final String uid;

    /** Display name, from {@code <contact callsign>}. Falls back to the UID if never seen. */
    public volatile String callsign;

    /** Team colour from {@code <__group name>}, e.g. "Cyan". Null until an SA event carries one. */
    public volatile String team;

    /** Role within the team from {@code <__group role>}, e.g. "Team Member". */
    public volatile String role;

    /** When the most recent event from this contact arrived. Epoch millis. */
    public volatile long lastSeen;

    /**
     * When this contact should be considered gone: the CoT {@code stale} of its last beacon plus
     * the configured grace period. Held explicitly rather than recomputed because ATAK clients
     * choose their own beacon interval, so a fixed timeout would evict slow beaconers.
     */
    public volatile long expiresAt;

    public volatile double lat;
    public volatile double lon;

    public MeshContact(String uid) {
        this.uid = uid;
        this.callsign = uid;
    }

    public String displayName() {
        return callsign == null || callsign.isBlank() ? uid : callsign;
    }

    public boolean isExpired(long now) {
        return now > expiresAt;
    }

    /**
     * A diagnostic rendering, and the only thing about this class that is ever written to a log.
     *
     * <p>Every field it names — callsign, UID, team — arrived in an unauthenticated datagram, so
     * the rendering is passed through {@link LogSafe} rather than the caller being trusted to
     * remember (CERT IDS03-J). Doing it here rather than at each {@code Log.debug} site is what
     * makes it hold for the next call site as well as the current ones. {@link #displayName()}
     * stays deliberately raw: it feeds JID and nickname construction, which has its own, stricter
     * sanitising, and a value silently altered here would not match the address built there.</p>
     */
    @Override
    public String toString() {
        return "MeshContact[" + LogSafe.text(displayName()) + " (" + LogSafe.text(uid) + ")"
            + (team == null ? "" : ", team " + LogSafe.text(team)) + "]";
    }
}
