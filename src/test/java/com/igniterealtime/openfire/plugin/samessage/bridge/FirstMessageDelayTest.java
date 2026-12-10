package com.igniterealtime.openfire.plugin.samessage.bridge;

import com.igniterealtime.openfire.plugin.samessage.cot.GeoChatMessage;
import com.igniterealtime.openfire.plugin.samessage.cot.TakFrame;
import com.igniterealtime.openfire.plugin.samessage.mesh.MeshContact;
import com.igniterealtime.openfire.plugin.samessage.mesh.MeshContactRegistry;
import com.igniterealtime.openfire.plugin.samessage.net.MulticastTransport;
import com.igniterealtime.openfire.plugin.samessage.net.ProtocolNegotiator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.xmpp.packet.JID;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A user's first private message waits behind the beacon that announces them: WinTAK received a
 * message sent right after the beacon but did not notify the operator of it.
 */
class FirstMessageDelayTest {

    private static final JID USER = new JID("demo-user@demo-xmpp.example.net");
    private static final long DELAY_MILLIS = 150;

    /** One entry per transmission, in order, with when it left. */
    private record Sent(MulticastTransport.Channel channel, String text, long atMillis) {
    }

    private static final class RecordingTransport extends MulticastTransport {
        final List<Sent> sent = new ArrayList<>();
        CountDownLatch chats = new CountDownLatch(0);

        RecordingTransport() {
            super(null);
        }

        @Override
        public synchronized boolean send(Channel channel, byte[] payload) {
            String text = null;
            if (channel == Channel.CHAT) {
                try {
                    text = GeoChatMessage.parse(TakFrame.decode(payload).event()).text;
                } catch (Exception e) {
                    throw new AssertionError(e);
                }
            }
            sent.add(new Sent(channel, text, System.currentTimeMillis()));
            if (channel == Channel.CHAT) chats.countDown();
            return true;
        }

        @Override
        public boolean isRunning() {
            return true;
        }

        synchronized List<Sent> snapshot() {
            return List.copyOf(sent);
        }
    }

    private static final class SwitchedOnBeacon extends MeshContactBeacon {
        SwitchedOnBeacon(MulticastTransport transport, ProtocolNegotiator negotiator, GeoChatEgress egress) {
            super(transport, negotiator, egress, new LoopGuard("OPENFIRE", "Openfire-SAMessage"));
            configure("White", "Team Member", 180, 900, "Openfire-SAMessage");
        }

        @Override
        public boolean isEnabled() {
            return true;
        }

        @Override
        public boolean roomsEnabled() {
            return false;
        }
    }

    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    private final RecordingTransport transport = new RecordingTransport();
    private final MeshContact operator = operator();
    private final DirectMessageBridge bridge = bridge();

    private static MeshContact operator() {
        MeshContact c = new MeshContact("S-1-5-21-3930077077-2944213393-2779434791-500");
        c.callsign = "BLAZER";
        return c;
    }

    private DirectMessageBridge bridge() {
        ProtocolNegotiator negotiator = new ProtocolNegotiator("OURS");
        LoopGuard loopGuard = new LoopGuard("OPENFIRE", "Openfire-SAMessage");
        GeoChatEgress egress = new GeoChatEgress(null, null, transport, negotiator, loopGuard, 600);
        MeshContactBeacon beacon = new SwitchedOnBeacon(transport, negotiator, egress);
        DirectMessageBridge b = new DirectMessageBridge(new MeshContactRegistry(), egress, null, null, beacon);
        b.setFirstMessageDelay(scheduler, DELAY_MILLIS);
        return b;
    }

    @AfterEach
    void stop() {
        scheduler.shutdownNow();
    }

