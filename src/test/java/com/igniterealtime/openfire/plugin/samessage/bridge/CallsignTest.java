package com.igniterealtime.openfire.plugin.samessage.bridge;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.xmpp.packet.JID;

import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The name an XMPP user wears on the radio.
 *
 * <p>This is the one string an operator reads before deciding whether to answer, and it is built
 * from free text a user typed into a profile field. So the interesting cases here are not the happy
 * path but the ones where the profile is missing, blank, enormous, or contains things that have no
 * business in a CoT attribute — each of which must still produce a usable callsign rather than an
 * empty one, because a contact with no name is one an operator cannot address.</p>
 */
class CallsignTest {

    private static final JID USER = new JID("demo-user@demo-xmpp.example.net");

    private static GeoChatEgress egress(Function<JID, String> profile, boolean fromNickname, String suffix) {
        GeoChatEgress egress = new GeoChatEgress(null, null, null, null, null, 60);
        egress.setNicknameSource(profile);
        egress.configureCallsigns(fromNickname, suffix);
        return egress;
    }

    @Nested
    @DisplayName("where the name comes from")
    class Source {

        @Test
        @DisplayName("the profile name is used when there is one")
        void profileNameWins() {
            assertEquals("Simon Gagnon", egress(jid -> "Simon Gagnon", true, "").callsignFor(USER));
        }

        @Test
        @DisplayName("the account name is used when the profile has no name")
        void fallsBackToAccountName() {
            // Not an error case — plenty of accounts have no display name, and this is why the
            // setting can be left on for everyone rather than needing per-user curation.
            assertEquals("demo-user", egress(jid -> null, true, "").callsignFor(USER));
            assertEquals("demo-user", egress(jid -> "   ", true, "").callsignFor(USER));
        }

        @Test
        @DisplayName("switching the setting off ignores the profile entirely")
        void settingOffUsesAccountName() {
            assertEquals("demo-user", egress(jid -> "Simon Gagnon", false, "").callsignFor(USER));
        }

        @Test
        @DisplayName("a directory that cannot be read still yields a callsign")
        void lookupFailureIsNotFatal() {
            // The profile lookup crosses into UserManager and possibly LDAP. A message must reach
            // the radio whether or not that succeeds, so a throwing lookup falls back rather than
            // propagating out through the send path.
            GeoChatEgress egress = egress(jid -> {
                throw new IllegalStateException("directory unavailable");
            }, true, "-mesh");

            assertEquals("demo-user-mesh", egress.callsignFor(USER));
        }
    }

    @Nested
    @DisplayName("the suffix")
    class Suffix {

        @Test
        @DisplayName("it is appended to a profile name")
        void appendedToProfileName() {
            assertEquals("Simon Gagnon-mesh", egress(jid -> "Simon Gagnon", true, "-mesh").callsignFor(USER));
        }

        @Test
        @DisplayName("it is appended to the account name too")
        void appendedToAccountName() {
            assertEquals("demo-user-mesh", egress(jid -> null, true, "-mesh").callsignFor(USER));
        }

        @Test
        @DisplayName("it is appended to a room nickname, so one person has one name on the air")
        void appendedToRoomNickname() {
            // Room messages keep the nickname the sender chose, but wear the same mark. Marking
            // only direct messages would show the same person under two names on the same radio.
            assertEquals("Simon-mesh", egress(jid -> "ignored", true, "-mesh").roomCallsignFor("Simon"));
        }

        @Test
        @DisplayName("an empty suffix changes nothing")
        void emptySuffixIsInert() {
            assertEquals("Simon", egress(jid -> "Simon", true, "").callsignFor(USER));
            assertEquals("Simon", egress(jid -> "Simon", true, "   ").callsignFor(USER));
        }
    }

    @Nested
    @DisplayName("names that are not well behaved")
    class Hostile {

        @Test
        @DisplayName("newlines and control characters are flattened")
        void controlCharactersRemoved() {
            // This goes into an XML attribute on a shared segment. dom4j would escape it, but a
            // callsign spanning two lines is unreadable in a contact list either way.
            String callsign = egress(jid -> "Simon\n\tGagnon\r", true, "").callsignFor(USER);

            assertEquals("Simon Gagnon", callsign);
            assertTrue(callsign.chars().noneMatch(Character::isISOControl));
        }

        @Test
        @DisplayName("an absurdly long profile name is capped")
        void longNameCapped() {
            String callsign = egress(jid -> "A".repeat(500), true, "").callsignFor(USER);

            assertTrue(callsign.length() <= 64, "a callsign of " + callsign.length()
                + " chars is a whole radio frame spent on one name");
        }

        @Test
        @DisplayName("two users sharing a profile name stay two contacts")
        void sameNameDifferentUsers() {
            // Profile names are not unique and nothing stops two people choosing one. That is
            // survivable only because ATAK correlates by UID, and the UID hashes the bare JID —
            // so this asserts the property that makes a duplicate name cosmetic rather than a
            // misrouted conversation.
            GeoChatEgress egress = egress(jid -> "Simon Gagnon", true, "-mesh");
            JID other = new JID("2502-user@demo-xmpp.example.net");

            assertEquals(egress.callsignFor(USER), egress.callsignFor(other));
            assertNotEquals(egress.uidFor(USER, "Simon Gagnon"), egress.uidFor(other, "Simon Gagnon"));
        }
    }
}
