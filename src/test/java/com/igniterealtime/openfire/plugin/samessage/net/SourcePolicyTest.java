package com.igniterealtime.openfire.plugin.samessage.net;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.UnknownHostException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Which senders are bridged, ignored, or read as TAK Servers. */
class SourcePolicyTest {

    private static InetAddress ip(String literal) throws UnknownHostException {
        return InetAddress.getByName(literal);
    }

    @Test
    @DisplayName("a TAK Server is not bridged, but is told apart from an ignored sender")
    void verdicts() throws Exception {
        SourcePolicy policy = new SourcePolicy(SourceFilter.parse("192.0.2.12"), SourceFilter.parse("198.51.100.0/24"));

        assertEquals(SourcePolicy.Verdict.TAK_SERVER, policy.verdict(ip("192.0.2.12")));
        assertEquals(SourcePolicy.Verdict.IGNORE, policy.verdict(ip("198.51.100.40")));
        assertEquals(SourcePolicy.Verdict.BRIDGE, policy.verdict(ip("192.0.2.13")));

        assertTrue(policy.excludes(ip("192.0.2.12")), "its users must not become mesh contacts");
        assertTrue(policy.excludes(ip("198.51.100.40")));
        assertFalse(policy.excludes(ip("192.0.2.13")));
    }

    @Test
    @DisplayName("an address in both lists counts as a TAK Server, so moving it is not required")
    void takServerWins() throws Exception {
        SourcePolicy policy = new SourcePolicy(SourceFilter.parse("192.0.2.12"), SourceFilter.parse("192.0.2.12"));
        assertEquals(SourcePolicy.Verdict.TAK_SERVER, policy.verdict(ip("192.0.2.12")));
    }

    @Test
    @DisplayName("with nothing listed, everyone is bridged")
    void none() throws Exception {
        assertEquals(SourcePolicy.Verdict.BRIDGE, SourcePolicy.NONE.verdict(ip("192.0.2.12")));
        assertEquals(SourcePolicy.Verdict.BRIDGE, new SourcePolicy(null, null).verdict(ip("192.0.2.12")));
        assertEquals(SourcePolicy.Verdict.BRIDGE, SourcePolicy.NONE.verdict(null));
    }
}
