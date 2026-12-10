package com.igniterealtime.openfire.plugin.samessage.net;

import com.igniterealtime.openfire.plugin.samessage.cot.CotXml;
import com.igniterealtime.openfire.plugin.samessage.cot.TakFrame;
import com.igniterealtime.openfire.plugin.samessage.cot.TakMessage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The real socket path, join, send, receive and decode, over loopback multicast. Socket tests skip
 * where the build environment has no multicast; the interface-resolution tests always run.
 */
class MulticastTransportTest {

    /** Administratively scoped groups on high ports, so a test run cannot disturb real ATAK traffic. */
    private static final InetSocketAddress TEST_SA = new InetSocketAddress("239.255.42.99", 46969);
    private static final InetSocketAddress TEST_CHAT = new InetSocketAddress("239.255.42.100", 47012);

    /** Enough that an unsynchronized endpoint list fails on every run, as it did against 0.3.0. */
    private static final int READERS = 4;
    private static final int RESTARTS = 2_000;

    private MulticastTransport transport;

    @AfterEach
    void tearDown() {
        if (transport != null && transport.isRunning()) transport.stop();
    }

    @Test
    @DisplayName("delivers a protobuf frame end to end over the wire")
    void roundTripsOverLoopback() throws Exception {
        CountDownLatch received = new CountDownLatch(1);
        AtomicReference<TakFrame.Decoded> got = new AtomicReference<>();
        AtomicReference<MulticastTransport.Channel> gotChannel = new AtomicReference<>();

        transport = new MulticastTransport((channel, frame, source) -> {
            gotChannel.set(channel);
            got.set(frame);
            received.countDown();
        });
        startOrSkip(transport, true);

        var event = CotXml.parse("""
            <event version="2.0" uid="ANDROID-TEST" type="a-f-G-U-C" how="h-e"
                   time="2026-03-15T15:30:00.000Z" start="2026-03-15T15:30:00.000Z"
                   stale="2026-03-15T15:30:45.000Z">
              <point lat="12.5" lon="91.5" hae="100" ce="10" le="10"/>
              <detail><contact callsign="TESTNODE"/><__group name="Cyan" role="Team Member"/></detail>
            </event>
            """);

        assertTrue(transport.send(MulticastTransport.Channel.SA,
            TakFrame.encodeMesh(TakMessage.of(event))));
        assertTrue(received.await(5, TimeUnit.SECONDS), "no datagram arrived within 5s");

        assertEquals(MulticastTransport.Channel.SA, gotChannel.get());
        assertEquals(TakFrame.VERSION_PROTOBUF, got.get().version());
        assertEquals("ANDROID-TEST", got.get().event().uid);
        assertEquals("TESTNODE", got.get().event().detail.element("contact").attributeValue("callsign"));
        assertEquals("Cyan", got.get().event().detail.element("__group").attributeValue("name"));

        assertEquals(1, transport.stats(MulticastTransport.Channel.SA).sent());
        assertTrue(transport.stats(MulticastTransport.Channel.SA).received() >= 1);
    }

    @Test
    @DisplayName("keeps the SA and chat groups separate")
    void keepsChannelsSeparate() throws Exception {
        CountDownLatch received = new CountDownLatch(1);
        AtomicReference<MulticastTransport.Channel> gotChannel = new AtomicReference<>();

        transport = new MulticastTransport((channel, frame, source) -> {
            gotChannel.set(channel);
            received.countDown();
        });
        startOrSkip(transport, true);

        transport.send(MulticastTransport.Channel.CHAT, CotXml.toBytes(CotXml.parse("""
            <event version="2.0" uid="GeoChat.A.All Chat Rooms.0001" type="b-t-f" how="h-g-i-g-o"
                   time="2026-04-10T13:41:23.000Z" start="2026-04-10T13:41:23.000Z"
                   stale="2026-04-11T13:41:23.000Z">
              <point lat="0" lon="0" hae="9999999" ce="9999999" le="9999999"/>
              <detail/>
            </event>
            """)));

        assertTrue(received.await(5, TimeUnit.SECONDS), "no datagram arrived within 5s");
        assertEquals(MulticastTransport.Channel.CHAT, gotChannel.get(),
            "chat traffic must not be reported as SA — contact tracking keys off that distinction");
    }

    @Test
    @DisplayName("counts an undecodable datagram instead of killing the receive thread")
    void survivesGarbage() throws Exception {
        CountDownLatch received = new CountDownLatch(1);
        transport = new MulticastTransport((channel, frame, source) -> received.countDown());
        startOrSkip(transport, true);

        // Unrelated traffic on a shared group is normal, not exceptional.
        transport.send(MulticastTransport.Channel.SA, new byte[] {0x00, 0x01, 0x02, 0x03});
        // ...and a valid frame afterwards must still get through.
        transport.send(MulticastTransport.Channel.SA, TakFrame.encodeMesh(TakMessage.of(
            new com.igniterealtime.openfire.plugin.samessage.cot.TakControl(1, 1, "PEER"))));

        assertTrue(received.await(5, TimeUnit.SECONDS), "receive thread stopped after bad input");
        assertTrue(transport.stats(MulticastTransport.Channel.SA).decodeFailures() >= 1);
    }

