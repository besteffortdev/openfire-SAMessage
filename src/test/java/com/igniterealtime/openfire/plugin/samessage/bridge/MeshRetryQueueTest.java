package com.igniterealtime.openfire.plugin.samessage.bridge;

import com.igniterealtime.openfire.plugin.samessage.cot.GeoChatMessage;
import com.igniterealtime.openfire.plugin.samessage.cot.GeoChatReceipt;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.xmpp.packet.JID;
import org.xmpp.packet.Message;
import org.xmpp.packet.Packet;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Messages sent onto the radio, retransmitted until the mesh reads them. Driven by a fake clock, so
 * the backoff is asserted exactly rather than waited for.
 */
class MeshRetryQueueTest {

    private static final JID USER = new JID("demo-user@demo-xmpp.example.net/phone");
    private static final JID OPERATOR = new JID("blazer@mesh.demo-xmpp.example.net");

    private long now = 1_000_000L;
    private boolean radioUp = true;
    private final List<GeoChatMessage> transmitted = new ArrayList<>();
    private final List<Packet> toXmpp = new ArrayList<>();

    private final MeshRetryQueue queue = new MeshRetryQueue(
        m -> {
            if (radioUp) transmitted.add(m);
            return radioUp;
        },
        toXmpp::add, () -> now);

    {
        queue.configure(true, false, true, 20, 1800);
    }

    private static GeoChatMessage message(String id) {
        GeoChatMessage m = new GeoChatMessage();
        m.messageId = id;
        m.senderUid = "OPENFIRE.abc";
        m.chatroom = "BLAZER";
        m.text = "status?";
        return m;
    }

    private static MeshRetryQueue.Origin origin(boolean wantsReceipt, boolean markable) {
        return new MeshRetryQueue.Origin(USER, OPERATOR, "xmpp-1", wantsReceipt, markable);
    }

    private static GeoChatReceipt receipt(GeoChatReceipt.Kind kind, String id) {
        GeoChatReceipt r = new GeoChatReceipt();
        r.kind = kind;
        r.messageId = id;
        return r;
    }

    private void advance(long seconds) {
        now += seconds * 1000L;
        queue.tick();
    }

    @Nested
    @DisplayName("retransmitting")
    class Retransmitting {

        @Test
        @DisplayName("a one-to-one message is brought up to its writer's identity before each retransmit, until a receipt")
        void sendersAreRefreshedUntilAcknowledged() {
            List<JID> asked = new ArrayList<>();
            queue.setSenderRefresher((m, user) -> {
                asked.add(user);
                m.senderUid = "ANDROID-relayed";
                return false;
            });
            queue.trackDirect(message("A1"), origin(true, true), "S-1-5-21-500");
            advance(20);
            assertEquals(List.of(USER), asked);
            assertEquals("ANDROID-relayed", transmitted.get(0).senderUid, "refreshed before it left");

            queue.onReceipt(receipt(GeoChatReceipt.Kind.DELIVERED, "A1"));
            now += MeshRetryQueue.MAX_INTERVAL_MILLIS;
            queue.tick();
            assertEquals(2, transmitted.size(), "still retried until read");
            assertEquals(1, asked.size(), "but no longer refreshed: the recipient has it under that sender");
        }

        @Test
        @DisplayName("a retransmit waits one tick when its new sender was only now beaconed")
        void waitsForTheNewSendersBeacon() {
            boolean[] beaconed = {true};
            queue.setSenderRefresher((m, user) -> {
                boolean wait = beaconed[0];
                beaconed[0] = false;
                return wait;
            });
            queue.trackDirect(message("A1"), origin(true, true), "S-1-5-21-500");
            advance(20);
            assertEquals(0, transmitted.size());
            advance(5);
            assertEquals(1, transmitted.size());
        }

        @Test
        @DisplayName("a room message, or one without a recipient, is never refreshed")
        void roomMessagesAreNotRefreshed() {
            List<JID> asked = new ArrayList<>();
            queue.setSenderRefresher((m, user) -> !asked.add(user));
            queue.configure(true, true, true, 20, 1800);
            queue.trackRoom(message("R1"));
            queue.trackDirect(message("A1"), origin(true, true));
            advance(20);
            assertEquals(2, transmitted.size());
            assertTrue(asked.isEmpty());
        }

        @Test
        @DisplayName("nothing is resent before the first interval")
        void waitsForTheInterval() {
            queue.trackDirect(message("A1"), origin(true, true));
            advance(19);
            assertEquals(0, transmitted.size());
            advance(1);
            assertEquals(1, transmitted.size());
        }

        @Test
        @DisplayName("the interval doubles after each unanswered retransmit")
        void doublesTheInterval() {
            queue.trackDirect(message("A1"), origin(true, true));
            advance(20);    // 1st retransmit, next in 40
            advance(39);
            assertEquals(1, transmitted.size());
            advance(1);     // 2nd, next in 80
            assertEquals(2, transmitted.size());
            advance(80);
            assertEquals(3, transmitted.size());
        }

