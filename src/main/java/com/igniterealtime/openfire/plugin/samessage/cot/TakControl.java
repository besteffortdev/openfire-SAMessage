package com.igniterealtime.openfire.plugin.samessage.cot;

import com.igniterealtime.openfire.plugin.samessage.LogSafe;

/**
 * A peer's declaration of which TAK protocol versions it can decode, broadcast at least once a
 * minute. Proto3 cannot tell "absent" from zero, so the spec reads a zero version as 1: use
 * {@link #minVersion()} and {@link #maxVersion()}, not the raw fields.
 */
public class TakControl {

    /** Raw wire value; 0 means "unset", which the spec defines as version 1. */
    public int minProtoVersion;
    /** Raw wire value; 0 means "unset", which the spec defines as version 1. */
    public int maxProtoVersion;

    /** UID of the announcing contact; may be empty when the same message carries an event that names it. */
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

    /** A log-safe rendering. */
    @Override
    public String toString() {
        return "TakControl[" + minVersion() + ".." + maxVersion() + ", uid=" + LogSafe.text(contactUid) + "]";
    }
}
