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
import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Joins ATAK's two multicast groups, situational awareness and GeoChat, with one socket and one
 * receive thread each, and sends on them. A datagram that fails to decode is counted and dropped;
 * nothing a sender can put in one stops the receive thread.
 */
public class MulticastTransport {

    private static final Logger Log = LoggerFactory.getLogger(MulticastTransport.class);

    /** Big enough for any UDP datagram; a smaller buffer would truncate large CoT silently. */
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
    /** Replaced whole, never modified in place, because {@link #send} and {@link #stats} read it unlocked. */
    private volatile List<Endpoint> endpoints = List.of();
    private volatile boolean running;

    public MulticastTransport(CotListener listener) {
        this.listener = listener;
    }

    /**
     * Joins both groups and starts receiving; on failure neither group stays joined.
     *
     * @param interfaceSpec interface name ({@code eth1}) or an address on it; empty lets the OS choose
     * @throws IOException if an interface cannot be resolved or a group cannot be joined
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
            closeAll(opened);
            throw e;
        }

        endpoints = List.copyOf(opened);
        running = true;
        for (Endpoint ep : opened) {
            String name = "samessage-rx-" + ep.channel.name().toLowerCase(Locale.ROOT);
            ep.receiver = new Thread(() -> receiveLoop(ep), name);
            ep.receiver.setDaemon(true);
            ep.receiver.start();
        }
    }

    private Endpoint open(Channel channel, InetSocketAddress group, NetworkInterface netIf,
                          int ttl, boolean loopback) throws IOException {
        MulticastSocket socket = new MulticastSocket(null);
        try {
            // Before bind: ATAK itself may listen on the same port on this host.
            socket.setReuseAddress(true);
            // The wildcard, not the group: binding to a group address is not portable.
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

    /** Receives, decodes and delivers datagrams until the transport stops; nothing a sender does ends it. */
    private void receiveLoop(Endpoint ep) {
        byte[] buffer = new byte[RECEIVE_BUFFER];
        DatagramPacket packet = new DatagramPacket(buffer, buffer.length);

        while (running) {
            try {
                packet.setData(buffer, 0, buffer.length);
                ep.socket.receive(packet);
            } catch (IOException e) {
                if (!running || ep.socket.isClosed()) return;   // ordinary shutdown
                Log.warn("{}: receive failed on {}", ep.channel, ep.group, e);
                if (!pauseAfterFailure()) return;
                continue;
            }
            ep.received.incrementAndGet();
            TakFrame.Decoded frame = decode(ep, packet);
            if (frame != null) deliver(ep, frame, packet.getAddress());
        }
    }

    /** The decoded datagram, or null if it was dropped as undecodable. */
    private static TakFrame.Decoded decode(Endpoint ep, DatagramPacket packet) {
        try {
            return TakFrame.decode(packet.getData(), packet.getOffset(), packet.getLength());
        } catch (CotParseException e) {
            // Routine on a shared segment: other applications' traffic, truncated datagrams.
            ep.decodeFailures.incrementAndGet();
            Log.debug("{}: undecodable {}-byte datagram from {}", ep.channel, packet.getLength(),
                packet.getAddress(), e);
            return null;
        } catch (RuntimeException | StackOverflowError e) {
            // A codec defect that input found. Escaping, it would end the receive thread; a stack
            // overflow leaves the thread sound, unlike other Errors, so it is caught by name.
            ep.decodeFailures.incrementAndGet();
            Log.warn("{}: the decoder failed on a {}-byte datagram from {}; dropped it",
                ep.channel, packet.getLength(), packet.getAddress(), e);
            return null;
        }
    }

    /**
     * Hands a frame to the listener; a listener fault must not end the only thread reading this group.
     * A stack overflow is caught by name, as in {@link #decode}: Openfire's MUC once recursed without
     * end under the listener, and the escaping error ended this thread, so the group went unread and
     * every contact on it vanished for good.
     */
    private void deliver(Endpoint ep, TakFrame.Decoded frame, InetAddress source) {
        try {
            listener.onCot(ep.channel, frame, source);
        } catch (RuntimeException | StackOverflowError e) {
            Log.warn("{}: listener failed handling a datagram from {}", ep.channel, source, e);
        }
    }

    /** Waits a second after a failed receive so a vanished interface does not spin; false if interrupted. */
    private static boolean pauseAfterFailure() {
        try {
            Thread.sleep(1000);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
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
            Log.warn("{}: send of {} bytes to {} failed", channel, payload.length, ep.group, e);
            return false;
        }
    }

    /** Leaves both groups and stops the receive threads. */
    public synchronized void stop() {
        running = false;
        List<Endpoint> closing = endpoints;
        endpoints = List.of();
        for (Endpoint ep : closing) {
            // Closing the socket leaves its group and unblocks the thread parked in receive().
            ep.socket.close();
            if (ep.receiver != null) ep.receiver.interrupt();
        }
        Log.info("SAMessage transport stopped");
    }

    /** Leaves each group and closes its socket, which is closed even when leaving fails. */
    private static void closeAll(List<Endpoint> endpoints) {
        for (Endpoint ep : endpoints) {
            try {
                ep.socket.leaveGroup(ep.group, ep.netIf);
            } catch (IOException e) {
                Log.debug("{}: could not leave {}", ep.channel, ep.group, e);
            } finally {
                ep.socket.close();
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

    /**
     * Resolves the configured interface by name or by any address on it; null when the spec is empty,
     * meaning the OS chooses.
     *
     * @throws SocketException if the spec matches nothing, or an interface that cannot carry multicast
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

    /** The multicast-capable interfaces and their IPv4 addresses, for error messages and the admin page. */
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