        @Test
        @DisplayName("the retransmit is the same message, so a client that has it keeps one copy")
        void sameMessage() {
            GeoChatMessage m = message("A1");
            queue.trackDirect(m, origin(true, true));
            advance(20);
            assertTrue(transmitted.get(0) == m);
        }

        @Test
        @DisplayName("a refused retransmit is tried again shortly, and not counted")
        void refusedIsRetriedSoon() {
            queue.trackDirect(message("A1"), origin(true, true));
            radioUp = false;
            advance(20);
            radioUp = true;
            advance(5);
            assertEquals(1, transmitted.size());
            assertEquals(1, queue.stats().retransmits());
        }

        @Test
        @DisplayName("past the window it gives up")
        void givesUp() {
            queue.configure(true, false, true, 20, 60);
            queue.trackDirect(message("A1"), origin(true, true));
            advance(60);
            assertEquals(0, queue.pendingCount());
            assertEquals(1, queue.stats().gaveUp());
        }
    }

    @Nested
    @DisplayName("receipts from the mesh")
    class Receipts {

        @Test
        @DisplayName("a read receipt ends the retries and reaches the sender as a displayed marker")
        void readEndsIt() {
            queue.trackDirect(message("A1"), origin(true, true));
            assertTrue(queue.onReceipt(receipt(GeoChatReceipt.Kind.READ, "A1")));
            advance(3600);
            assertEquals(0, transmitted.size());

            // Delivered first, then displayed: a client that missed the delivered receipt still gets both.
            assertEquals(2, toXmpp.size());
            Message delivered = (Message) toXmpp.get(0);
            Message displayed = (Message) toXmpp.get(1);
            assertNotNull(delivered.getChildElement("received", XmppReceipts.NS_RECEIPTS));
            assertNotNull(displayed.getChildElement("displayed", XmppReceipts.NS_MARKERS));
            assertEquals("xmpp-1", displayed.getChildElement("displayed", XmppReceipts.NS_MARKERS).attributeValue("id"));
            assertEquals(OPERATOR, displayed.getFrom());
            assertEquals(USER.asBareJID(), displayed.getTo());
        }

        @Test
        @DisplayName("a delivered receipt is passed on once and slows the retries to the longest interval")
        void deliveredSlowsDown() {
            queue.trackDirect(message("A1"), origin(true, false));
            queue.onReceipt(receipt(GeoChatReceipt.Kind.DELIVERED, "A1"));
            queue.onReceipt(receipt(GeoChatReceipt.Kind.DELIVERED, "A1"));
            assertEquals(1, toXmpp.size());

            advance(299);
            assertEquals(0, transmitted.size(), "a delivered message must not be resent at the fast rate");
            advance(1);
            assertEquals(1, transmitted.size(), "still resent, to recover a read receipt lost on the air");
        }

        @Test
        @DisplayName("a client that asked for no acknowledgement is sent none")
        void nothingUnasked() {
            queue.trackDirect(message("A1"), origin(false, false));
            queue.onReceipt(receipt(GeoChatReceipt.Kind.READ, "A1"));
            assertEquals(0, toXmpp.size());
        }

        @Test
        @DisplayName("a receipt for someone else's message is not ours")
        void foreignReceipt() {
            assertFalse(queue.onReceipt(receipt(GeoChatReceipt.Kind.READ, "NOT-OURS")));
        }
    }

    @Nested
    @DisplayName("what is tracked")
    class Scope {

        @Test
        @DisplayName("room messages only when room retries are on")
        void roomsAreOptIn() {
            queue.trackRoom(message("R1"));
            assertEquals(0, queue.pendingCount());

            queue.configure(true, true, true, 20, 1800);
            queue.trackRoom(message("R2"));
            advance(20);
            assertEquals(1, transmitted.size());
        }

        @Test
        @DisplayName("with retries off, a message is still tracked for its receipts but never resent")
        void receiptsWithoutRetries() {
            queue.configure(false, false, true, 20, 1800);
            queue.trackDirect(message("A1"), origin(true, true));
            advance(600);
            assertEquals(0, transmitted.size());
            queue.onReceipt(receipt(GeoChatReceipt.Kind.READ, "A1"));
            assertEquals(2, toXmpp.size());
        }

        @Test
        @DisplayName("the queue is bounded")
        void bounded() {
            for (int i = 0; i < MeshRetryQueue.MAX_PENDING + 3; i++) {
                queue.trackDirect(message("M" + i), origin(true, true));
            }
            assertEquals(MeshRetryQueue.MAX_PENDING, queue.pendingCount());
        }
    }
}
