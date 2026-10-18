package com.igniterealtime.openfire.plugin.samessage.net;

import com.igniterealtime.openfire.plugin.samessage.cot.CotEvent;
import com.igniterealtime.openfire.plugin.samessage.cot.CotParseException;
import com.igniterealtime.openfire.plugin.samessage.cot.TakFrame;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.util.Enumeration;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Accepts CoT delivered directly to this host over TCP, which is how an ATAK client answers a
 * one-to-one message on a mesh.
 *
 * <h2>Why this exists at all</h2>
 * The two directions of a private chat do not use the same transport, and that asymmetry is not
 * obvious until you watch it fail. A message <em>to</em> an operator goes out on the GeoChat
 * multicast group addressed with {@code marti/dest}, and their client displays it. Their reply does
 * not come back the same way: ATAK looks the correspondent up in its contact list, reads the
 * {@code endpoint} their situational-awareness beacon advertised, and opens a TCP connection
 * straight to it. With nothing listening, the kernel answers every SYN with a RST and the operator
 * sees a message that appears to send and is never delivered.
 *
 * <p>So the endpoint {@link com.igniterealtime.openfire.plugin.samessage.bridge.MeshContactBeacon}
 * advertises has to be real, and this is what makes it real.</p>
 *
 * <h2>What it will accept</h2>
 * Both wire formats, told apart by their first byte, because which one a client uses over a direct
 * connection is a property of that client rather than of the negotiated mesh version — a peer that
 * broadcasts protobuf may still open a connection and send XML. {@link TakFrame#readStream} owns
 * that distinction; this class owns the socket.
 */
public class UnicastCotServer {

    private static final Logger Log = LoggerFactory.getLogger(UnicastCotServer.class);

    /**
     * ATAK's conventional peer-to-peer CoT port, and the one it will connect to unless an endpoint
     * says otherwise. Configurable, but changing it only works if the advertised endpoint changes
     * with it — which is why both come from the same property.
     */
    public static final int DEFAULT_PORT = 4242;

    /**
     * Concurrent connections accepted. A handful of operators replying at once is the real load;
     * the cap exists because this port is reachable by anything on the segment, and an unbounded
     * accept loop is a thread-exhaustion bug waiting for a bored peer with a for-loop.
     */
    private static final int MAX_CONNECTIONS = 32;

    /**
     * Concurrent connections accepted from any one address. Without it the global cap was a single
     * shared pool: one host opening 32 connections and trickling a byte into each held every slot,
     * and every operator's reply was refused. An ATAK client uses one connection at a time, so four
     * leaves room for a reconnect overlapping a connection the server has not yet reaped.
     */
    static final int MAX_CONNECTIONS_PER_SOURCE = 4;

    /**
     * How long a connection may sit idle before it is closed. ATAK opens a connection, sends, and
     * usually leaves it open; without a timeout a client that goes off the air silently holds a
     * thread until the plugin stops.
     */
    private static final int IDLE_TIMEOUT_MILLIS = 120_000;

    /**
     * How long one frame may take to arrive, from its first byte to its last. The idle timeout alone
     * could not end a slow drip: it restarts on every byte, so a byte a minute held a connection —
     * and its thread — forever. A real reply is a kilobyte or so, which even a slow radio link
     * delivers in a few seconds.
     */
    static final int FRAME_DEADLINE_MILLIS = 30_000;

    private final CotListener listener;
    private final int frameDeadlineMillis;

    private volatile ServerSocket server;
    private volatile Thread acceptor;
    private volatile boolean running;
    private volatile String advertisedEndpoint;

    /**
     * Accepted connections, so {@link #stop} can close them. Left to the idle timeout, each could
     * still hand a frame to the listener after the bridge was switched off.
     */
    private final Set<Socket> clients = ConcurrentHashMap.newKeySet();

    private final AtomicInteger open = new AtomicInteger();
    private final AtomicLong accepted = new AtomicLong();
    private final AtomicLong received = new AtomicLong();
    private final AtomicLong rejected = new AtomicLong();
    private final AtomicLong decodeFailures = new AtomicLong();

    public UnicastCotServer(CotListener listener) {
        this(listener, FRAME_DEADLINE_MILLIS);
    }

    /** With a shorter frame deadline, so a test can watch it fire without waiting half a minute. */
    UnicastCotServer(CotListener listener, int frameDeadlineMillis) {
        this.listener = listener;
        this.frameDeadlineMillis = frameDeadlineMillis;
    }

    /**
     * Binds and starts accepting.
     *
     * <p>Bound to the mesh interface's address rather than the wildcard, deliberately. This host is
     * multi-homed — that is the whole premise of the bridge — and a wildcard bind would expose a
     * CoT ingestion port on the management network as well, where nothing should be speaking TAK.
     *
     * @param interfaceSpec the same interface name or address the multicast transport uses; empty
     *                      falls back to the wildcard, with a warning, because a bridge that
     *                      cannot name its own interface cannot advertise a usable endpoint either
     * @throws IOException if the port cannot be bound, which the caller reports rather than
     *                     leaving an advertised endpoint that refuses connections
     */
    public synchronized void start(String interfaceSpec, int port) throws IOException {
        if (running) return;

        InetAddress bind = resolveAddress(interfaceSpec);
        if (bind == null) {
            Log.warn("no interface address resolved from '{}'; binding the unicast CoT port on all "
                + "interfaces, which exposes it beyond the mesh segment", interfaceSpec);
        }

        ServerSocket socket = new ServerSocket();
        try {
            socket.setReuseAddress(true);
            socket.bind(bind == null ? new InetSocketAddress(port) : new InetSocketAddress(bind, port));
        } catch (IOException e) {
            socket.close();
            throw new IOException("cannot bind the unicast CoT port "
                + (bind == null ? "*" : bind.getHostAddress()) + ":" + port + ": " + e.getMessage(), e);
        }

        server = socket;
        running = true;
        advertisedEndpoint = (bind == null ? localAddress() : bind.getHostAddress()) + ":" + port + ":tcp";

        acceptor = new Thread(this::acceptLoop, "samessage-unicast-accept");
        acceptor.setDaemon(true);
        acceptor.start();

        Log.info("SAMessage unicast CoT listener started on {} — operators' replies to one-to-one "
            + "messages arrive here", advertisedEndpoint);
    }

    /**
     * The {@code <contact endpoint>} value to advertise, or null when not running.
     *
     * <p>An operator's client copies this verbatim out of the beacon and connects to it, so it must
     * name an address reachable <em>from the mesh</em> — which is why it is derived from the bound
     * socket rather than from a configured hostname that may resolve differently over there.</p>
     */
    public String advertisedEndpoint() {
        return running ? advertisedEndpoint : null;
    }

    public boolean isRunning() {
        return running;
    }

    private void acceptLoop() {
        while (running) {
            Socket client;
            try {
                client = server.accept();
            } catch (IOException e) {
                if (!running || server.isClosed()) return;      // ordinary shutdown
                Log.warn("unicast CoT accept failed", e);
                continue;
            }

            if (open.get() >= MAX_CONNECTIONS) {
                rejected.incrementAndGet();
                Log.warn("refusing a CoT connection from {}: {} already open",
                    client.getInetAddress(), MAX_CONNECTIONS);
                closeQuietly(client);
                continue;
            }
            if (openFrom(client.getInetAddress()) >= MAX_CONNECTIONS_PER_SOURCE) {
                // Debug, not warn: this is the cap working as intended against one misbehaving
                // host, which can retry far faster than anyone should read a log. The refused
                // counter on the admin page is where it shows.
                rejected.incrementAndGet();
                Log.debug("refusing a CoT connection from {}: it already has {} open",
                    client.getInetAddress(), MAX_CONNECTIONS_PER_SOURCE);
                closeQuietly(client);
                continue;
            }

            clients.add(client);
            if (!running) {                                      // stop() swept before the add
                clients.remove(client);
                closeQuietly(client);
                return;
            }

            accepted.incrementAndGet();
            open.incrementAndGet();
            Thread worker = new Thread(() -> {
                try {
                    serve(client);
                } finally {
                    clients.remove(client);
                    open.decrementAndGet();
                }
            }, "samessage-unicast-" + client.getInetAddress().getHostAddress());
            worker.setDaemon(true);
            worker.start();
        }
    }

    /** Connections currently open from one address. The set is at most 32 long, so a scan is fine. */
    private int openFrom(InetAddress source) {
        int count = 0;
        for (Socket s : clients) {
            if (source.equals(s.getInetAddress())) count++;
        }
        return count;
    }

    /**
     * Reads frames from one connection until it ends, is idle too long, takes too long over one
     * frame, or sends nonsense.
     */
    private void serve(Socket client) {
        InetAddress source = client.getInetAddress();
        Log.debug("CoT connection from {}", source);
        try (Socket socket = client) {
            socket.setTcpNoDelay(true);
            FrameDeadline deadline = new FrameDeadline(socket);
            InputStream in = new BufferedInputStream(deadline);

            while (running) {
                // Between frames the connection may sit quiet for the idle timeout: ATAK leaves it
                // open after sending. The deadline starts with the first byte of the next frame.
                deadline.disarm();
                in.mark(1);
                if (in.read() < 0) return;                      // peer closed cleanly
                in.reset();
                deadline.arm(frameDeadlineMillis);

                TakFrame.Decoded frame;
                try {
                    frame = TakFrame.readStream(in);
                } catch (CotParseException e) {
                    // Unlike a datagram, a stream cannot be resynchronised after a bad frame: the
                    // read position is now somewhere inside a message of unknown length. Dropping
                    // the connection is the only honest recovery, and the peer will reconnect.
                    decodeFailures.incrementAndGet();
                    Log.debug("undecodable CoT from {}, closing the connection: {}", source, e.getMessage());
                    return;
                } catch (RuntimeException | StackOverflowError e) {
                    // A codec defect, handled as the multicast receive loop handles it: drop the
                    // input rather than let the failure end the thread with nothing recorded.
                    decodeFailures.incrementAndGet();
                    Log.warn("the decoder failed on CoT from {}; closing the connection", source, e);
                    return;
                }
                if (frame == null) return;                       // peer closed cleanly
                if (!running) return;                            // read just as stop() closed it

                received.incrementAndGet();
                dispatch(frame, source);
            }
        } catch (SocketTimeoutException e) {
            Log.debug("closing the CoT connection from {}: {}", source, e.getMessage());
        } catch (SocketException e) {
            Log.debug("CoT connection from {} reset: {}", source, e.getMessage());
        } catch (IOException e) {
            Log.debug("CoT connection from {} failed: {}", source, e.getMessage());
        }
    }

    /**
     * Hands a frame to the same receive path multicast traffic uses.
     *
     * <p>The channel is chosen from the event rather than from the transport, because a unicast
     * connection is not a multicast group and could carry either kind. Reporting the kind the event
     * actually is keeps one dispatch in the manager — loop guard, version observation and room
     * routing all stay in a single place — instead of a second, subtly different copy.</p>
     */
    private void dispatch(TakFrame.Decoded frame, InetAddress source) {
        CotEvent event = frame.event();
        MulticastTransport.Channel channel =
            event != null && event.isSituationalAwareness()
                ? MulticastTransport.Channel.SA
                : MulticastTransport.Channel.CHAT;
        try {
            listener.onCot(channel, frame, source);
        } catch (Exception e) {
            Log.warn("listener failed handling CoT from {}", source, e);
        }
    }

    public synchronized void stop() {
        if (!running) return;
        running = false;
        advertisedEndpoint = null;

        ServerSocket socket = server;
        // Closing the socket is what unblocks the thread parked in accept().
        if (socket != null) closeQuietly(socket);
        server = null;

        Thread thread = acceptor;
        if (thread != null) thread.interrupt();
        acceptor = null;

        // Closing a socket is likewise what unblocks its worker parked in a read.
        for (Socket client : clients) closeQuietly(client);

        Log.info("SAMessage unicast CoT listener stopped");
    }

    /** Counters for the admin console. */
    public Stats stats() {
        return new Stats(running, advertisedEndpoint, accepted.get(), open.get(),
            received.get(), decodeFailures.get(), rejected.get());
    }

    public record Stats(boolean running, String endpoint, long connections, int openConnections,
                        long received, long decodeFailures, long refused) {
    }

    // ── address resolution ──────────────────────────────────────────────────────

    /**
     * Resolves the same interface spec the multicast transport accepts — a name ({@code ens35}) or
     * any address bound to it — down to the single IPv4 address to bind and advertise.
     */
    static InetAddress resolveAddress(String spec) {
        if (spec == null || spec.isBlank()) return null;
        String wanted = spec.strip();

        try {
            for (Enumeration<NetworkInterface> nics = NetworkInterface.getNetworkInterfaces();
                 nics.hasMoreElements(); ) {
                NetworkInterface nic = nics.nextElement();
                boolean byName = wanted.equals(nic.getName()) || wanted.equals(nic.getDisplayName());

                InetAddress firstV4 = null;
                for (Enumeration<InetAddress> addrs = nic.getInetAddresses(); addrs.hasMoreElements(); ) {
                    InetAddress addr = addrs.nextElement();
                    if (!(addr instanceof Inet4Address)) continue;
                    if (firstV4 == null) firstV4 = addr;
                    if (wanted.equals(addr.getHostAddress())) return addr;
                }
                if (byName && firstV4 != null) return firstV4;
            }
        } catch (SocketException e) {
            Log.warn("could not enumerate interfaces to resolve '{}': {}", spec, e.getMessage());
        }
        return null;
    }

    /** Best guess at our own address, used only when no interface was named. */
    private static String localAddress() {
        try {
            return InetAddress.getLocalHost().getHostAddress();
        } catch (IOException e) {
            return "0.0.0.0";
        }
    }

    /**
     * The socket's input with a per-frame deadline on top of the idle timeout.
     *
     * <p>Sits beneath the {@link BufferedInputStream}, where every read really is a socket read,
     * and before each one sets the socket timeout to whatever is left of the deadline. That turns
     * "this frame took too long" into the same {@link SocketTimeoutException} an idle connection
     * already produces, so there is one way a connection times out rather than two, and no extra
     * thread watching the clock.</p>
     */
    private static final class FrameDeadline extends FilterInputStream {
        private final Socket socket;
        /** When the current frame must be complete, in {@code nanoTime}; 0 between frames. */
        private long deadlineNanos;

        FrameDeadline(Socket socket) throws IOException {
            super(socket.getInputStream());
            this.socket = socket;
        }

        void arm(int millis) {
            deadlineNanos = System.nanoTime() + millis * 1_000_000L;
        }

        void disarm() {
            deadlineNanos = 0;
        }

        @Override
        public int read() throws IOException {
            applyTimeout();
            return super.read();
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            applyTimeout();
            return super.read(b, off, len);
        }

        private void applyTimeout() throws IOException {
            if (deadlineNanos == 0) {
                socket.setSoTimeout(IDLE_TIMEOUT_MILLIS);
                return;
            }
            long remainingMillis = (deadlineNanos - System.nanoTime()) / 1_000_000L;
            if (remainingMillis <= 0) {
                throw new SocketTimeoutException("a frame was still incomplete after its deadline");
            }
            socket.setSoTimeout((int) Math.min(remainingMillis, IDLE_TIMEOUT_MILLIS));
        }
    }

    private static void closeQuietly(java.io.Closeable c) {
        try {
            c.close();
        } catch (IOException ignored) {
            // Closing is best-effort; the caller is already tearing down.
        }
    }
}
