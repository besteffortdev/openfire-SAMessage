package com.igniterealtime.openfire.plugin.samessage.bridge;

import com.igniterealtime.openfire.plugin.samessage.mesh.ContactStore;
import com.igniterealtime.openfire.plugin.samessage.mesh.KnownContact;
import com.igniterealtime.openfire.plugin.samessage.mesh.MeshContact;
import org.junit.jupiter.api.Test;
import org.xmpp.packet.JID;
import org.xmpp.packet.Message;
import org.xmpp.packet.Packet;
import org.xmpp.packet.PacketError;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Messages to an operator who is off the air wait for their return and then go out in the order they
 * were written; one that waits too long, or whose operator is forgotten, goes back to its sender.
 */
class HeldMessagesTest {

    private static final long HOUR = 60 * 60 * 1000L;
    private static final JID USER = new JID("alice@example.org/phone");
    private static final JID OPERATOR = new JID("blazer@mesh.example.org");

    private final AtomicLong now = new AtomicLong(1_000_000L);
    private final List<Packet> toXmpp = new ArrayList<>();
    private final Map<String, MeshContact> onAir = new HashMap<>();
    private final List<String> sent = new ArrayList<>();
    private final Deque<HeldMessages.Result> results = new ArrayDeque<>();
    private final MemoryStore store = new MemoryStore();
    private final HeldMessages held = new HeldMessages(toXmpp::add, now::get);

    HeldMessagesTest() {
        held.load(store);
        held.wire(onAir::get, (recipient, stanza) -> {
            HeldMessages.Result r = results.isEmpty() ? HeldMessages.Result.SENT : results.poll();
            if (r == HeldMessages.Result.SENT) sent.add(recipient.uid + ":" + stanza.getBody());
            return r;
        }, null, 200);
    }

    private static Message chat(String body) {
        Message m = new Message();
        m.setType(Message.Type.chat);
        m.setFrom(USER);
        m.setTo(OPERATOR);
        m.setID("id-" + body);
        m.setBody(body);
        return m;
    }

    private void back(String uid) {
        onAir.put(uid, new MeshContact(uid));
    }

    @Test
    void nothingGoesWhileTheOperatorIsAway() {
        assertEquals(HeldMessages.Outcome.HELD, held.hold("ANDROID-1", chat("one")));
        held.release();
        assertTrue(sent.isEmpty());
        assertTrue(held.hasHeld("ANDROID-1"));
    }

    @Test
    void theyGoInOrderOnceTheOperatorIsBack() {
        held.hold("ANDROID-1", chat("one"));
        held.hold("ANDROID-1", chat("two"));
        held.hold("ANDROID-1", chat("three"));
        back("ANDROID-1");
        held.release();
        assertEquals(List.of("ANDROID-1:one", "ANDROID-1:two", "ANDROID-1:three"), sent);
        assertFalse(held.hasHeld("ANDROID-1"));
        assertEquals(3, held.stats().released());
        assertTrue(store.rows.isEmpty(), "sent messages leave the database");
    }

    @Test
    void aRefusalStopsTheQueueSoNothingOvertakes() {
        held.hold("ANDROID-1", chat("one"));
        held.hold("ANDROID-1", chat("two"));
        back("ANDROID-1");
        results.add(HeldMessages.Result.RETRY_LATER);
        held.release();
        assertTrue(sent.isEmpty());
        held.release();
        assertEquals(List.of("ANDROID-1:one", "ANDROID-1:two"), sent);
    }

    @Test
    void aSettlingBeaconHoldsOnlyThatOperatorsQueue() {
        held.hold("ANDROID-1", chat("one"));
        held.hold("ANDROID-2", chat("two"));
        back("ANDROID-1");
        back("ANDROID-2");
        results.add(HeldMessages.Result.WAIT);
        held.release();
        assertEquals(List.of("ANDROID-2:two"), sent, "the other operator need not wait");
        held.release();
        assertEquals(List.of("ANDROID-2:two", "ANDROID-1:one"), sent);
    }

    @Test
    void oneOperatorsQueueIsCapped() {
        for (int i = 0; i < HeldMessages.MAX_PER_CONTACT; i++) {
            assertEquals(HeldMessages.Outcome.HELD, held.hold("ANDROID-1", chat("m" + i)));
        }
        assertEquals(HeldMessages.Outcome.FULL, held.hold("ANDROID-1", chat("one too many")));
        assertEquals(HeldMessages.Outcome.HELD, held.hold("ANDROID-2", chat("someone else")));
    }

    @Test
    void aMessageThatWaitedTooLongGoesBackWithAnError() {
        held.configure(72);
        held.hold("ANDROID-1", chat("stale"));
        now.addAndGet(71 * HOUR);
        held.hold("ANDROID-1", chat("fresh"));
        now.addAndGet(2 * HOUR);

        held.expire();

        assertEquals(1, toXmpp.size());
        Message returned = (Message) toXmpp.get(0);
        assertEquals(Message.Type.error, returned.getType());
        assertEquals(USER, returned.getTo());
        assertEquals("stale", returned.getBody());
        assertEquals(PacketError.Condition.recipient_unavailable, returned.getError().getCondition());
        assertTrue(returned.getError().getText().contains("72 hours"));
        assertEquals(1, held.count("ANDROID-1"));
    }

    @Test
    void zeroHoursWaitsAsLongAsTheOperatorIsKnown() {
        held.configure(0);
        held.hold("ANDROID-1", chat("patient"));
        now.addAndGet(10_000 * HOUR);
        held.expire();
        assertTrue(toXmpp.isEmpty());
    }

    @Test
    void forgettingTheOperatorReturnsTheirMessages() {
        held.hold("ANDROID-1", chat("one"));
        held.hold("ANDROID-1", chat("two"));
        held.hold("ANDROID-2", chat("other"));
        assertEquals(2, held.returnAll("ANDROID-1", "not delivered: forgotten"));
        assertEquals(2, toXmpp.size());
        assertEquals(1, held.total());
    }

    @Test
    void heldMessagesSurviveARestartInOrder() {
        held.hold("ANDROID-1", chat("one"));
        now.incrementAndGet();
        held.hold("ANDROID-1", chat("two"));

        HeldMessages restarted = new HeldMessages(toXmpp::add, now::get);
        restarted.load(store);
        List<String> out = new ArrayList<>();
        restarted.wire(onAir::get, (recipient, stanza) -> {
            out.add(stanza.getBody() + "/" + stanza.getID());
            return HeldMessages.Result.SENT;
        }, null, 0);
        back("ANDROID-1");
        restarted.release();
        assertEquals(List.of("one/id-one", "two/id-two"), out, "the stanza, id included, is kept whole");
    }

    /** A store kept in a list, in insertion order, as the database would return it. */
    static final class MemoryStore implements ContactStore {
        final List<HeldRow> rows = new ArrayList<>();

        @Override
        public List<KnownContact> loadContacts() {
            return List.of();
        }

        @Override
        public void saveContact(KnownContact contact) {
        }

        @Override
        public void deleteContact(String uid) {
        }

        @Override
        public List<HeldRow> loadHeld() {
            return new ArrayList<>(rows);
        }

        @Override
        public void saveHeld(HeldRow row) {
            rows.add(row);
        }

        @Override
        public void deleteHeld(String id) {
            rows.removeIf(r -> r.id().equals(id));
        }
    }
}
