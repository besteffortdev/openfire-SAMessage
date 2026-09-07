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
 * The identity a mesh operator occupies rooms under: {@code <callsign>@mesh.example.org/<uid hash>}.
 *
 * <p>Only the pure parts are exercised here — everything else in {@link MucInjector} and
 * {@link MeshComponent} needs a running {@code XMPPServer}. These functions are worth testing on
 * their own anyway, because they fail in ways that are invisible until they matter: a callsign that
 * will not make a JID throws on the multicast receive thread, two operators sharing an address are
 * merged by MUC into one occupant with one message history, and a resource that moved with the
 * callsign would strand the old occupant in the room on every rename.</p>
 */
class MeshOccupantIdentityTest {

    /** Enough of a domain to build a JID against; nothing here depends on its value. */
    private static final String DOMAIN = "mesh.example.org";

    /** The WinTAK client on the test bench, and a second one that shares its callsign. */
    private static final String WINTAK_UID = "S-1-5-21-3930077077-2944213393-2779434791-500";
    private static final String OTHER_UID = "ANDROID-352214081234567";

    private static JID jid(String uid, String callsign) {
        return new JID(MeshComponent.nodeFor(uid, callsign), DOMAIN, MeshComponent.resourceFor(uid));
    }

    @Nested
    @DisplayName("the callsign is the address")
    class Callsigns {

        @Test
        @DisplayName("an operator is addressed by callsign, not by CoT UID")
        void callsignBecomesTheNode() {
            // The whole point: a roster showing blazer@mesh.example.org means something, where
            // s-1-5-21-3930077077-... means nothing to anyone reading it.
            assertEquals("blazer", MeshComponent.nodeFor(WINTAK_UID, "BLAZER"));
        }

        @Test
        @DisplayName("a callsign with spaces and punctuation still makes a JID")
        void callsignIsSanitised() {
            String callsign = "Alpha 1 (Recon)";

            // The negative half: unsanitised, this is an exception thrown on the receive thread.
            assertThrows(IllegalArgumentException.class, () -> new JID(callsign, DOMAIN, "x"),
                "the raw callsign was accepted as a JID node, so sanitising it proves nothing");

            String node = MeshComponent.nodeFor(WINTAK_UID, callsign);
            assertEquals("alpha-1--recon", node);
            assertEquals(node, new JID(node, DOMAIN, "x").getNode());
        }

        @Test
        @DisplayName("a contact heard from before it names itself falls back to its UID")
        void missingCallsignFallsBackToUid() {
            // A beacon can arrive with no <contact callsign>. An unreadable address beats no
            // occupant at all, so the contact still appears — under its UID until it names itself.
            String expected = MeshComponent.nodeForUid(WINTAK_UID);
            assertEquals(expected, MeshComponent.nodeFor(WINTAK_UID, null));
            assertEquals(expected, MeshComponent.nodeFor(WINTAK_UID, "   "));
            assertEquals(expected, MeshComponent.nodeFor(WINTAK_UID, "!!!"));
        }
    }

    @Nested
    @DisplayName("identity survives what the callsign does")
    class Stability {

        @Test
        @DisplayName("two operators sharing a callsign are still two occupants")
        void sameCallsignDifferentContacts() {
            // Two clients both configured BLAZER is an ordinary situation. Sharing a full JID would
            // read to MUC as one user on two clients: one occupant, one shared message history.
            JID first = jid(WINTAK_UID, "BLAZER");
            JID second = jid(OTHER_UID, "BLAZER");

            assertEquals(first.getNode(), second.getNode(), "the readable half should still match");
            assertNotEquals(first, second, "but the addresses must not be the same");
            assertNotEquals(first.getResource(), second.getResource());
        }

        @Test
        @DisplayName("a rename changes the address but not the contact")
        void renameMovesTheNodeOnly() {
            // The resource is what makes a rename recoverable: it identifies the same contact
            // before and after, which is how the old occupant is found and withdrawn.
            JID before = jid(WINTAK_UID, "BLAZER");
            JID after = jid(WINTAK_UID, "VIPER");

            assertNotEquals(before, after);
            assertEquals(before.getResource(), after.getResource());
        }

        @Test
        @DisplayName("the same contact and callsign always give the same address")
        void addressIsStable() {
            // Room occupancy is looked up by full JID on every operation. An address that differed
            // between calls would make a contact impossible to find and history impossible to
            // attribute.
            assertEquals(jid(WINTAK_UID, "BLAZER"), jid(WINTAK_UID, "BLAZER"));
        }