    @Test
    void firstMessageWaitsBehindTheBeacon() throws Exception {
        transport.chats = new CountDownLatch(1);

        assertTrue(bridge.sendDirect(USER, operator, "first"), "a held message counts as sent");
        List<Sent> rightAway = transport.snapshot();
        assertEquals(1, rightAway.size(), "only the beacon leaves at once");
        assertEquals(MulticastTransport.Channel.SA, rightAway.get(0).channel());

        assertTrue(transport.chats.await(5, TimeUnit.SECONDS));
        List<Sent> all = transport.snapshot();
        assertEquals("first", all.get(1).text());
        long gap = all.get(1).atMillis() - all.get(0).atMillis();
        assertTrue(gap >= DELAY_MILLIS - 20, "sent " + gap + " ms after the beacon");
    }

    @Test
    void messagesDuringTheHoldKeepTheirOrder() throws Exception {
        transport.chats = new CountDownLatch(3);

        bridge.sendDirect(USER, operator, "one");
        bridge.sendDirect(USER, operator, "two");
        bridge.sendDirect(USER, operator, "three");
        assertEquals(1, transport.snapshot().size(), "nothing overtakes the held first message");

        assertTrue(transport.chats.await(5, TimeUnit.SECONDS));
        List<String> chats = transport.snapshot().stream()
            .filter(s -> s.channel() == MulticastTransport.Channel.CHAT).map(Sent::text).toList();
        assertEquals(List.of("one", "two", "three"), chats);
    }

    @RepeatedTest(5)
    void aBurstDuringTheHoldKeepsItsOrder() throws Exception {
        // Separate timers per message once let a later one fire a fraction of a millisecond early.
        List<String> burst = IntStream.range(0, 40).mapToObj(i -> "m" + i).toList();
        transport.chats = new CountDownLatch(burst.size());

        for (String text : burst) {
            bridge.sendDirect(USER, operator, text);
            Thread.sleep(0, 300_000);
        }

        assertTrue(transport.chats.await(5, TimeUnit.SECONDS));
        List<String> chats = transport.snapshot().stream()
            .filter(s -> s.channel() == MulticastTransport.Channel.CHAT).map(Sent::text).toList();
        assertEquals(burst, chats);
    }

    @Test
    void aRestartSendsWhatTheStoppedSchedulerHeld() {
        bridge.sendDirect(USER, operator, "held");
        scheduler.shutdownNow();                            // its drain never runs

        ScheduledExecutorService restarted = Executors.newSingleThreadScheduledExecutor();
        try {
            bridge.setFirstMessageDelay(restarted, DELAY_MILLIS);
        } finally {
            restarted.shutdownNow();
        }
        List<String> chats = transport.snapshot().stream()
            .filter(s -> s.channel() == MulticastTransport.Channel.CHAT).map(Sent::text).toList();
        assertEquals(List.of("held"), chats, "sent on reconfiguration, not held forever");

        int before = transport.snapshot().size();
        bridge.sendDirect(USER, operator, "next");
        assertEquals(before + 1, transport.snapshot().size(), "the user is no longer held");
    }

    @Test
    void anAnnouncedUserIsNotHeld() throws Exception {
        transport.chats = new CountDownLatch(1);
        bridge.sendDirect(USER, operator, "first");
        assertTrue(transport.chats.await(5, TimeUnit.SECONDS));
        Thread.sleep(DELAY_MILLIS);                         // the hold has passed

        int before = transport.snapshot().size();
        bridge.sendDirect(USER, operator, "later");
        List<Sent> after = transport.snapshot();
        assertEquals(before + 1, after.size(), "sent at once, with no new beacon");
        assertEquals("later", after.get(after.size() - 1).text());
    }

    @Test
    void zeroDelaySendsAtOnce() {
        bridge.setFirstMessageDelay(scheduler, 0);
        bridge.sendDirect(USER, operator, "first");

        List<Sent> sent = transport.snapshot();
        assertEquals(2, sent.size());
        assertEquals(MulticastTransport.Channel.SA, sent.get(0).channel());
        assertEquals("first", sent.get(1).text());
    }
}
