package com.igniterealtime.openfire.plugin.samessage.bridge;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.xmpp.packet.JID;
import org.xmpp.packet.Presence;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Making a mesh operator appear in an ordinary contact list.
 *
 * <p>Two pieces are pure and are covered here; the rest needs a live {@code XMPPServer} for
 * {@code GroupManager}. Both fail silently if they are wrong, which is why they are worth pinning
 * down: an audience list parsed wrongly shares the contacts with nobody and looks exactly like the
 * feature being switched off, and a presence stanza built wrongly leaves every operator showing as
 * permanently offline in every client — a state no error is ever raised about.</p>
 */
class MeshRosterGroupTest {

    private static final JID BLAZER = new JID("blazer", "mesh.example.org", "4f2a91c7");
    private static final JID VIEWER = new JID("someone", "example.org", null);

    @Nested
    @DisplayName("who sees the contacts")
    class Audience {

        @Test
        @DisplayName("a list of group names is read in order, trimmed")
        void namesAreParsed() {
            // The names are LDAP groups on a real deployment, so they arrive however an admin typed
            // them into a config file or a form field.
            assertEquals(List.of("Ops", "Field Team"),
                MeshRosterGroup.parseAudience(" Ops , Field Team "));
        }

        @Test
        @DisplayName("empty means everybody, not nobody")
        void emptyIsEverybody() {
            // The distinction the whole feature rests on: an empty audience has to mean "share with
            // everyone", because sharing a group with nobody is indistinguishable from the switch
            // being off, and there is already a switch for that.
            assertTrue(MeshRosterGroup.parseAudience("").isEmpty());
            assertTrue(MeshRosterGroup.parseAudience(null).isEmpty());
            assertTrue(MeshRosterGroup.parseAudience("  ,  , ").isEmpty());
        }

        @Test
        @DisplayName("a star is everybody rather than a group named star")
        void starIsEverybody() {
            // The sister federation plugin spells "everyone" this way in its own visibility lists,
            // so someone will write it here. Taken literally it would be a group that matches
            // nothing, i.e. contacts shared with no one at all.
            assertTrue(MeshRosterGroup.parseAudience("*").isEmpty());
            assertEquals(List.of("Ops"), MeshRosterGroup.parseAudience("Ops,*"));
        }

        @Test
        @DisplayName("a group named twice is listed once")
        void duplicatesCollapse() {
            assertEquals(List.of("Ops"), MeshRosterGroup.parseAudience("Ops,ops,OPS"));
        }
    }

    @Nested
    @DisplayName("what a contact's presence says")
    class PresenceStanzas {

        @Test
        @DisplayName("a contact on the air is available, with its team as the status")
        void availableCarriesStatus() {
            Presence presence = MeshComponent.presenceFor(BLAZER, VIEWER, "ATAK mesh - Cyan");

            assertNull(presence.getType(), "available presence must carry no type attribute");
            assertEquals("ATAK mesh - Cyan", presence.getStatus());
            assertEquals(BLAZER, presence.getFrom());
            assertEquals(VIEWER, presence.getTo());
        }

        @Test
        @DisplayName("a contact that is gone is unavailable, not silence")
        void goneIsUnavailable() {
            // Returning nothing is the tempting mistake and the damaging one: an unanswered probe
            // leaves the client showing its last known state, so an operator who went off the air
            // stays green in everyone's contact list indefinitely.
            Presence presence = MeshComponent.presenceFor(BLAZER, VIEWER, null);

            assertEquals(Presence.Type.unavailable, presence.getType());
            assertEquals(BLAZER, presence.getFrom());
            assertEquals(VIEWER, presence.getTo());
        }

        @Test
        @DisplayName("presence comes from the full address, so a shared callsign stays two people")
        void presenceKeepsTheResource() {
            // The bare JID is what the roster holds, but presence must carry the resource: two
            // operators called BLAZER are one contact with two resources, and without the resource
            // either one going offline would take the other's presence with it.
            Presence presence = MeshComponent.presenceFor(BLAZER, VIEWER, "ATAK mesh");
            assertEquals("4f2a91c7", presence.getFrom().getResource());
        }

        @Test
        @DisplayName("a subscription request is answered, not left pending")
        void subscriptionIsApproved() {
            Presence approval = MeshComponent.reply(BLAZER, VIEWER, Presence.Type.subscribed);

            assertNotNull(approval.getType());
            assertEquals(Presence.Type.subscribed, approval.getType());
            assertEquals(BLAZER, approval.getFrom());
            assertEquals(VIEWER, approval.getTo());
        }
    }
}
