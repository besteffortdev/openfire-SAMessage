package com.igniterealtime.openfire.plugin.samessage.net;

import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The ignored-sender list: what it accepts, what it refuses, and which addresses it matches. */
class SourceFilterTest {

    private static InetAddress ip(String literal) throws UnknownHostException {
        return InetAddress.getByName(literal);
    }

    @Test
    void emptyOrBlankMatchesNothing() throws Exception {
        assertTrue(SourceFilter.parse(null).isEmpty());
        assertTrue(SourceFilter.parse("  ").isEmpty());
        assertFalse(SourceFilter.parse("").matches(ip("203.0.113.5")));
    }

    @Test
    void singleAddressMatchesOnlyItself() throws Exception {
        SourceFilter filter = SourceFilter.parse("192.0.2.15");
        assertTrue(filter.matches(ip("192.0.2.15")));
        assertFalse(filter.matches(ip("192.0.2.16")));
        assertFalse(filter.matches(null));
    }

    @Test
    void subnetMatchesItsRangeOnly() throws Exception {
        SourceFilter filter = SourceFilter.parse("198.51.100.0/24");
        assertTrue(filter.matches(ip("198.51.100.1")));
        assertTrue(filter.matches(ip("198.51.100.254")));
        assertFalse(filter.matches(ip("198.51.101.1")));
    }

    @Test
    void prefixNotOnAByteBoundary() throws Exception {
        SourceFilter filter = SourceFilter.parse("203.0.113.64/27");      // .64 – .95
        assertTrue(filter.matches(ip("203.0.113.64")));
        assertTrue(filter.matches(ip("203.0.113.95")));
        assertFalse(filter.matches(ip("203.0.113.63")));
        assertFalse(filter.matches(ip("203.0.113.96")));
    }

    @Test
    void hostBitsInASubnetAreMaskedOff() {
        assertEquals(List.of("198.51.100.0/24"), SourceFilter.parse("198.51.100.99/24").entries());
    }

    @Test
    void ipv6AddressesAndSubnets() throws Exception {
        SourceFilter filter = SourceFilter.parse("fd00::/8, 2001:db8::1");
        assertTrue(filter.matches(ip("fd12:3456::1")));
        assertTrue(filter.matches(ip("2001:db8::1")));
        assertFalse(filter.matches(ip("2001:db8::2")));
        assertFalse(filter.matches(ip("203.0.113.1")), "an IPv4 sender never matches an IPv6 rule");
    }

    @Test
    void zeroPrefixMatchesEveryAddressOfThatFamily() throws Exception {
        SourceFilter filter = SourceFilter.parse("0.0.0.0/0");
        assertTrue(filter.matches(ip("203.0.113.9")));
        assertFalse(filter.matches(ip("::1")));
    }

    @Test
    void separatorsCanBeCommasSemicolonsOrWhiteSpace() throws Exception {
        SourceFilter filter = SourceFilter.parse("203.0.113.1,203.0.113.2; 203.0.113.3\n10.0.0.4");
        assertEquals(4, filter.entries().size());
        assertTrue(filter.matches(ip("10.0.0.4")));
    }

    @Test
    void badEntriesAreReportedAndTheRestStillApply() throws Exception {
        SourceFilter filter = SourceFilter.parse(
            "takserver.example, 203.0.113.300, 203.0.113.0/33, 203.0.113.0/x, 203.0.113.5");
        assertEquals(List.of("takserver.example", "203.0.113.300", "203.0.113.0/33", "203.0.113.0/x"),
            filter.rejected());
        assertEquals(List.of("203.0.113.5"), filter.entries());
        assertTrue(filter.matches(ip("203.0.113.5")));
    }
}
