package com.igniterealtime.openfire.plugin.samessage.net;

import com.igniterealtime.openfire.plugin.samessage.cot.CotEvent;
import com.igniterealtime.openfire.plugin.samessage.cot.CotParseException;
import com.igniterealtime.openfire.plugin.samessage.cot.TakFrame;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedInputStream;
import java.io.Closeable;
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
import java.net.UnknownHostException;
import java.util.Enumeration;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Accepts CoT sent straight to this host over TCP, which is how an ATAK client answers a one-to-one
 * message: it connects to the endpoint the contact beacon advertised. Connections are capped in
 * number, per source and in time, since anything on the segment can reach the port.
 */
public class UnicastCotServer {

    private static final Logger Log = LoggerFactory.getLogger(UnicastCotServer.class);

    /** Concurrent connections accepted; a few operators replying at once is the real load. */
    private static final int MAX_CONNECTIONS = 32;

    /** Concurrent connections from one address, so one host cannot hold every slot. */
    static final int MAX_CONNECTIONS_PER_SOURCE = 4;

    /** How long a connection may sit idle between frames before it is closed. */
    private static final int IDLE_TIMEOUT_MILLIS = 120_000;

    /** How long one frame may take from its first byte to its last, so a slow drip cannot hold a thread. */
    static final int FRAME_DEADLINE_MILLIS = 30_000;

    private final CotListener listener;
    private final int frameDeadlineMillis;

    private volatile ServerSocket server;
    private volatile Thread acceptor;
    private volatile boolean running;
    private volatile String advertisedEndpoint;

    /** Accepted connections, so {@link #stop} can close them. */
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
     * Binds the mesh interface's address, not the wildcard, so the port is not exposed on the other
     * networks of this multi-homed host, and starts accepting.
     *
     * @param interfaceSpec the interface name or address the multicast transport uses; empty binds the
     *                      wildcard, with a warning
     * @throws IOException if the port cannot be bound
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

    /** The {@code <contact endpoint>} to advertise, taken from the bound socket; null when not running. */
    public String advertisedEndpoint() {
        return running ? advertisedEndpoint : null;
    }

    public boolean isRunning() {
        return running;
    }

    /** Accepts connections until the listener stops, serving each admitted one on its own thread. */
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
            if (!admit(client)) continue;

            clients.add(client);
            if (!running) {                                      // stop() swept before the add
                clients.remove(client);
                closeQuietly(client);
                return;
            }
            startWorker(client);
        }
    }

    /** Whether a new connection fits under the global and per-source caps; a refused one is closed. */
    private boolean admit(Socket client) {
        if (open.get() >= MAX_CONNECTIONS) {
            rejected.incrementAndGet();
            Log.warn("refusing a CoT connection from {}: {} already open",
                client.getInetAddress(), MAX_CONNECTIONS);
            closeQuietly(client);
            return false;
        }
        if (openFrom(client.getInetAddress()) >= MAX_CONNECTIONS_PER_SOURCE) {
            // Debug: one host can retry far faster than anyone reads a log; the counter shows it.
            rejected.incrementAndGet();
            Log.debug("refusing a CoT connection from {}: it already has {} open",
                client.getInetAddress(), MAX_CONNECTIONS_PER_SOURCE);
            closeQuietly(client);
            return false;
        }
        return true;
    }

    /** Serves an admitted connection on its own daemon thread, freeing its slot when it ends. */
    private void startWorker(Socket client) {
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

    /** Connections currently open from one address. The set is at most 32 long, so a scan is fine. */
    private int openFrom(InetAddress source) {
        int count = 0;
        for (Socket s : clients) {
            if (source.equals(s.getInetAddress())) count++;
        }
        return count;
    }

    /** Reads frames from one connection until it closes, idles out, misses a frame deadline or sends nonsense. */
    private void serve(Socket client) {
        InetAddress source = client.getInetAddress();
        Log.debug("CoT connection from {}", source);
        try (Socket socket = client) {
            socket.setTcpNoDelay(true);
            FrameDeadline deadline = new FrameDeadline(socket);
            InputStream in = new BufferedInputStream(deadline);

            while (running) {
                // Between frames only the idle timeout applies; the deadline starts at a frame's first byte.
                deadline.disarm();
                in.mark(1);
                if (in.read() < 0) return;                      // peer closed cleanly
                in.reset();
                deadline.arm(frameDeadlineMillis);

                TakFrame.Decoded frame;
                try {
                    frame = TakFrame.readStream(in);
                } catch (CotParseException e) {
                    // A stream cannot resynchronise after a bad frame, so the connection is dropped.
                    decodeFailures.incrementAndGet();
                    Log.debug("undecodable CoT from {}, closing the connection", source, e);
                    return;
                } catch (RuntimeException | StackOverflowError e) {
                    // A codec defect, handled as the multicast receive loop handles it.
                    decodeFailures.incrementAndGet();
                    Log.warn("the decoder failed on CoT from {}; closing the connection", source, e);
                    return;
                }
                if (frame == null) return;                       // peer closed cleanly
                if (!running) return;                            // read just as stop() closed it

                received.incrementAndGet();
                dispatch(frame, source);
            }
        } catch (IOException e) {
            // Idle timeouts, missed frame deadlines and resets all end a connection routinely.
            Log.debug("CoT connection from {} closed", source, e);
        }
    }

    /** Hands a frame to the multicast receive path, on the channel its event type belongs to. */
    private void dispatch(TakFrame.Decoded frame, InetAddress source) {
        CotEvent event = frame.event();
        MulticastTransport.Channel channel =
            event != null && event.isSituationalAwareness()
                ? MulticastTransport.Channel.SA
                : MulticastTransport.Channel.CHAT;
        try {
            listener.onCot(channel, frame, source);
        } catch (RuntimeException | StackOverflowError e) {
            // A listener fault ends neither this connection nor its worker thread. A stack overflow,
            // unlike other Errors, leaves the thread sound, so it is caught by name.
            Log.warn("listener failed handling CoT from {}", source, e);
        }
    }

    /** Stops accepting and closes every open connection. */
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

        // Likewise, closing a connection unblocks its worker parked in a read.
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

    /** The IPv4 address to bind and advertise, from an interface name ({@code ens35}) or an address on it. */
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
            Log.warn("could not enumerate interfaces to resolve '{}'", spec, e);
        }
        return null;
    }

    /** Best guess at our own address, used only when no interface was named. */
    private static String localAddress() {
        try {
            return InetAddress.getLocalHost().getHostAddress();
        } catch (UnknownHostException unresolvable) {
            return "0.0.0.0";
        }
    }

    /**
     * The socket's input with a per-frame deadline on top of the idle timeout. Before each read it
     * sets the socket timeout to what is left of the deadline, so both limits end the same way.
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

    private static void closeQuietly(Closeable c) {
        try {
            c.close();
        } catch (IOException ignored) {
            // Closing is best-effort; the caller is already tearing down.
        }
    }
}
