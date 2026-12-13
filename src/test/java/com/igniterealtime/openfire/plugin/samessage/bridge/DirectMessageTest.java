package com.igniterealtime.openfire.plugin.samessage.bridge;

import com.igniterealtime.openfire.plugin.samessage.cot.CotEvent;
import com.igniterealtime.openfire.plugin.samessage.cot.GeoChatMessage;
import com.igniterealtime.openfire.plugin.samessage.mesh.MeshContact;
import com.igniterealtime.openfire.plugin.samessage.mesh.MeshContactRegistry;
import org.dom4j.Element;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.xmpp.packet.JID;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Where a one-to-one message goes. Every mistake here delivers a message to the wrong place rather
 * than failing: the wrong operator, a dropped reply, or a private message shown to the whole segment.
 */
class DirectMessageTest {

    private static final String MESH_DOMAIN = "mesh.example.org";
    private static final String WINTAK_UID = "S-1-5-21-3930077077-2944213393-2779434791-500";
    private static final String ANDROID_UID = "ANDROID-352214081234567";

    /** Enough of an egress to mint and reverse UIDs; the transport is never reached. */
    private static GeoChatEgress egress() {
        return new GeoChatEgress(null, null, null, null, null, 60);
    }

    private static MeshContactRegistry registryWith(String... uidsAndCallsigns) {
        MeshContactRegistry registry = new MeshContactRegistry();
        for (int i = 0; i < uidsAndCallsigns.length; i += 2) {
            registry.touch(uidsAndCallsigns[i], uidsAndCallsigns[i + 1]);
        }
        return registry;
    }

    private static JID mesh(String node, String resource) {
        return new JID(node, MESH_DOMAIN, resource);
    }

    @Nested
    @DisplayName("finding the operator behind an address")
    class Lookup {

        @Test
        @DisplayName("an operator is found by the address their callsign produced")
        void foundByNode() {
            MeshContactRegistry registry = registryWith(WINTAK_UID, "BLAZER");
            DirectMessageBridge bridge = new DirectMessageBridge(registry, egress(), null, null, null);

            MeshContact found = bridge.lookup(mesh("blazer", null));
            assertNotNull(found);
            assertEquals(WINTAK_UID, found.uid);
        }

        @Test
        @DisplayName("a callsign that had to be sanitised is still found")
        void foundAfterSanitising() {
            // The negative half: comparing the callsign as text would look for "Alpha 1 (Recon)"
            // and never find it behind alpha-1--recon@mesh..., so the operator would be visible in
            // the roster and unreachable by message.
            MeshContactRegistry registry = registryWith(WINTAK_UID, "Alpha 1 (Recon)");
            DirectMessageBridge bridge = new DirectMessageBridge(registry, egress(), null, null, null);

            String node = MeshComponent.nodeFor(WINTAK_UID, "Alpha 1 (Recon)");
            assertNotEquals("Alpha 1 (Recon)", node, "the callsign was usable as-is, so this "
                + "proves nothing about sanitising");
            assertNotNull(bridge.lookup(mesh(node, null)));
        }

        @Test
        @DisplayName("the resource picks between two operators sharing a callsign")
        void resourceDisambiguates() {
            MeshContactRegistry registry = registryWith(WINTAK_UID, "BLAZER", ANDROID_UID, "BLAZER");
            DirectMessageBridge bridge = new DirectMessageBridge(registry, egress(), null, null, null);

            MeshContact first = bridge.lookup(mesh("blazer", MeshComponent.resourceFor(WINTAK_UID)));
            MeshContact second = bridge.lookup(mesh("blazer", MeshComponent.resourceFor(ANDROID_UID)));

            assertEquals(WINTAK_UID, first.uid);
            assertEquals(ANDROID_UID, second.uid);
        }

