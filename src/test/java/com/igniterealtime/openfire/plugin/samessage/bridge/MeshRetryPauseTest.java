package com.igniterealtime.openfire.plugin.samessage.bridge;

import com.igniterealtime.openfire.plugin.samessage.cot.GeoChatMessage;
import org.junit.jupiter.api.Test;
import org.xmpp.packet.JID;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Retransmits wait for a recipient who has gone off the air instead of spending the window on an
 * empty channel, and go again as soon as they are back.
 */
class MeshRetryPauseTest {

    private static final JID USER = new JID("alice@example.org/phone");
    private static final JID OPERATOR = new JID("blazer@mesh.example.org");

    private long now = 1_000_000L;
    private final Set<String> onAir = new HashSet<>(Set.of("ANDROID-1"));
    private final List<String> transmitted = new ArrayList<>();
    private final MeshRetryQueue queue = new MeshRetryQueue(m -> transmitted.add(m.messageId), p -> { }, () -> now);

    MeshRetryPauseTest() {
        queue.configure(true, false, true, 20, 1800);
        queue.setOnAir(onAir::contains, 72);
    }

    private void send(String id) {
        GeoChatMessage m = new GeoChatMessage();
        m.messageId = id;
        m.chatroom = "BLAZER";
        m.text = "status?";
        queue.trackDirect(m, new MeshRetryQueue.Origin(USER, OPERATOR, "x-" + id, true, true), "ANDROID-1");
    }

    private void advance(long seconds) {
        now += seconds * 1000L;
        queue.tick();
    }

    @Test
    void nothingIsResentWhileTheRecipientIsAway() {
        send("m1");
        onAir.clear();
        advance(25);
        advance(60);
        assertTrue(transmitted.isEmpty());
    }

    @Test
    void timeAwayDoesNotSpendTheWindow() {
        send("m1");
        onAir.clear();
        for (int i = 0; i < 60; i++) advance(60);       // an hour away: twice the window
        assertEquals(1, queue.pendingCount(), "still waiting for them");

        onAir.add("ANDROID-1");
        queue.resume("ANDROID-1");
        advance(1);
        assertEquals(List.of("m1"), transmitted, "resent as soon as they are back");
    }

    @Test
    void aRecipientAwayPastTheHoldLimitIsGivenUpOn() {
        send("m1");
        onAir.clear();
        for (int i = 0; i < 73; i++) advance(3600);
        assertEquals(0, queue.pendingCount());
        assertEquals(1, queue.stats().gaveUp());
    }

    @Test
    void forgettingTheRecipientDropsTheirRetries() {
        send("m1");
        queue.forget("ANDROID-1");
        assertEquals(0, queue.pendingCount());
    }

    @Test
    void withoutARecipientUidNothingPauses() {
        GeoChatMessage m = new GeoChatMessage();
        m.messageId = "room";
        m.chatroom = "All Chat Rooms";
        queue.trackDirect(m, new MeshRetryQueue.Origin(USER, OPERATOR, "x", true, true));
        onAir.clear();
        advance(25);
        assertEquals(List.of("room"), transmitted);
    }
}
