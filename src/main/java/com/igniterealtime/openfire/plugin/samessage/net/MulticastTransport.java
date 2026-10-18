package com.igniterealtime.openfire.plugin.samessage.net;

import com.igniterealtime.openfire.plugin.samessage.cot.CotParseException;
import com.igniterealtime.openfire.plugin.samessage.cot.TakFrame;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.net.StandardSocketOptions;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Joins the ATAK multicast groups and moves datagrams in both directions.
 *
 * <p>ATAK uses two groups on two different ports — situational awareness on 239.2.3.1:6969 and
 * GeoChat on 224.10.10.1:17012 — so this owns one socket and one receive thread per
 * {@link Channel}. Each socket both sends and receives, which is what makes disabling multicast
 * loopback sufficient to stop the bridge hearing its own transmissions at the kernel level.</p>
 *
 * <p>Decoding happens on the receive thread and failures are counted, not thrown: this is a shared
 * segment where truncated packets and unrelated traffic are normal, and one bad datagram must
 * never stop the listener — not even one that trips a bug in the codec itself.</p>
 */
public class MulticastTransport {

    private static final Logger Log = LoggerFactory.getLogger(MulticastTransport.class);

    /**
     * Big enough for any UDP datagram. Undersizing this is a silent-corruption bug rather than an
     * error — {@link DatagramPacket} truncates without telling you — and CoT events with a long
     * xmlDetail can be far larger than the ~800 bytes a typical chat message occupies.
     */
    private static final int RECEIVE_BUFFER = 65535;

    /** Which kind of traffic a socket carries. */
    public enum Channel {
        /** Position reports and version announcements. */
        SA,
        /** GeoChat messages and receipts. */
        CHAT
    }

    /** One joined group: its socket, its receive thread and its counters. */
    private static final class Endpoint {
        final Channel channel;
        final InetSocketAddress group;
        final MulticastSocket socket;
        final NetworkInterface netIf;
        Thread receiver;

        final AtomicLong received = new AtomicLong();
        final AtomicLong decodeFailures = new AtomicLong();
        final AtomicLong sent = new AtomicLong();
        final AtomicLong sendFailures = new AtomicLong();

        Endpoint(Channel channel, InetSocketAddress group, MulticastSocket socket, NetworkInterface netIf) {
            this.channel = channel;
            this.group = group;
            this.socket = socket;
            this.netIf = netIf;
        }
    }

    private final CotListener listener;
    /**
     * Replaced whole, never modified in place. {@link #send} and {@link #stats} read it without the
     * lock, from room egress, the contact beacon and the admin page, while every settings save
     * stops and restarts the transport under it.
     */
    private volatile List<Endpoint> endpoints = List.of();
    private volatile boolean running;

    public MulticastTransport(CotListener listener) {
        this.listener = listener;
    }

    /**
     * Joins both groups and starts receiving.
     *
     * @param interfaceSpec interface name ({@code eth1}) or an address on it ({@code 10.0.0.4});
     *                      empty to let the OS choose
     * @throws IOException if an interface cannot be resolved or a group cannot be joined — the
     *                     caller reports this rather than leaving a half-started transport
     */
    public synchronized void start(String interfaceSpec,
                                   InetSocketAddress saGroup,
                                   InetSocketAddress chatGroup,
                                   int ttl,
                                   boolean loopback) throws IOException {
        if (running) return;

        NetworkInterface netIf = resolveInterface(interfaceSpec);
        Log.info("SAMessage transport starting on interface {} (SA {}, chat {}, ttl {}, loopback {})",
            netIf == null ? "<default>" : netIf.getName(), saGroup, chatGroup, ttl, loopback);

        List<Endpoint> opened = new ArrayList<>(2);
        try {
            opened.add(open(Channel.SA, saGroup, netIf, ttl, loopback));
            opened.add(open(Channel.CHAT, chatGroup, netIf, ttl, loopback));
        } catch (IOException e) {
            // Never leave one group joined and the other not; the bridge would look alive while
            // silently missing half its traffic.
            closeAll(opened);
            throw e;
        }

        endpoints = List.copyOf(opened);
        running = true;
        for (Endpoint ep : opened) {
            ep.receiver = new Thread(() -> receiveLoop(ep), "samessage-rx-" + ep.channel.name().toLowerCase());
            ep.receiver.setDaemon(true);
            ep.receiver.start();
        }
    }