        @Test
        @DisplayName("an address with the resource still reaches an operator who changed callsign")
        void resourceSurvivesRename() {
            MeshContactRegistry registry = registryWith(WINTAK_UID, "BLAZER");
            registry.touch(WINTAK_UID, "COBRA");
            DirectMessageBridge bridge = new DirectMessageBridge(registry, egress(), null, null, null);

            MeshContact found = bridge.lookup(mesh("blazer", MeshComponent.resourceFor(WINTAK_UID)));
            assertNotNull(found);
            assertEquals("COBRA", found.callsign);
            // The bare old address names nobody any more: only the resource carries over.
            assertNull(bridge.lookup(mesh("blazer", null)));
        }

        @Test
        @DisplayName("a bare address reaches one of the holders rather than nobody")
        void bareAddressStillResolves() {
            // A contact list holds bare JIDs, so this is the ordinary case, not an edge one.
            // Either holder is a correct answer: GeoChat addresses by callsign, so the message
            // reaches both of them on the air whichever is picked here.
            MeshContactRegistry registry = registryWith(WINTAK_UID, "BLAZER", ANDROID_UID, "BLAZER");
            DirectMessageBridge bridge = new DirectMessageBridge(registry, egress(), null, null, null);

            MeshContact found = bridge.lookup(mesh("blazer", null));
            assertNotNull(found);
            assertTrue(WINTAK_UID.equals(found.uid) || ANDROID_UID.equals(found.uid));
        }

        @Test
        @DisplayName("an operator who has gone quiet is reported missing, not guessed at")
        void unknownIsNull() {
            // Null is the ordinary answer, not a failure: a contact list outlives the beacon that
            // filled it, so a message can be sent to someone who has just gone off the air.
            DirectMessageBridge bridge =
                new DirectMessageBridge(registryWith(WINTAK_UID, "BLAZER"), egress(), null, null, null);

            assertNull(bridge.lookup(mesh("viper", null)));
            assertNull(bridge.lookup(mesh("blazer", "wrong-resource")));
            assertNull(bridge.lookup(new JID(null, MESH_DOMAIN, null)));
            assertNull(bridge.lookup(null));
        }
    }

    @Nested
    @DisplayName("routing a reply back to the right user")
    class ReverseLookup {

        @Test
        @DisplayName("a UID minted for a user resolves back to that user")
        void roundTrips() {
            GeoChatEgress egress = egress();
            JID user = new JID("someone@example.org");

            String uid = egress.uidFor(user, "someone");
            assertEquals(user.asBareJID(), egress.userFor(uid));
        }

        @Test
        @DisplayName("two users never resolve to the same account")
        void noCollision() {
            GeoChatEgress egress = egress();
            JID first = new JID("alice@example.org");
            JID second = new JID("bob@example.org");

            String firstUid = egress.uidFor(first, "alice");
            String secondUid = egress.uidFor(second, "bob");

            assertNotEquals(firstUid, secondUid);
            assertEquals(first.asBareJID(), egress.userFor(firstUid));
            assertEquals(second.asBareJID(), egress.userFor(secondUid));
        }

        @Test
        @DisplayName("a UID from an ATAK client resolves to nobody")
        void foreignUidIsNotOurs() {
            // Without this the bridge would treat ordinary room traffic as a private message and
            // deliver it to whichever account it happened to match.
            GeoChatEgress egress = egress();
            assertNull(egress.userFor(WINTAK_UID));
            assertNull(egress.userFor(null));
        }

