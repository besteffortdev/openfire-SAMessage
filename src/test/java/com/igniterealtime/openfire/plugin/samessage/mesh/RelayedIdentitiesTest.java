package com.igniterealtime.openfire.plugin.samessage.mesh;

import com.igniterealtime.openfire.plugin.samessage.cot.CotEvent;
import org.dom4j.DocumentHelper;
import org.dom4j.Element;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The operator identities learned from a TAK Server's relayed beacons. */
class RelayedIdentitiesTest {

    private static final InetAddress TAK_SERVER = address("192.0.2.12");
    private static final InetAddress OTHER_SERVER = address("198.51.100.7");

    private final AtomicLong now = new AtomicLong(1_000_000L);
    private final RelayedIdentities identities = new RelayedIdentities(now::get);

    static CotEvent beacon(String uid, String callsign) {
        CotEvent event = new CotEvent();
        event.type = "a-f-G-U-C";
        event.uid = uid;
        Element detail = DocumentHelper.createElement("detail");
        if (callsign != null) detail.addElement("contact").addAttribute("callsign", callsign)
            .addAttribute("endpoint", "*:-1:stcp");
        event.detail = detail;
        return event;
    }

    private static InetAddress address(String literal) {
        try {
            return InetAddress.getByName(literal);
        } catch (java.net.UnknownHostException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    @DisplayName("a relayed beacon is found by its callsign, whatever the case of the nickname")
    void findsByCallsign() {
        assertTrue(identities.observe(beacon("ANDROID-cdf9322b8f3a9c31", "HUGO"), TAK_SERVER));

        RelayedIdentities.Identity found = identities.find("hugo");
        assertEquals("ANDROID-cdf9322b8f3a9c31", found.uid());
        assertEquals("HUGO", found.callsign(), "the operator's own spelling is what the mesh shows");
        assertNull(identities.find("BLAZER"));
        assertNull(identities.find(null));
    }

    @Test
    @DisplayName("a beacon without a callsign, or not a beacon at all, is not learned")
    void needsACallsign() {
        assertFalse(identities.observe(beacon("ANDROID-1", null), TAK_SERVER));
        CotEvent chat = beacon("GeoChat.ANDROID-1.All Chat Rooms.x", "HUGO");
        chat.type = "b-t-f";
        assertFalse(identities.observe(chat, TAK_SERVER));
        assertTrue(identities.all().isEmpty());
    }

    @Test
    @DisplayName("of two devices with one callsign, the one heard last is used")
    void latestWins() {
        identities.observe(beacon("ANDROID-old", "HUGO"), TAK_SERVER);
        now.addAndGet(1000);
        identities.observe(beacon("ANDROID-new", "HUGO"), TAK_SERVER);
        assertEquals("ANDROID-new", identities.find("HUGO").uid());
    }

    @Test
    @DisplayName("a renamed operator is found under the new callsign only")
    void followsRenames() {
        identities.observe(beacon("ANDROID-1", "HUGO"), TAK_SERVER);
        identities.observe(beacon("ANDROID-1", "VICTOR"), TAK_SERVER);
        assertNull(identities.find("HUGO"));
        assertEquals("ANDROID-1", identities.find("VICTOR").uid());
    }

    @Test
    @DisplayName("an identity unheard for a day is no longer used")
    void expires() {
        identities.observe(beacon("ANDROID-1", "HUGO"), TAK_SERVER);
        now.addAndGet(RelayedIdentities.RETAIN_MILLIS - 1);
        assertEquals("ANDROID-1", identities.find("HUGO").uid(), "an operator off the air for hours is still the same operator");
        now.addAndGet(2);
        assertNull(identities.find("HUGO"));
        assertTrue(identities.all().isEmpty());
    }

    @Test
    @DisplayName("identities from a server no longer ignored are forgotten")
    void retainsOnlyStillRelayed() {
        identities.observe(beacon("ANDROID-1", "HUGO"), TAK_SERVER);
        identities.observe(beacon("ANDROID-2", "KILO"), OTHER_SERVER);

        assertEquals(1, identities.retainFrom(TAK_SERVER::equals));
        assertEquals("ANDROID-1", identities.find("HUGO").uid());
        assertNull(identities.find("KILO"));
    }

    @Test
    @DisplayName("an identity deleted by hand is forgotten until its next relayed beacon")
    void forgetsByHand() {
        identities.observe(beacon("ANDROID-1", "HUGO"), TAK_SERVER);
        identities.observe(beacon("ANDROID-2", "KILO"), TAK_SERVER);

        assertEquals("HUGO", identities.forget("ANDROID-1").callsign());
        assertNull(identities.find("HUGO"));
        assertNull(identities.byUid("ANDROID-1"));
        assertEquals(1, identities.all().size());
        assertNull(identities.forget("ANDROID-1"), "already gone");
        assertNull(identities.forget(null));

        identities.observe(beacon("ANDROID-1", "HUGO"), TAK_SERVER);
        assertEquals("ANDROID-1", identities.find("HUGO").uid());
    }

    @Test
    @DisplayName("the table is bounded; past the cap newcomers are not learned, known ones still are")
    void bounded() {
        for (int i = 0; i < RelayedIdentities.MAX_IDENTITIES; i++) {
            assertTrue(identities.observe(beacon("ANDROID-" + i, "OP" + i), TAK_SERVER));
        }
        assertFalse(identities.observe(beacon("ANDROID-new", "NEW"), TAK_SERVER));
        assertTrue(identities.observe(beacon("ANDROID-7", "OP7"), TAK_SERVER));
        assertEquals(RelayedIdentities.MAX_IDENTITIES, identities.all().size());
    }
}