    @Test
    @DisplayName("survives a stack overflow in the listener, as Openfire's MUC once caused")
    void survivesListenerStackOverflow() throws Exception {
        // 2026-12-10: Openfire's MUC recursed without end under the listener; the error ended the SA
        // receive thread, and every contact on the group vanished until the plugin was reloaded.
        CountDownLatch second = new CountDownLatch(1);
        AtomicBoolean first = new AtomicBoolean(true);
        transport = new MulticastTransport((channel, frame, source) -> {
            if (first.getAndSet(false)) throw new StackOverflowError("simulated MUC recursion");
            second.countDown();
        });
        startOrSkip(transport, true);

        byte[] frame = TakFrame.encodeMesh(TakMessage.of(
            new com.igniterealtime.openfire.plugin.samessage.cot.TakControl(1, 1, "PEER")));
        transport.send(MulticastTransport.Channel.SA, frame);
        transport.send(MulticastTransport.Channel.SA, frame);

        assertTrue(second.await(5, TimeUnit.SECONDS), "the receive thread died with the listener");
    }

    @Test
    @DisplayName("survives a datagram nested deep enough to overflow the stack")
    void survivesDeepNesting() throws Exception {
        // The 0.3.2 attack, end to end: this one datagram killed the chat receive thread for good,
        // and every later message on the group was silently ignored.
        CountDownLatch received = new CountDownLatch(1);
        transport = new MulticastTransport((channel, frame, source) -> received.countDown());
        startOrSkip(transport, true);

        String bomb = "<event version='2.0' uid='x' type='b-t-f'><detail>"
            + "<a>".repeat(9_000) + "</a>".repeat(9_000) + "</detail></event>";
        assertTrue(transport.send(MulticastTransport.Channel.CHAT, bomb.getBytes(StandardCharsets.UTF_8)));
        transport.send(MulticastTransport.Channel.CHAT, TakFrame.encodeMesh(TakMessage.of(
            new com.igniterealtime.openfire.plugin.samessage.cot.TakControl(1, 1, "PEER"))));

        assertTrue(received.await(5, TimeUnit.SECONDS), "the receive thread died on the nested datagram");
        assertTrue(transport.stats(MulticastTransport.Channel.CHAT).decodeFailures() >= 1);
    }

    @Test
    @DisplayName("lets other threads send and read stats while a settings save restarts it")
    void survivesRestartUnderLoad() throws Exception {
        // Every settings save stops and restarts the transport, while room egress, the contact
        // beacon and the admin page keep calling send() and stats() from their own threads.
        transport = new MulticastTransport((channel, frame, source) -> { });
        startOrSkip(transport, false);

        AtomicReference<Throwable> failure = new AtomicReference<>();
        AtomicBoolean done = new AtomicBoolean();
        Runnable reader = () -> {
            byte[] payload = {1, 2, 3};
            while (!done.get() && failure.get() == null) {
                try {
                    transport.send(MulticastTransport.Channel.CHAT, payload);
                    transport.stats(MulticastTransport.Channel.SA);
                } catch (Throwable t) {
                    failure.compareAndSet(null, t);
                }
            }
        };
        Thread[] readers = new Thread[READERS];
        for (int i = 0; i < readers.length; i++) (readers[i] = new Thread(reader)).start();
        try {
            for (int i = 0; i < RESTARTS && failure.get() == null; i++) {
                transport.stop();
                transport.start("", TEST_SA, TEST_CHAT, 1, false);
            }
        } finally {
            done.set(true);
            for (Thread t : readers) t.join(5_000);
        }

        assertNull(failure.get(), () -> "a reader failed during a restart: " + failure.get());
    }

    @Test
    @DisplayName("reports sends made before start rather than throwing")
    void sendBeforeStartIsRejected() {
        transport = new MulticastTransport((channel, frame, source) -> { });

        assertEquals(false, transport.send(MulticastTransport.Channel.SA, new byte[] {1, 2, 3}));
    }

    @Test
    @DisplayName("fails loudly when the configured interface does not exist")
    void unknownInterfaceIsAnError() {
        // Silently falling back to the default NIC would leave the bridge listening on the wrong
        // network and looking healthy — the exact failure that is hardest to diagnose later.
        SocketException e = assertThrows(SocketException.class,
            () -> MulticastTransport.resolveInterface("definitely-not-an-interface"));

        assertTrue(e.getMessage().contains("no network interface matches"), e.getMessage());
    }

    @Test
    @DisplayName("treats an empty interface spec as 'let the OS choose'")
    void emptyInterfaceIsAllowed() throws Exception {
        org.junit.jupiter.api.Assertions.assertNull(MulticastTransport.resolveInterface(""));
        org.junit.jupiter.api.Assertions.assertNull(MulticastTransport.resolveInterface(null));
    }

    @Test
    @DisplayName("lists multicast-capable interfaces for the admin page")
    void listsInterfaces() {
        assertNotNull(MulticastTransport.available());
    }

    /** Starts the transport, or skips the test when this machine cannot do loopback multicast. */
    private static void startOrSkip(MulticastTransport transport, boolean loopback) {
        try {
            transport.start("", TEST_SA, TEST_CHAT, 1, loopback);
        } catch (IOException e) {
            assumeTrue(false, "multicast unavailable in this environment: " + e.getMessage());
        }
    }
}
