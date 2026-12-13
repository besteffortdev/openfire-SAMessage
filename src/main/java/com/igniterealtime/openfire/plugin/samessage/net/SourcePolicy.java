package com.igniterealtime.openfire.plugin.samessage.net;

import java.net.InetAddress;

/**
 * What the bridge does with CoT from a sender: bridge it, ignore it, or treat the sender as a TAK
 * Server relaying its users, whose beacons only name operators. A TAK Server entry wins over an
 * ignored one, so an address listed in both still names its operators.
 */
public record SourcePolicy(SourceFilter takServers, SourceFilter ignored) {

    public static final SourcePolicy NONE = new SourcePolicy(SourceFilter.NONE, SourceFilter.NONE);

    public enum Verdict {
        /** An ordinary mesh sender: contacts, chat and receipts are bridged. */
        BRIDGE,
        /** Dropped entirely. */
        IGNORE,
        /** Not bridged; its beacons are read only to learn the operators it relays. */
        TAK_SERVER
    }

    public SourcePolicy {
        takServers = takServers == null ? SourceFilter.NONE : takServers;
        ignored = ignored == null ? SourceFilter.NONE : ignored;
    }

    public Verdict verdict(InetAddress source) {
        if (takServers.matches(source)) return Verdict.TAK_SERVER;
        if (ignored.matches(source)) return Verdict.IGNORE;
        return Verdict.BRIDGE;
    }

    /** Whether nothing from this sender is bridged, for either reason. */
    public boolean excludes(InetAddress source) {
        return verdict(source) != Verdict.BRIDGE;
    }
}
