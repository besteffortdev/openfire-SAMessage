package com.igniterealtime.openfire.plugin.samessage.bridge;

import com.igniterealtime.openfire.plugin.samessage.cot.CotEvent;
import com.igniterealtime.openfire.plugin.samessage.cot.CotParseException;
import com.igniterealtime.openfire.plugin.samessage.cot.GeoChatMessage;
import com.igniterealtime.openfire.plugin.samessage.cot.TakFrame;
import com.igniterealtime.openfire.plugin.samessage.cot.TakMessage;
import com.igniterealtime.openfire.plugin.samessage.net.MulticastTransport;
import com.igniterealtime.openfire.plugin.samessage.net.ProtocolNegotiator;
import org.dom4j.Element;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.xmpp.packet.JID;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The beacon that makes an XMPP user an ATAK contact. ATAK reports nothing when it ignores one, so
 * its type, and a UID matching the user's messages, are asserted here rather than found on a radio.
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

    /** A transport that records what would have gone out on the SA group, and counts as running. */
    private static final class RecordingTransport extends MulticastTransport {
        final List<byte[]> sent = new ArrayList<>();

        RecordingTransport() {
            super(null);
        }

        @Override
        public boolean send(Channel channel, byte[] payload) {
            if (channel == Channel.SA) sent.add(payload);
            return true;
        }

        @Override
        public boolean isRunning() {
            return true;
        }

        TakFrame.Decoded last() throws CotParseException {
            return TakFrame.decode(sent.get(sent.size() - 1));
        }
    }

    /** The beacon with its two switches on, so nothing here reads Openfire's properties. */
    private static final class SwitchedOnBeacon extends MeshContactBeacon {
        final Set<JID> occupants = new HashSet<>();

        SwitchedOnBeacon(MulticastTransport transport, ProtocolNegotiator negotiator) {
            super(transport, negotiator, egress(), new LoopGuard("OPENFIRE", "Openfire-SAMessage"));
            configure("White", "Team Member", 180, 900, "Openfire-SAMessage");
            setRoomOccupants(() -> Set.copyOf(occupants));
        }

        @Override
        public boolean isEnabled() {
            return true;
        }

        @Override
        public boolean roomsEnabled() {
            return true;
        }
    }

    private static final JID OTHER = new JID("demo-user-b@demo-xmpp.example.net");

    @Nested
    @DisplayName("announcing room occupants")
    class RoomPresence {

        private final RecordingTransport transport = new RecordingTransport();
        private final SwitchedOnBeacon beacon = new SwitchedOnBeacon(transport, new ProtocolNegotiator("OURS"));

        @Test
        @DisplayName("joining a bridged room beacons the user at once, without waiting for the sweep")
        void joinBeaconsAtOnce() throws Exception {
            beacon.occupants.add(USER);
            beacon.syncRooms();

            assertEquals(1, transport.sent.size());
            CotEvent event = transport.last().event();
            assertEquals(beacon.contactEvent(USER, 180).uid, event.uid);
            assertTrue(event.staleTime > event.startTime, "a join must announce, not withdraw");
            assertEquals(1, beacon.stats().inRooms());
        }

        @Test
        @DisplayName("a second sync with nobody new sends nothing; the sweep keeps them alive")
        void syncIsIdempotent() {
            beacon.occupants.add(USER);
            beacon.syncRooms();
            beacon.syncRooms();
            assertEquals(1, transport.sent.size(), "room events must not re-beacon users already announced");

            beacon.beacon();
            assertEquals(2, transport.sent.size(), "the periodic sweep re-announces room occupants");
        }

        @Test
        @DisplayName("leaving the last bridged room withdraws the contact with an already-stale beacon")
        void leaveWithdraws() throws Exception {
            beacon.occupants.add(USER);
            beacon.syncRooms();
            beacon.occupants.remove(USER);
            beacon.syncRooms();

            assertEquals(2, transport.sent.size());
            CotEvent gone = transport.last().event();
            assertEquals(gone.startTime, gone.staleTime);
            assertEquals(0, beacon.stats().announced());
        }

        @Test
        @DisplayName("a user in a private conversation stays announced after leaving the room")
        void conversationOutlivesTheRoom() {
            beacon.occupants.add(USER);
            beacon.syncRooms();
            beacon.markActive(USER);
            assertEquals(1, transport.sent.size(), "already announced by the room, so no second beacon");

            beacon.occupants.remove(USER);
            beacon.syncRooms();
            assertEquals(1, transport.sent.size(), "withdrawing would cut off the operator mid-conversation");
            assertEquals(1, beacon.stats().announced());
        }

        @Test
        @DisplayName("each user is one contact, however many bridged rooms they are in")
        void oneContactPerUser() {
            beacon.occupants.add(new JID("demo-user@demo-xmpp.example.net/phone"));
            beacon.occupants.add(new JID("demo-user@demo-xmpp.example.net/laptop"));
            beacon.syncRooms();
            assertEquals(1, transport.sent.size());
            assertEquals(1, beacon.stats().announced());
        }

        @Test
        @DisplayName("the announcement cap covers room occupants too")
        void capCoversRooms() {
            for (int i = 0; i < MeshContactBeacon.MAX_ANNOUNCED + 5; i++) {
                beacon.occupants.add(new JID("user" + i + "@demo-xmpp.example.net"));
            }
            beacon.syncRooms();
            assertEquals(MeshContactBeacon.MAX_ANNOUNCED, beacon.stats().announced());
            assertEquals(MeshContactBeacon.MAX_ANNOUNCED, transport.sent.size());
        }

        @Test
        @DisplayName("withdrawing everything covers room occupants and conversations alike")
        void withdrawAllCoversBoth() throws Exception {
            beacon.occupants.add(USER);
            beacon.syncRooms();
            beacon.markActive(OTHER);
            transport.sent.clear();

            beacon.withdrawAll();
            assertEquals(2, transport.sent.size());
            for (byte[] payload : transport.sent) {
                CotEvent e = TakFrame.decode(payload).event();
                assertEquals(e.startTime, e.staleTime);
            }
            assertEquals(0, beacon.stats().announced());
        }

        @Test
        @DisplayName("nothing is sent while the bridge is off the air")
        void silentOffAir() {
            SwitchedOnBeacon grounded = new SwitchedOnBeacon(null, new ProtocolNegotiator("OURS"));
            grounded.occupants.add(USER);
            grounded.syncRooms();
            assertEquals(0, grounded.stats().announced(),
                "recording a user as announced when nothing left would hide them from the next sweep");
        }
    }

    @Nested
    @DisplayName("on the wire")
    class WireFormat {

        @Test
        @DisplayName("with no XML-only peer heard, a room join goes out as TAK protocol 1 (protobuf)")
        void protobufByDefault() throws Exception {
            RecordingTransport transport = new RecordingTransport();
            SwitchedOnBeacon beacon = new SwitchedOnBeacon(transport, new ProtocolNegotiator("OURS"));
            beacon.occupants.add(USER);
            beacon.syncRooms();

            byte[] payload = transport.sent.get(0);
            assertEquals(TakFrame.MAGIC, payload[0] & 0xff);
            assertEquals(TakFrame.VERSION_PROTOBUF, payload[1] & 0xff);
            assertEquals(TakFrame.VERSION_PROTOBUF, transport.last().version());
        }

        @Test
        @DisplayName("contact, team and device travel as typed protobuf fields, not as an XML fragment")
        void typedDetail() throws Exception {
            // ATAK's protobuf path reads a contact from the typed Contact and Group messages. Sending
            // them inside xmlDetail would still decode here, so the raw bytes are checked too.
            RecordingTransport transport = new RecordingTransport();
            SwitchedOnBeacon beacon = new SwitchedOnBeacon(transport, new ProtocolNegotiator("OURS"));
            beacon.occupants.add(USER);
            beacon.syncRooms();

            String raw = new String(transport.sent.get(0), StandardCharsets.ISO_8859_1);
            assertFalse(raw.contains("<contact"), "contact leaked into xmlDetail");
            assertFalse(raw.contains("<__group"), "__group leaked into xmlDetail");
            assertFalse(raw.contains("<takv"), "takv leaked into xmlDetail");
            assertTrue(raw.contains("<uid Droid="), "uid has no typed field, so it must ride in xmlDetail");

            CotEvent event = transport.last().event();
            assertEquals("a-f-G-U-C", event.type);
            assertEquals("demo-user", event.detailChild("contact").attributeValue("callsign"));
            assertEquals("*:-1:stcp", event.detailChild("contact").attributeValue("endpoint"));
            assertEquals("White", event.detailChild("__group").attributeValue("name"));
            assertEquals("Team Member", event.detailChild("__group").attributeValue("role"));
            assertEquals("Openfire", event.detailChild("takv").attributeValue("device"));
            assertNotNull(event.detailChild("_flow-tags_"), "the echo marker must survive protobuf");
        }

        @Test
        @DisplayName("one XML-only peer on the segment moves the room-presence beacon to XML")
        void xmlWhenAPeerNeedsIt() throws Exception {
            ProtocolNegotiator negotiator = new ProtocolNegotiator("OURS");
            CotEvent heard = new CotEvent();
            heard.uid = "ANDROID-legacy";
            heard.type = "a-f-G-U-C";
            negotiator.observe(new TakFrame.Decoded(TakFrame.VERSION_XML, TakMessage.of(heard)));

            RecordingTransport transport = new RecordingTransport();
            SwitchedOnBeacon beacon = new SwitchedOnBeacon(transport, negotiator);
            beacon.occupants.add(USER);
            beacon.syncRooms();

            assertEquals(TakFrame.VERSION_XML, transport.last().version());
            assertEquals("demo-user", transport.last().event().detailChild("contact").attributeValue("callsign"));
        }
    }
}
