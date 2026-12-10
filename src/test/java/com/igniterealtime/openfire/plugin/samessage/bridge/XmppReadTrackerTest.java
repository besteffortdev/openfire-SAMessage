package com.igniterealtime.openfire.plugin.samessage.bridge;

import com.igniterealtime.openfire.plugin.samessage.cot.CotEvent;
import com.igniterealtime.openfire.plugin.samessage.cot.GeoChatMessage;
import com.igniterealtime.openfire.plugin.samessage.cot.GeoChatReceipt;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.xmpp.packet.JID;
import org.xmpp.packet.Message;
import org.xmpp.packet.Packet;
import org.xmpp.packet.PacketError;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An operator's one-to-one message, tracked until the XMPP user's client acknowledges it. The
 * operator must get a receipt only for what the client actually confirmed, and only from its recipient.
 */
class XmppReadTrackerTest {

    private static final JID USER = new JID("demo-user@demo-xmpp.example.net");
    private static final JID OTHER = new JID("demo-user-b@demo-xmpp.example.net");
    private static final JID OPERATOR = new JID("blazer@mesh.demo-xmpp.example.net/abc");

    private long now = 1_000_000L;
    private final List<GeoChatReceipt> toMesh = new ArrayList<>();
    private final List<Packet> toXmpp = new ArrayList<>();
    private final XmppReadTracker tracker = new XmppReadTracker(r -> toMesh.add(r), toXmpp::add, () -> now);

    private static GeoChatMessage fromOperator(String messageId) {
        GeoChatMessage m = new GeoChatMessage();
        m.senderUid = "ANDROID-1";
        m.senderCallsign = "BLAZER";
        m.chatroom = "demo-user";
        m.messageId = messageId;
        m.text = "on station";
        CotEvent origin = new CotEvent();
        origin.uid = "GeoChat.ANDROID-1.demo-user." + messageId;
        m.origin = origin;
        return m;
    }

    private static Message chat() {
        Message chat = new Message();
        chat.setType(Message.Type.chat);
        chat.setFrom(OPERATOR);
        chat.setTo(USER);
        chat.setBody("on station");
        return chat;
    }

    /** Delivers a message and returns the stanza id the user's client will acknowledge it by. */
    private String deliver(String messageId) {
        assertTrue(tracker.deliver(fromOperator(messageId), chat(), "OPENFIRE.abc", "demo-user"));
        return ((Message) toXmpp.get(toXmpp.size() - 1)).getID();
    }

    private static Message ack(JID from, String element, String ns, String id) {
        Message ack = new Message();
        ack.setFrom(new JID(from.toBareJID() + "/phone"));
        ack.setTo(OPERATOR);
        ack.addChildElement(element, ns).addAttribute("id", id);
        return ack;
    }

    @Nested
    @DisplayName("delivering")
    class Delivering {

        @Test
        @DisplayName("the stanza asks for both a receipt and chat markers")
        void asksForAcknowledgement() {
            deliver("M1");
            Message sent = (Message) toXmpp.get(0);
            assertNotNull(sent.getID());
            assertTrue(XmppReceipts.requestsReceipt(sent));
            assertTrue(XmppReceipts.isMarkable(sent));
        }

        @Test
        @DisplayName("nothing is acknowledged to the operator just for having been routed")
        void routingIsNotDelivery() {
            deliver("M1");
            assertEquals(0, toMesh.size());
        }

        @Test
        @DisplayName("a retransmit is not delivered twice, and re-sends what was acknowledged")
        void retransmitIsAnswered() {
            String id = deliver("M1");
            tracker.onUserAck(ack(USER, "received", XmppReceipts.NS_RECEIPTS, id));

            assertFalse(tracker.deliver(fromOperator("M1"), chat(), "OPENFIRE.abc", "demo-user"));
            assertEquals(1, toXmpp.size(), "the user must not see the message twice");
            assertEquals(2, toMesh.size(), "the operator evidently missed the receipt, so it goes again");
            assertEquals(GeoChatReceipt.Kind.DELIVERED, toMesh.get(1).kind);
        }
    }

