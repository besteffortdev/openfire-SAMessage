package com.igniterealtime.openfire.plugin.samessage.bridge;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.xmpp.packet.JID;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The identity a mesh operator occupies rooms under.
 *
 * <p>Only the pure parts are exercised here — everything else in {@link MucInjector} and
 * {@link MeshComponent} needs a running {@code XMPPServer}. These two functions are worth testing
 * on their own anyway, because both fail in ways that are invisible until they matter: a UID that
 * will not make a JID throws on the multicast receive thread, and a nickname collision makes a
 * contact silently absent from a room.</p>
 */
class MeshOccupantIdentityTest {

    /** Enough of a domain to build a JID against; nothing here depends on its value. */
    private static final String DOMAIN = "mesh.example.org";

    @Nested
    @DisplayName("CoT UID → JID node")
    class Nodes {

        /** UIDs taken from real clients: an Android install, a WinTAK machine SID, a UUID. */
        private static final List<String> REAL_WORLD_UIDS = List.of(
            "ANDROID-352214081234567",
            "S-1-5-21-3930077077-2944213393-2748110550-1001",
            "d7f3a1c2-4b5e-4f60-9a8b-0c1d2e3f4a5b",
            "OPENFIRE.a1b2c3d4e5f6");

        @Test
        @DisplayName("every real-world UID makes a usable JID")
        void realWorldUidsSurvive() {
            for (String uid : REAL_WORLD_UIDS) {
                JID jid = new JID(MeshComponent.nodeFor(uid), DOMAIN, MeshComponent.RESOURCE);
                assertEquals(DOMAIN, jid.getDomain());
                assertFalse(jid.getNode().isBlank(), uid + " produced a blank node");
            }
        }

        @Test
        @DisplayName("a UID full of characters JIDs forbid still makes a JID")
        void hostileUidIsSanitised() {
            // Every one of these is illegal in a JID node. A client is free to put them in a CoT
            // UID: the two formats have nothing to do with each other.
            String hostile = "GeoChat.Bad User@host/res:\"<>'&";

            // The negative half — without sanitising, this is an exception on the receive thread,
            // which is exactly the failure the sanitiser exists to prevent. If Tinder ever stops
            // rejecting these, this assertion fails and the sanitiser can be revisited.
            assertThrows(IllegalArgumentException.class,
                () -> new JID(hostile, DOMAIN, MeshComponent.RESOURCE),
                "the raw UID was accepted as a JID node, so sanitising it proves nothing");

            String node = MeshComponent.nodeFor(hostile);
            JID jid = new JID(node, DOMAIN, MeshComponent.RESOURCE);
            assertEquals(node, jid.getNode());
        }

        @Test
        @DisplayName("a missing UID still makes a JID")
        void emptyUidFallsBack() {
            // A node cannot be empty, so nothing to work from needs a fallback, not an exception.
            assertEquals("unknown", MeshComponent.nodeFor(""));
            assertEquals("unknown", MeshComponent.nodeFor(null));
            assertEquals("unknown", MeshComponent.nodeFor("   "));
        }

        @Test
        @DisplayName("UIDs made only of illegal characters do not merge into one identity")
        void hostileUidsStayDistinct() {
            // Replacing illegal characters one for one flattens these onto the same run of dashes,
            // which would put two operators in a room as one occupant sharing one message history.
            String first = MeshComponent.nodeFor("@@@");
            String second = MeshComponent.nodeFor("///");
            assertNotEquals(first, second);
            new JID(first, DOMAIN, MeshComponent.RESOURCE);
            new JID(second, DOMAIN, MeshComponent.RESOURCE);
        }

        @Test
        @DisplayName("long UIDs sharing a prefix do not merge into one identity")
        void truncatedUidsStayDistinct() {
            // The other lossy repair: cutting to a fixed length collides for anything that agrees
            // up to the cut, which UIDs from one vendor's device family tend to do.
            String shared = "android-".repeat(9);
            assertNotEquals(MeshComponent.nodeFor(shared + "aaa"), MeshComponent.nodeFor(shared + "bbb"));
        }

        @Test
        @DisplayName("a usable UID is passed through untouched")
        void usableUidIsNotRewritten() {
            // Worth pinning: the readable address is what makes a mesh contact recognisable in an
            // archive, and it must not start carrying a hash just because the rules changed.
            assertEquals("android-352214081234567", MeshComponent.nodeFor("ANDROID-352214081234567"));
        }

        @Test
        @DisplayName("the mapping is stable across calls")
        void mappingIsStable() {
            // Room occupancy is looked up by full JID on every operation, and archived messages
            // attribute to this address. A UID that mapped differently from one call to the next
            // would make a contact impossible to find and its history impossible to attribute.
            String uid = REAL_WORLD_UIDS.get(1);
            assertEquals(MeshComponent.nodeFor(uid), MeshComponent.nodeFor(uid));
        }

        @Test
        @DisplayName("distinct UIDs stay distinct after sanitising")
        void noCollisions() {
            Set<String> nodes = new HashSet<>();
            for (String uid : REAL_WORLD_UIDS) {
                assertTrue(nodes.add(MeshComponent.nodeFor(uid)), uid + " collided with another UID");
            }
        }

        @Test
        @DisplayName("an over-long UID is truncated to something a JID accepts")
        void longUidIsTruncated() {
            String node = MeshComponent.nodeFor("ANDROID-".repeat(50));
            assertTrue(node.length() <= 60, "node was " + node.length() + " characters");
            new JID(node, DOMAIN, MeshComponent.RESOURCE);
        }
    }

    @Nested
    @DisplayName("nickname disambiguation")
    class Nicknames {

        @Test
        @DisplayName("a clashing callsign gains a suffix drawn from the UID")
        void suffixComesFromTheUid() {
            String node = MeshComponent.nodeFor("ANDROID-352214081234567");
            String disambiguated = MucInjector.disambiguate("BLAZER", node);

            assertTrue(disambiguated.startsWith("BLAZER-"),
                "the callsign must stay recognisable: " + disambiguated);
            assertNotEquals("BLAZER", disambiguated);
        }

        @Test
        @DisplayName("two operators sharing a callsign get different names")
        void twoHoldersDiffer() {
            // The situation this exists for: two clients on the same net both configured "BLAZER".
            // Without this, MUC refuses the second join with a conflict and that operator is simply
            // never seen.
            String first = MucInjector.disambiguate("BLAZER", MeshComponent.nodeFor("ANDROID-111"));
            String second = MucInjector.disambiguate("BLAZER", MeshComponent.nodeFor("ANDROID-222"));
            assertNotEquals(first, second);
        }

        @Test
        @DisplayName("the same operator gets the same name every time")
        void suffixIsStable() {
            // Derived from the UID rather than a counter on purpose: a contact that came back as
            // BLAZER-2, then BLAZER-3, then BLAZER-2 across reloads would read as three people.
            String node = MeshComponent.nodeFor("ANDROID-352214081234567");
            assertEquals(MucInjector.disambiguate("BLAZER", node),
                MucInjector.disambiguate("BLAZER", node));
        }

        @Test
        @DisplayName("a UID too short to draw a suffix from still yields a name")
        void shortAndEmptyNodes() {
            assertEquals("BLAZER-ab", MucInjector.disambiguate("BLAZER", "ab"));
            assertEquals("BLAZER-mesh", MucInjector.disambiguate("BLAZER", ""));
            assertEquals("BLAZER-mesh", MucInjector.disambiguate("BLAZER", null));
        }
    }
}