        @Test
        @DisplayName("the addressee is read from either place a client puts it")
        void addresseeFromEitherField() {
            GeoChatEgress egress = egress();
            DirectMessageBridge bridge = new DirectMessageBridge(new MeshContactRegistry(), egress, null, null, null);
            JID user = new JID("someone@example.org");
            String uid = egress.uidFor(user, "someone");

            // ATAK names the other party in chatgrp...
            GeoChatMessage viaMembers = new GeoChatMessage();
            viaMembers.memberUids.add(uid);
            assertEquals(user.asBareJID(), bridge.addressee(viaMembers));

            // ...and identifies the conversation by the same UID in __chat@id.
            GeoChatMessage viaId = new GeoChatMessage();
            viaId.chatroomId = uid;
            assertEquals(user.asBareJID(), bridge.addressee(viaId));

            // Room traffic names neither, and must not be mistaken for a private message.
            GeoChatMessage broadcast = new GeoChatMessage();
            broadcast.chatroom = GeoChatMessage.ALL_CHAT_ROOMS;
            broadcast.chatroomId = GeoChatMessage.ALL_CHAT_ROOMS;
            broadcast.memberUids.add(WINTAK_UID);
            assertNull(bridge.addressee(broadcast));
        }
    }

    @Nested
    @DisplayName("what goes on the air")
    class DirectedGeoChat {

        private CotEvent directed() {
            GeoChatMessage message = GeoChatEgress.directMessage(
                "OPENFIRE.a1b2c3d4e5f6", "someone", WINTAK_UID, "BLAZER", "on my way",
                "BAO.F.ATAK");
            return message.toCotEvent("Openfire-SAMessage");
        }

        @Test
        @DisplayName("it is addressed to the recipient by callsign")
        void carriesMartiDest() {
            // Without marti/dest every client on the segment displays the message. This is the
            // difference between a private message and a broadcast that names someone.
            Element marti = directed().detailChild("marti");
            assertNotNull(marti, "a directed message must carry a marti block");

            List<Element> dests = marti.elements("dest");
            assertEquals(1, dests.size());
            assertEquals("BLAZER", dests.get(0).attributeValue("callsign"));
        }

        @Test
        @DisplayName("both parties are named by UID, which is what threads the reply")
        void carriesBothUids() {
            Element chat = directed().detailChild("__chat");
            assertNotNull(chat);
            Element chatgrp = chat.element("chatgrp");
            assertNotNull(chatgrp);

            assertEquals("OPENFIRE.a1b2c3d4e5f6", chatgrp.attributeValue("uid0"));
            assertEquals(WINTAK_UID, chatgrp.attributeValue("uid1"));
        }

        @Test
        @DisplayName("the conversation is filed under the recipient, not under a room")
        void conversationIsThePerson() {
            // ATAK files a private conversation under the other party. Naming a room here would
            // put the message in that room on every client that has it.
            Element chat = directed().detailChild("__chat");
            assertEquals("BLAZER", chat.attributeValue("chatroom"));
            assertEquals(WINTAK_UID, chat.attributeValue("id"));
            assertNotEquals(GeoChatMessage.ALL_CHAT_ROOMS, chat.attributeValue("chatroom"));
        }

        @Test
        @DisplayName("a contact known only by callsign is still addressable")
        void noUidStillAddresses() {
            GeoChatMessage message = GeoChatEgress.directMessage(
                "OPENFIRE.a1b2c3d4e5f6", "someone", null, "BLAZER", "on my way", "BAO.F.ATAK");

            assertEquals("BLAZER", message.chatroomId);
            assertEquals(List.of("BLAZER"), message.destinations);
            assertTrue(message.memberUids.isEmpty());
        }

        @Test
        @DisplayName("it is recognisable as ours when it echoes back")
        void carriesTheFlowTag() {
            // The message goes out on the same group the bridge listens to. Without the flow tag
            // it comes straight back in and is delivered to the sender as an incoming message.
            assertNotNull(directed().detailChild("_flow-tags_"));
        }

        @Test
        @DisplayName("the sender's own identity travels with it")
        void carriesSenderIdentity() {
            GeoChatMessage message = GeoChatEgress.directMessage(
                "OPENFIRE.a1b2c3d4e5f6", "someone", WINTAK_UID, "BLAZER", "on my way",
                "BAO.F.ATAK");

            assertEquals("someone", message.senderCallsign);
            assertEquals("BAO.F.ATAK.OPENFIRE.a1b2c3d4e5f6", message.source);
            assertSame(message.text, "on my way");
        }
    }
}