    @Nested
    @DisplayName("acknowledging to the operator")
    class Acknowledging {

        @Test
        @DisplayName("an XEP-0184 receipt becomes a delivered receipt, once")
        void receivedIsDelivered() {
            String id = deliver("M1");
            assertTrue(tracker.onUserAck(ack(USER, "received", XmppReceipts.NS_RECEIPTS, id)));
            tracker.onUserAck(ack(USER, "received", XmppReceipts.NS_RECEIPTS, id));

            assertEquals(1, toMesh.size());
            GeoChatReceipt r = toMesh.get(0);
            assertEquals(GeoChatReceipt.Kind.DELIVERED, r.kind);
            assertEquals("M1", r.messageId);
            assertEquals("BLAZER", r.recipientCallsign);
            assertEquals("OPENFIRE.abc", r.senderUid);
        }

        @Test
        @DisplayName("a displayed marker sends delivered then read")
        void displayedIsRead() {
            String id = deliver("M1");
            tracker.onUserAck(ack(USER, "displayed", XmppReceipts.NS_MARKERS, id));

            assertEquals(2, toMesh.size());
            assertEquals(GeoChatReceipt.Kind.DELIVERED, toMesh.get(0).kind);
            assertEquals(GeoChatReceipt.Kind.READ, toMesh.get(1).kind);
        }

        @Test
        @DisplayName("a displayed marker covers that operator's earlier messages too, as XEP-0333 says")
        void displayedCoversEarlier() {
            deliver("M1");
            deliver("M2");
            String third = deliver("M3");
            tracker.onUserAck(ack(USER, "displayed", XmppReceipts.NS_MARKERS, third));

            long reads = toMesh.stream().filter(r -> r.kind == GeoChatReceipt.Kind.READ).count();
            assertEquals(3, reads);
            assertEquals(0, tracker.stats().awaitingRead());
        }

        @Test
        @DisplayName("only the recipient can acknowledge a message")
        void onlyTheRecipient() {
            String id = deliver("M1");
            assertFalse(tracker.onUserAck(ack(OTHER, "displayed", XmppReceipts.NS_MARKERS, id)));
            assertEquals(0, toMesh.size());
        }
    }

    @Nested
    @DisplayName("when Openfire returns the message")
    class Bounces {

        private Message bounce(String id, PacketError.Condition condition) {
            Message error = new Message();
            error.setID(id);
            error.setType(Message.Type.error);
            error.setFrom(USER);
            error.setTo(OPERATOR);
            error.setError(condition);
            return error;
        }

        @Test
        @DisplayName("it is delivered again later, at a growing interval")
        void redelivered() {
            String id = deliver("M1");
            assertTrue(tracker.onBounce(bounce(id, PacketError.Condition.service_unavailable)));

            now += 59_000;
            tracker.sweep();
            assertEquals(1, toXmpp.size());
            now += 1_000;
            tracker.sweep();
            assertEquals(2, toXmpp.size());
            assertEquals(id, ((Message) toXmpp.get(1)).getID(), "the same id, so the client's acknowledgement still matches");
        }

        @Test
        @DisplayName("not when the condition says retrying cannot help")
        void permanent() {
            String id = deliver("M1");
            tracker.onBounce(bounce(id, PacketError.Condition.item_not_found));
            now += 3_600_000;
            tracker.sweep();
            assertEquals(1, toXmpp.size());
        }

        @Test
        @DisplayName("and no longer once the client has acknowledged it")
        void stopsOnAck() {
            String id = deliver("M1");
            tracker.onBounce(bounce(id, PacketError.Condition.service_unavailable));
            tracker.onUserAck(ack(USER, "received", XmppReceipts.NS_RECEIPTS, id));
            now += 600_000;
            tracker.sweep();
            assertEquals(1, toXmpp.size());
        }
    }
}
