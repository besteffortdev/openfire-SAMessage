package com.igniterealtime.openfire.plugin.samessage.net;

import com.igniterealtime.openfire.plugin.samessage.cot.CotXml;
import com.igniterealtime.openfire.plugin.samessage.cot.TakFrame;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.IntSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Exercises the real accept and read path over loopback TCP. */
class UnicastCotServerTest {

    private static final String LOOPBACK = "127.0.0.1";

    private UnicastCotServer server;

    @AfterEach
    void tearDown() {
        if (server != null) server.stop();
    }

    @Test
    @DisplayName("hands a frame from a direct connection to the listener")
    void deliversAFrame() throws Exception {
        CountDownLatch received = new CountDownLatch(1);
        server = new UnicastCotServer((channel, frame, source) -> received.countDown());
        int port = startOrSkip(server);

        try (Socket client = new Socket(LOOPBACK, port)) {
            OutputStream out = client.getOutputStream();
            // XML, because a bare XML document is self-delimiting on a stream that stays open.
            out.write(TakFrame.encodeXml(CotXml.parse("""
                <event version="2.0" uid="ANDROID-TEST" type="a-f-G-U-C" how="h-e"
                       time="2026-03-15T15:30:00.000Z" start="2026-03-15T15:30:00.000Z"
                       stale="2026-03-15T15:30:45.000Z">
                  <point lat="12.5" lon="91.5" hae="100" ce="10" le="10"/>
                  <detail/>
                </event>
                """)));
            out.flush();

            assertTrue(received.await(5, TimeUnit.SECONDS), "no frame reached the listener within 5s");
        }
        assertEquals(1, server.stats().received());
    }

    @Test
    @DisplayName("closes open connections on stop instead of leaving them to the idle timeout")
    void stopClosesOpenConnections() throws Exception {
        // Left open, a connection could still hand one more frame to the listener after the bridge
        // was switched off, and its thread would outlive the plugin for up to two minutes.
        server = new UnicastCotServer((channel, frame, source) -> { });
        int port = startOrSkip(server);

        try (Socket client = new Socket(LOOPBACK, port)) {
            client.setSoTimeout(5_000);
            awaitValue(1, () -> server.stats().openConnections());

            server.stop();

            assertClosedByPeer(client.getInputStream());
            awaitValue(0, () -> server.stats().openConnections());
        }
    }

    @Test
    @DisplayName("refuses one host more than its share of the connection slots")
    void capsConnectionsPerSource() throws Exception {
        // Without a per-source cap one host could hold all 32 slots and every operator's reply
        // was refused.
        server = new UnicastCotServer((channel, frame, source) -> { });
        int port = startOrSkip(server);

        Socket[] held = new Socket[UnicastCotServer.MAX_CONNECTIONS_PER_SOURCE];
        try {
            for (int i = 0; i < held.length; i++) held[i] = new Socket(LOOPBACK, port);
            awaitValue(held.length, () -> server.stats().openConnections());

            try (Socket oneTooMany = new Socket(LOOPBACK, port)) {
                oneTooMany.setSoTimeout(5_000);
                assertClosedByPeer(oneTooMany.getInputStream());
            }
            assertEquals(held.length, server.stats().openConnections());
            assertTrue(server.stats().refused() >= 1);
        } finally {
            for (Socket s : held) if (s != null) s.close();
        }
    }

    @Test
    @DisplayName("closes a connection that drips a frame slower than the frame deadline")
    void enforcesFrameDeadline() throws Exception {
        // The idle timeout restarts on every byte, so a byte at a time held a connection forever.
        server = new UnicastCotServer((channel, frame, source) -> { }, 500);
        int port = startOrSkip(server);

        try (Socket client = new Socket(LOOPBACK, port)) {
            client.setSoTimeout(5_000);
            OutputStream out = client.getOutputStream();
            long giveUp = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            try {
                // Never finishes the document; each byte arrives well inside the idle timeout.
                while (System.nanoTime() < giveUp) {
                    out.write('<');
                    out.flush();
                    Thread.sleep(100);
                    if (server.stats().connections() > 0 && server.stats().openConnections() == 0) break;
                }
            } catch (SocketException closed) {
                // The server hung up mid-drip, which is the point.
            }
            awaitValue(0, () -> server.stats().openConnections());
        }
    }

    @Test
    @DisplayName("lets a connection sit quiet between frames past the frame deadline")
    void deadlineDoesNotApplyBetweenFrames() throws Exception {
        // ATAK leaves its connection open after sending, so silence between frames is normal and
        // only the idle timeout governs it.
        CountDownLatch received = new CountDownLatch(2);
        server = new UnicastCotServer((channel, frame, source) -> received.countDown(), 300);
        int port = startOrSkip(server);

        try (Socket client = new Socket(LOOPBACK, port)) {
            OutputStream out = client.getOutputStream();
            out.write(TakFrame.encodeXml(beacon()));
            out.flush();
            Thread.sleep(1_000);
            out.write(TakFrame.encodeXml(beacon()));
            out.flush();

            assertTrue(received.await(5, TimeUnit.SECONDS), "the second frame after a quiet gap was lost");
        }
    }

    private static com.igniterealtime.openfire.plugin.samessage.cot.CotEvent beacon() throws Exception {
        return CotXml.parse("""
            <event version="2.0" uid="ANDROID-TEST" type="a-f-G-U-C" how="h-e"
                   time="2026-03-15T15:30:00.000Z" start="2026-03-15T15:30:00.000Z"
                   stale="2026-03-15T15:30:45.000Z">
              <point lat="12.5" lon="91.5" hae="100" ce="10" le="10"/>
              <detail/>
            </event>
            """);
    }

    /** End of stream or a reset both mean the server let go; a read timeout means it did not. */
    private static void assertClosedByPeer(InputStream in) throws IOException {
        try {
            assertEquals(-1, in.read(), "the server sent data instead of closing");
        } catch (SocketTimeoutException e) {
            fail("the server kept the connection open after stop()");
        } catch (SocketException reset) {
            // Closed with unread data in flight; still closed.
        }
    }

    private static void awaitValue(int expected, IntSupplier actual) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (actual.getAsInt() != expected && System.nanoTime() < deadline) Thread.sleep(10);
        assertEquals(expected, actual.getAsInt());
    }

    /** Starts on a free loopback port, or skips the test when this machine cannot bind one. */
    private static int startOrSkip(UnicastCotServer server) {
        try {
            int port;
            try (ServerSocket probe = new ServerSocket(0)) {
                port = probe.getLocalPort();
            }
            server.start(LOOPBACK, port);
            return port;
        } catch (IOException e) {
            assumeTrue(false, "loopback TCP unavailable in this environment: " + e.getMessage());
            return -1;
        }
    }
}
