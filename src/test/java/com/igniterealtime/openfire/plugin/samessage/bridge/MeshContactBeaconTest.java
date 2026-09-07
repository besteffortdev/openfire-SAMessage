package com.igniterealtime.openfire.plugin.samessage.bridge;

import com.igniterealtime.openfire.plugin.samessage.cot.CotEvent;
import com.igniterealtime.openfire.plugin.samessage.cot.GeoChatMessage;
import org.dom4j.Element;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.xmpp.packet.JID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The situational-awareness beacon that makes an XMPP user an ATAK contact.
 *
 * <p>Every failure this guards against is silent. ATAK does not report a contact it declined to
 * create or a message it could not file: an event that is not an atom simply never becomes a
 * contact, and a beacon announcing a different UID from the one the user's messages carry creates a
 * contact that looks right and receives nothing. Both look identical from this side — the message
 * is transmitted and correctly addressed — which is exactly why they are asserted here rather than
 * discovered on a radio.</p>
 */
class MeshContactBeaconTest {

    private static final JID USER = new JID("demo-user@demo-xmpp.example.net");

    /** Enough of an egress to mint UIDs; nothing here reaches a transport. */
    private static GeoChatEgress egress() {
        return new GeoChatEgress(null, null, null, null, null, 60);
    }

    private static MeshContactBeacon beacon() {
        MeshContactBeacon beacon = new MeshContactBeacon(null, null, egress(), null);
        beacon.configure("White", "Team Member", 180, 900, "Openfire-SAMessage");
        return beacon;
    }

    @Nested
    @DisplayName("what makes it a contact")
    class ContactShape {

        @Test
        @DisplayName("it is an atom, which is the only thing ATAK will make a contact from")
        void isAnAtom() {
            // Proven on a live WinTAK: b-t-f and t-x-c-t events carrying the same contact detail
            // produced no contact list entry at all. Only the a-* family does.
            CotEvent event = beacon().contactEvent(USER, 180);
            assertTrue(event.type.startsWith("a-"),
                "a non-atom event never becomes an ATAK contact, however well formed");
            assertTrue(event.isSituationalAwareness());
        }

        @Test
        @DisplayName("it carries a callsign and an endpoint to reply to")
        void carriesContactDetail() {
            Element contact = beacon().contactEvent(USER, 180).detailChild("contact");
            assertNotNull(contact, "without <contact> there is no contact");
            assertEquals("demo-user", contact.attributeValue("callsign"));
            assertNotNull(contact.attributeValue("endpoint"),
                "ATAK reads the reply address from here; absent means replies have nowhere to go");
        }

        @Test
        @DisplayName("with no listener bound it advertises the no-endpoint form")
        void noListenerStillAnnounces() {
            // Degrading to one-way is correct. Suppressing the beacon entirely would remove the
            // contact and take the working direction down with the broken one.
            Element contact = beacon().contactEvent(USER, 180).detailChild("contact");
            assertEquals("*:-1:stcp", contact.attributeValue("endpoint"));
        }

        @Test
        @DisplayName("it joins the configured team, which is what makes the marker hideable")
        void joinsConfiguredTeam() {
            // The team is the only lever that separates a contact from a map icon: an operator
            // hides the team in the overlay manager and keeps the contact. Getting this wrong puts
            // XMPP users on an operator's team and makes them unhideable.
            Element group = beacon().contactEvent(USER, 180).detailChild("__group");
            assertNotNull(group);
            assertEquals("White", group.attributeValue("name"));
            assertEquals("Team Member", group.attributeValue("role"));
        }

        @Test
        @DisplayName("no position is invented")
        void carriesNoPosition() {
            // An ATAK client without a GPS fix beacons exactly this, so it is a shape the
            // receiving client already handles. Inventing coordinates would put XMPP accounts on
            // the map somewhere they are not.
            CotEvent event = beacon().contactEvent(USER, 180);
            assertEquals(0d, event.lat);
            assertEquals(0d, event.lon);
            assertEquals(CotEvent.UNKNOWN, event.ce);
        }

        @Test
        @DisplayName("it is recognisable as ours when it echoes back")
        void carriesTheFlowTag() {
            // Without this the bridge ingests its own beacon, lists its own users as mesh contacts
            // and injects them into rooms as occupants.
            assertNotNull(beacon().contactEvent(USER, 180).detailChild("_flow-tags_"));
        }
    }

    @Nested
    @DisplayName("agreeing with the messages the user sends")
    class IdentityAgreement {

        @Test
        @DisplayName("the announced UID is the one the user's private messages carry")
        void uidMatchesTheSender() {
            // This is the invariant the whole feature rests on. ATAK ties an incoming GeoChat to a
            // conversation by the sender's UID, so a beacon announcing anything else produces a
            // contact that exists and never receives a message.
            GeoChatEgress egress = egress();
            MeshContactBeacon beacon = new MeshContactBeacon(null, null, egress, null);
            beacon.configure("White", "Team Member", 180, 900, "Openfire-SAMessage");

            String announced = beacon.contactEvent(USER, 180).uid;

            GeoChatMessage message = GeoChatEgress.directMessage(
                egress.uidFor(USER, GeoChatEgress.callsignFor(USER)),
                GeoChatEgress.callsignFor(USER),
                "S-1-5-21-500", "BLAZER", "on my way", "BAO.F.ATAK");

            assertEquals(announced, message.senderUid);
            assertEquals(announced,
                message.toCotEvent(null).detailChild("__chat").element("chatgrp").attributeValue("uid0"));
        }

        @Test
        @DisplayName("the announced callsign is the one the message is signed with")
        void callsignMatchesTheSender() {
            Element contact = beacon().contactEvent(USER, 180).detailChild("contact");
            assertEquals(GeoChatEgress.callsignFor(USER), contact.attributeValue("callsign"));
        }
    }

    @Nested
    @DisplayName("withdrawing")
    class Withdrawal {

        @Test
        @DisplayName("a withdrawal is already stale when it is sent")
        void withdrawalIsStaleOnArrival() {
            // How a contact is removed: CoT has no delete, so an event whose stale time has already
            // passed is the retraction. A positive stale here would leave the contact in operators'
            // lists for the full window after the bridge stopped.
            CotEvent live = beacon().contactEvent(USER, 180);
            CotEvent gone = beacon().contactEvent(USER, 0);

            assertTrue(live.staleTime > live.startTime, "a live beacon must not be born stale");
            assertEquals(gone.startTime, gone.staleTime);
        }
    }
}
