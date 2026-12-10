package com.igniterealtime.openfire.plugin.samessage.net;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Sender addresses whose CoT is ignored, such as a TAK Server relaying its own users onto the mesh.
 * Entries are IPv4 or IPv6 literals, optionally with a {@code /prefix} for a whole subnet; host names
 * are refused, so matching never waits on DNS.
 */
public final class SourceFilter {

    /** Matches nothing. */
    public static final SourceFilter NONE = new SourceFilter(List.of(), List.of());

    private static final Pattern SEPARATORS = Pattern.compile("[,;\\s]+");
    private static final Pattern IPV4 = Pattern.compile("\\d{1,3}(\\.\\d{1,3}){3}");
    private static final Pattern IPV6 = Pattern.compile("[0-9A-Fa-f:.]*:[0-9A-Fa-f:.]*");

    private final List<Rule> rules;
    private final List<String> rejected;

    private SourceFilter(List<Rule> rules, List<String> rejected) {
        this.rules = rules;
        this.rejected = rejected;
    }

    /**
     * Parses a list separated by commas, semicolons or white space. An entry that is not an address
     * or subnet is skipped and reported by {@link #rejected()}, so one typo does not drop the rest.
     */
    public static SourceFilter parse(String spec) {
        if (spec == null || spec.isBlank()) return NONE;
        List<Rule> rules = new ArrayList<>();
        List<String> rejected = new ArrayList<>();
        for (String entry : SEPARATORS.split(spec.trim())) {
            if (entry.isEmpty()) continue;
            Rule rule = Rule.parse(entry);
            if (rule == null) {
                rejected.add(entry);
            } else {
                rules.add(rule);
            }
        }
        return new SourceFilter(List.copyOf(rules), Collections.unmodifiableList(rejected));
    }

    /** Whether CoT from this sender is to be ignored. */
    public boolean matches(InetAddress source) {
        if (source == null || rules.isEmpty()) return false;
        byte[] address = source.getAddress();
        for (Rule rule : rules) {
            if (rule.matches(address)) return true;
        }
        return false;
    }

    public boolean isEmpty() {
        return rules.isEmpty();
    }

    /** The accepted entries in canonical form, e.g. {@code 203.0.113.5} or {@code 198.51.100.0/24}. */
    public List<String> entries() {
        List<String> entries = new ArrayList<>(rules.size());
        for (Rule rule : rules) entries.add(rule.toString());
        return entries;
    }

    /** The entries that were not an address or subnet, as written. */
    public List<String> rejected() {
        return rejected;
    }

    /** One address, or a subnet when the prefix is shorter than the address. */
    private record Rule(byte[] network, int prefix, String text) {

        static Rule parse(String entry) {
            int slash = entry.indexOf('/');
            String host = slash < 0 ? entry : entry.substring(0, slash);
            byte[] address = literal(host);
            if (address == null) return null;

            int bits = address.length * 8;
            int prefix = bits;
            if (slash >= 0) {
                try {
                    prefix = Integer.parseInt(entry.substring(slash + 1));
                } catch (NumberFormatException e) {
                    return null;
                }
                if (prefix < 0 || prefix > bits) return null;
            }
            byte[] network = mask(address, prefix);
            String text = addressText(network) + (prefix == bits ? "" : "/" + prefix);
            return new Rule(network, prefix, text);
        }

        boolean matches(byte[] address) {
            if (address.length != network.length) return false;   // IPv4 never matches an IPv6 rule
            int full = prefix / 8;
            for (int i = 0; i < full; i++) {
                if (address[i] != network[i]) return false;
            }
            int rest = prefix % 8;
            if (rest == 0) return true;
            int keep = 0xFF << (8 - rest);
            return (address[full] & keep) == (network[full] & keep);
        }

        @Override
        public String toString() {
            return text;
        }

        /** The address bytes of an IP literal, or null for anything else, host names included. */
        private static byte[] literal(String host) {
            boolean v4 = IPV4.matcher(host).matches();
            if (!v4 && !IPV6.matcher(host).matches()) return null;
            if (v4) {
                for (String octet : host.split("\\.")) {
                    if (Integer.parseInt(octet) > 255) return null;
                }
            }
            try {
                // Only literals reach here, which InetAddress parses without a lookup.
                return InetAddress.getByName(host).getAddress();
            } catch (UnknownHostException e) {
                return null;
            }
        }

        private static byte[] mask(byte[] address, int prefix) {
            byte[] network = address.clone();
            for (int i = 0; i < network.length; i++) {
                int bitsHere = Math.max(0, Math.min(8, prefix - i * 8));
                network[i] &= (byte) (bitsHere == 0 ? 0 : 0xFF << (8 - bitsHere));
            }
            return network;
        }

        private static String addressText(byte[] address) {
            try {
                return InetAddress.getByAddress(address).getHostAddress();
            } catch (UnknownHostException e) {
                throw new IllegalStateException("a 4- or 16-byte address is always valid", e);
            }
        }
    }
}