        @Test
        @DisplayName("a contact with no UID still makes a JID")
        void missingUidStillWorks() {
            assertEquals("mesh", MeshComponent.resourceFor(null));
            assertEquals("mesh", MeshComponent.resourceFor(""));
            new JID(MeshComponent.nodeFor(null, "BLAZER"), DOMAIN, MeshComponent.resourceFor(null));
        }
    }

    @Nested
    @DisplayName("UID fallback node")
    class UidNodes {

        /** UIDs taken from real clients: an Android install, a WinTAK machine SID, a UUID. */
        private static final List<String> REAL_WORLD_UIDS = List.of(
            OTHER_UID, WINTAK_UID, "d7f3a1c2-4b5e-4f60-9a8b-0c1d2e3f4a5b", "OPENFIRE.a1b2c3d4e5f6");

        @Test
        @DisplayName("every real-world UID makes a usable node")
        void realWorldUidsSurvive() {
            Set<String> nodes = new HashSet<>();
            for (String uid : REAL_WORLD_UIDS) {
                String node = MeshComponent.nodeForUid(uid);
                assertFalse(node.isBlank(), uid + " produced a blank node");
                assertEquals(node, new JID(node, DOMAIN, "x").getNode());
                assertTrue(nodes.add(node), uid + " collided with another UID");
            }
        }

        @Test
        @DisplayName("a missing UID falls back rather than throwing")
        void emptyUidFallsBack() {
            assertEquals("unknown", MeshComponent.nodeForUid(""));
            assertEquals("unknown", MeshComponent.nodeForUid(null));
            assertEquals("unknown", MeshComponent.nodeForUid("   "));
        }

        @Test
        @DisplayName("UIDs made only of illegal characters do not merge into one identity")
        void hostileUidsStayDistinct() {
            // Replacing illegal characters one for one flattens these onto the same run of dashes.
            assertNotEquals(MeshComponent.nodeForUid("@@@"), MeshComponent.nodeForUid("///"));
        }

        @Test
        @DisplayName("long UIDs sharing a prefix do not merge into one identity")
        void truncatedUidsStayDistinct() {
            // The other lossy repair: cutting to a fixed length collides for anything that agrees
            // up to the cut, which UIDs from one vendor's device family tend to do.
            String shared = "android-".repeat(9);
            assertNotEquals(MeshComponent.nodeForUid(shared + "aaa"),
                MeshComponent.nodeForUid(shared + "bbb"));
        }

        @Test
        @DisplayName("a usable UID is passed through untouched")
        void usableUidIsNotRewritten() {
            assertEquals("android-352214081234567", MeshComponent.nodeForUid(OTHER_UID));
        }
    }

    @Nested
    @DisplayName("nickname disambiguation")
    class Nicknames {

        @Test
        @DisplayName("a clashing callsign gains a suffix drawn from the address")
        void suffixComesFromTheNode() {
            String disambiguated = MucInjector.disambiguate("BLAZER", MeshComponent.resourceFor(WINTAK_UID));
            assertTrue(disambiguated.startsWith("BLAZER-"),
                "the callsign must stay recognisable: " + disambiguated);
            assertNotEquals("BLAZER", disambiguated);
        }

        @Test
        @DisplayName("two operators sharing a callsign get different nicknames")
        void twoHoldersDiffer() {
            // Without this, MUC refuses the second join with a conflict and that operator is
            // simply never seen.
            assertNotEquals(MucInjector.disambiguate("BLAZER", MeshComponent.resourceFor(WINTAK_UID)),
                MucInjector.disambiguate("BLAZER", MeshComponent.resourceFor(OTHER_UID)));
        }

        @Test
        @DisplayName("the same operator gets the same nickname every time")
        void suffixIsStable() {
            // Derived from the contact rather than a counter on purpose: a contact that came back
            // as BLAZER-2, then BLAZER-3, then BLAZER-2 across reloads would read as three people.
            String resource = MeshComponent.resourceFor(WINTAK_UID);
            assertEquals(MucInjector.disambiguate("BLAZER", resource),
                MucInjector.disambiguate("BLAZER", resource));
        }

        @Test
        @DisplayName("too short to draw a suffix from still yields a nickname")
        void shortAndEmptyNodes() {
            assertEquals("BLAZER-ab", MucInjector.disambiguate("BLAZER", "ab"));
            assertEquals("BLAZER-mesh", MucInjector.disambiguate("BLAZER", ""));
            assertEquals("BLAZER-mesh", MucInjector.disambiguate("BLAZER", null));
        }
    }
}