    private Endpoint open(Channel channel, InetSocketAddress group, NetworkInterface netIf,
                          int ttl, boolean loopback) throws IOException {
        MulticastSocket socket = new MulticastSocket(null);
        try {
            // Must precede bind, and matters here: ATAK itself may be running on this host, and
            // two listeners on one multicast port is a normal arrangement.
            socket.setReuseAddress(true);
            // Bind to the wildcard address rather than the group. Binding to the group address
            // works on Linux and filters neatly, but is not portable and silently receives
            // nothing on some stacks.
            socket.bind(new InetSocketAddress(group.getPort()));
            socket.setOption(StandardSocketOptions.IP_MULTICAST_TTL, ttl);
            socket.setOption(StandardSocketOptions.IP_MULTICAST_LOOP, loopback);
            if (netIf != null) socket.setOption(StandardSocketOptions.IP_MULTICAST_IF, netIf);
            socket.joinGroup(group, netIf);
            return new Endpoint(channel, group, socket, netIf);
        } catch (IOException e) {
            socket.close();
            throw new IOException("cannot join " + group + " for " + channel
                + (netIf == null ? "" : " on " + netIf.getName()) + ": " + e.getMessage(), e);
        }
    }

    private void receiveLoop(Endpoint ep) {
        byte[] buffer = new byte[RECEIVE_BUFFER];
        DatagramPacket packet = new DatagramPacket(buffer, buffer.length);

        while (running) {
            try {
                packet.setData(buffer, 0, buffer.length);
                ep.socket.receive(packet);
                ep.received.incrementAndGet();

                TakFrame.Decoded frame;
                try {
                    frame = TakFrame.decode(packet.getData(), packet.getOffset(), packet.getLength());
                } catch (CotParseException e) {
                    // Routine on a shared segment: other applications' traffic, truncated
                    // datagrams, a client mid-upgrade. Count it and carry on.
                    ep.decodeFailures.incrementAndGet();
                    Log.debug("{}: undecodable {}-byte datagram from {}: {}",
                        ep.channel, packet.getLength(), packet.getAddress(), e.getMessage());
                    continue;
                } catch (RuntimeException | StackOverflowError e) {
                    // Not bad input but a codec defect that bad input found. Either one kills
                    // this thread if it escapes — and with it every datagram on this group until
                    // the plugin reloads, which is what one crafted packet did in 0.3.2. The
                    // overflow is caught by name: it leaves the stack unwound and the thread
                    // sound, which an OutOfMemoryError or a linkage error would not.
                    ep.decodeFailures.incrementAndGet();
                    Log.warn("{}: the decoder failed on a {}-byte datagram from {}; dropped it",
                        ep.channel, packet.getLength(), packet.getAddress(), e);
                    continue;
                }

                try {
                    listener.onCot(ep.channel, frame, packet.getAddress());
                } catch (Exception e) {
                    // A listener fault must not kill the only thread reading this group.
                    Log.warn("{}: listener failed handling a datagram from {}",
                        ep.channel, packet.getAddress(), e);
                }
            } catch (IOException e) {
                if (!running || ep.socket.isClosed()) return;   // ordinary shutdown
                Log.warn("{}: receive failed on {}", ep.channel, ep.group, e);
                // Back off rather than spinning if the interface has gone away.
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    /**
     * Transmits an already-framed payload to one group.
     *
     * @return true if the datagram left the host
     */
    public boolean send(Channel channel, byte[] payload) {
        if (payload == null || payload.length == 0) return false;

        Endpoint ep = endpointFor(channel);
        if (ep == null) {
            Log.debug("{}: dropping {} bytes — transport not started", channel, payload.length);
            return false;
        }
        try {
            ep.socket.send(new DatagramPacket(payload, payload.length, ep.group));
            ep.sent.incrementAndGet();
            return true;
        } catch (IOException e) {
            ep.sendFailures.incrementAndGet();
            Log.warn("{}: send of {} bytes to {} failed: {}", channel, payload.length, ep.group, e.getMessage());
            return false;
        }
    }

    public synchronized void stop() {
        running = false;
        List<Endpoint> closing = endpoints;
        endpoints = List.of();
        for (Endpoint ep : closing) {
            // Closing the socket is what unblocks the thread parked in receive().
            ep.socket.close();
            if (ep.receiver != null) ep.receiver.interrupt();
        }
        closeAll(closing);
        Log.info("SAMessage transport stopped");
    }

    private static void closeAll(List<Endpoint> eps) {
        for (Endpoint ep : eps) {
            try {
                if (!ep.socket.isClosed()) {
                    ep.socket.leaveGroup(ep.group, ep.netIf);
                    ep.socket.close();
                }
            } catch (IOException e) {
                Log.debug("{}: leaving {} failed during shutdown: {}", ep.channel, ep.group, e.getMessage());
            }
        }
    }

    public boolean isRunning() {
        return running;
    }

    /** Per-channel counters for the admin console. */
    public Stats stats(Channel channel) {
        Endpoint ep = endpointFor(channel);
        if (ep == null) return new Stats(channel, null, 0, 0, 0, 0);
        return new Stats(channel, ep.group.toString(), ep.received.get(), ep.decodeFailures.get(),
            ep.sent.get(), ep.sendFailures.get());
    }

    public record Stats(Channel channel, String group, long received, long decodeFailures,
                        long sent, long sendFailures) {
    }

    private Endpoint endpointFor(Channel channel) {
        for (Endpoint ep : endpoints) {
            if (ep.channel == channel) return ep;
        }
        return null;
    }

    // ── interface resolution ────────────────────────────────────────────────────

    /**
     * Resolves the configured interface spec, accepting either a name or any address bound to it.
     * Returns null when the spec is empty, meaning "let the OS pick" — acceptable on a
     * single-homed host and a coin-flip on anything else, which is why the admin page pushes
     * towards naming one.
     *
     * @throws SocketException if the spec names something that does not exist or cannot carry
     *                         multicast — failing loudly beats silently listening on the wrong NIC
     */
    static NetworkInterface resolveInterface(String spec) throws SocketException {
        if (spec == null || spec.isBlank()) return null;
        String wanted = spec.trim();

        NetworkInterface byName = NetworkInterface.getByName(wanted);
        if (byName != null) return checkMulticastCapable(byName);

        try {
            NetworkInterface byAddress = NetworkInterface.getByInetAddress(InetAddress.getByName(wanted));
            if (byAddress != null) return checkMulticastCapable(byAddress);
        } catch (IOException ignored) {
            // Not an address either; fall through to the "not found" error below.
        }

        throw new SocketException("no network interface matches '" + wanted + "'; available: " + available());
    }

    private static NetworkInterface checkMulticastCapable(NetworkInterface netIf) throws SocketException {
        if (!netIf.isUp()) throw new SocketException("interface " + netIf.getName() + " is down");
        if (!netIf.supportsMulticast()) {
            throw new SocketException("interface " + netIf.getName() + " does not support multicast");
        }
        return netIf;
    }

    /**
     * Names of the multicast-capable interfaces, for error messages and the admin page's picker.
     * Inside a container this list is the quickest way to see that Openfire is on a bridge network
     * with no path to the mesh.
     */
    public static List<String> available() {
        List<String> names = new ArrayList<>();
        try {
            for (Enumeration<NetworkInterface> e = NetworkInterface.getNetworkInterfaces(); e.hasMoreElements(); ) {
                NetworkInterface netIf = e.nextElement();
                if (!netIf.isUp() || !netIf.supportsMulticast()) continue;
                StringBuilder sb = new StringBuilder(netIf.getName());
                for (InetAddress addr : Collections.list(netIf.getInetAddresses())) {
                    if (addr instanceof Inet4Address) sb.append(' ').append(addr.getHostAddress());
                }
                names.add(sb.toString());
            }
        } catch (SocketException e) {
            Log.debug("could not enumerate network interfaces", e);
        }
        return names;
    }
}
