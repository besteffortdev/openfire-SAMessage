package com.igniterealtime.openfire.plugin.samessage.mesh;

import com.igniterealtime.openfire.plugin.samessage.LogSafe;

import java.net.InetAddress;

/**
 * One ATAK operator heard on the mesh, assembled from their situational-awareness beacons. A live
 * holder: the registry updates its fields in place as new beacons arrive.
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

    /** When this contact is considered gone: its last beacon's stale interval plus the grace period. */
    public volatile long expiresAt;

    /** The host the last beacon came from; null for a contact heard only through chat. */
    public volatile InetAddress source;

    public volatile double lat;
    public volatile double lon;

    public MeshContact(String uid) {
        this.uid = uid;
        this.callsign = uid;
    }

    /** The callsign, or the UID before one is known. Raw: addresses are built from it. */
    public String displayName() {
        return callsign == null || callsign.isBlank() ? uid : callsign;
    }

    public boolean isExpired(long now) {
        return now > expiresAt;
    }

    /** A log-safe rendering: every field in it arrived in an unauthenticated datagram. */
    @Override
    public String toString() {
        return "MeshContact[" + LogSafe.text(displayName()) + " (" + LogSafe.text(uid) + ")"
            + (team == null ? "" : ", team " + LogSafe.text(team)) + "]";
    }
}
