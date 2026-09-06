package com.igniterealtime.openfire.plugin.samessage.cot;

/**
 * A peer's declaration of which TAK protocol versions it can decode.
 *
 * <p>On a mesh there is no server to negotiate with, so every device broadcasts one of these at
 * least once a minute and each listener keeps a table of what its neighbours understand. A sender
 * then transmits at the highest version <em>every</em> known contact supports, falling back to
 * version 0 (plain XML) when there is no overlap — which is how a fleet with one old client
 * degrades gracefully instead of splitting in two.</p>
 *
 * <p>Proto3 cannot distinguish "absent" from "zero", and the TAK spec resolves that ambiguity
 * explicitly: a zero in either version field means version 1, not version 0. {@link #minVersion()}
 * and {@link #maxVersion()} apply that rule; read them rather than the raw fields.</p>
 */
public class TakControl {

    /** Raw wire value; 0 means "unset", which the spec defines as version 1. */
    public int minProtoVersion;
    /** Raw wire value; 0 means "unset", which the spec defines as version 1. */
    public int maxProtoVersion;

    /**
     * UID of the announcing contact. May be empty when this TakControl is paired with a CotEvent
     * in the same TakMessage, in which case the event's own uid identifies the sender.
     */
    public String contactUid;

    public TakControl() {
    }

    public TakControl(int min, int max, String contactUid) {
        this.minProtoVersion = min;
        this.maxProtoVersion = max;
        this.contactUid = contactUid;
    }

    public int minVersion() {
        return minProtoVersion == 0 ? 1 : minProtoVersion;
    }

    public int maxVersion() {
        return maxProtoVersion == 0 ? 1 : maxProtoVersion;
    }

    /** True if this peer can decode {@code version}. */
    public boolean supports(int version) {
        return version >= minVersion() && version <= maxVersion();
    }

    @Override
    public String toString() {
        return "TakControl[" + minVersion() + ".." + maxVersion() + ", uid=" + contactUid + "]";
    }
}
