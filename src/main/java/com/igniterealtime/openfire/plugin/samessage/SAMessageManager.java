package com.igniterealtime.openfire.plugin.samessage;

import com.igniterealtime.openfire.plugin.samessage.bridge.DirectMessageBridge;
import com.igniterealtime.openfire.plugin.samessage.bridge.GeoChatEgress;
import com.igniterealtime.openfire.plugin.samessage.bridge.GeoChatIngress;
import com.igniterealtime.openfire.plugin.samessage.bridge.LoopGuard;
import com.igniterealtime.openfire.plugin.samessage.bridge.MeshContactBeacon;
import com.igniterealtime.openfire.plugin.samessage.bridge.MeshPresenceBridge;
import com.igniterealtime.openfire.plugin.samessage.bridge.MeshRosterGroup;
import com.igniterealtime.openfire.plugin.samessage.bridge.MucInjector;
import com.igniterealtime.openfire.plugin.samessage.cot.CotEvent;
import com.igniterealtime.openfire.plugin.samessage.cot.TakFrame;
import com.igniterealtime.openfire.plugin.samessage.mesh.MeshContactRegistry;
import com.igniterealtime.openfire.plugin.samessage.net.CotListener;
import com.igniterealtime.openfire.plugin.samessage.net.MulticastTransport;
import com.igniterealtime.openfire.plugin.samessage.net.ProtocolNegotiator;
import com.igniterealtime.openfire.plugin.samessage.net.UnicastCotServer;
import org.jivesoftware.openfire.XMPPServer;
import org.jivesoftware.openfire.muc.MUCEventDispatcher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Owns the bridge's runtime and wires its parts together. Room bindings and the MUC listener start
 * whether or not the bridge is enabled, so the admin console works on a server that is not on the
 * mesh; only the transport is gated on {@link SAMessageProperties#ENABLED}.
 */
public class SAMessageManager implements CotListener {

    private static final Logger Log = LoggerFactory.getLogger(SAMessageManager.class);

    /** Logged on every successful start; {@code deploy.sh} waits for it to prove a reload happened. */
    public static final String STARTED_MARKER = "SAMessageBridge started";

    /** How often expired mesh contacts are swept out. */
    private static final int SWEEP_INTERVAL_SECONDS = 15;

    /** How often announced XMPP users are re-beaconed; well inside the shortest allowed stale time. */
    private static final int CONTACT_BEACON_INTERVAL_SECONDS = 20;

    /** Hex digits of the domain hash in the gateway's own contact UID. */
    private static final int GATEWAY_UID_HASH_LENGTH = 12;

    private final RoomBindingStore bindings = new RoomBindingStore();
    private final MeshContactRegistry contacts = new MeshContactRegistry();
    private final MucInjector injector = new MucInjector();
    private final MeshRosterGroup rosterGroup = new MeshRosterGroup();
    private final SAMessageFileConfig fileConfig = new SAMessageFileConfig();

    private RoomDefaults defaults;
    private LoopGuard loopGuard;
    private MulticastTransport transport;
    private ProtocolNegotiator negotiator;
    private GeoChatIngress ingress;
    private GeoChatEgress egress;
    private DirectMessageBridge directMessages;
    private MeshContactBeacon contactBeacon;
    private UnicastCotServer unicast;
    private MeshPresenceBridge presenceBridge;
    private MucEventBridge mucListener;
    private ScheduledExecutorService scheduler;

    private volatile boolean transportRunning;
    private volatile String lastStartError;

    /** Applies the configuration, registers the Openfire hooks and, when enabled, starts the transport. */
    public void start() {
        bindings.load();
        defaults = new RoomDefaults(bindings);

        // Before any property is read below, so a server can be configured entirely from openfire.xml.
        fileConfig.ingest(this);

        loopGuard = new LoopGuard(SAMessageProperties.UID_PREFIX.getValue(),
            SAMessageProperties.FLOW_TAG.getValue());
        contacts.setGraceSeconds(SAMessageProperties.CONTACT_STALE_GRACE_SECONDS.getValue());

        negotiator = new ProtocolNegotiator(ourContactUid());
        negotiator.setProtocolVersion(SAMessageProperties.PROTOCOL_VERSION.getValue());
        negotiator.setAnnounceIntervalSeconds(SAMessageProperties.TAK_CONTROL_INTERVAL_SECONDS.getValue());

        transport = new MulticastTransport(this);
        ingress = new GeoChatIngress(bindings, contacts, injector, loopGuard);
        egress = new GeoChatEgress(bindings, contacts, transport, negotiator, loopGuard,
            SAMessageProperties.EGRESS_MAX_PER_MINUTE.getValue());
        egress.configure(SAMessageProperties.UID_PREFIX.getValue(),
            SAMessageProperties.FLOW_TAG.getValue(),
            SAMessageProperties.REMARKS_SOURCE_PREFIX.getValue(),
            SAMessageProperties.EGRESS_MAX_PER_MINUTE.getValue());

        // ATAK answers a one-to-one message over TCP, to the endpoint our contact beacon advertises.
        unicast = new UnicastCotServer(this);

        contactBeacon = new MeshContactBeacon(transport, negotiator, egress, loopGuard);
        contactBeacon.setUnicastServer(unicast);
        configureContactBeacon();

        // Built before the component starts: a probe answered without it reports every contact as gone.
        directMessages = new DirectMessageBridge(contacts, egress, injector, rosterGroup, contactBeacon);
        ingress.setDirect(directMessages);
        egress.indexUsers();

        // Before the MUC listener, which asks the injector on every room event whether a JID is ours.
        injector.start(SAMessageProperties.MESH_SUBDOMAIN.getValue(), directMessages,
            SAMessageProperties.MESH_NICKNAME_SUFFIX.getValue());

        startRosterSharing();

        presenceBridge = new MeshPresenceBridge(bindings, contacts, injector, rosterGroup);
        contacts.addListener(presenceBridge);

        // Before the MUC listener, which runs its roster work on this thread rather than Openfire's.
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "samessage-scheduler");
            t.setDaemon(true);
            return t;
        });

        mucListener = new MucEventBridge(bindings, defaults, egress, presenceBridge, injector, scheduler);
        MUCEventDispatcher.addListener(mucListener);

        if (SAMessageProperties.ENABLED.getValue()) {
            startTransport();
        } else {
            Log.info("SAMessage bridge is disabled (plugin.samessage.enabled=false); "
                + "configuration is available but no multicast groups are joined");
        }

        Log.info("{} — {} room binding(s), transport {}",
            STARTED_MARKER, bindings.size(), transportRunning ? "active" : "inactive");
    }

    /**
     * Withdraws everything the bridge put into Openfire, then stops the transport. Each step runs
     * even if an earlier one failed; safe to call after a partial start.
     */
    public void stop() {
        // The listener goes first so the withdrawals below do not re-enter it.
        if (mucListener != null) MUCEventDispatcher.removeListener(mucListener);
        // Presence, then the roster group, then the occupants: the domain must still be ours to send from.
        stopStep("withdraw mesh presence", () -> {
            if (presenceBridge != null) presenceBridge.withdrawPresence();
        });
        stopStep("empty the shared contact-list group", rosterGroup::stop);
        stopStep("withdraw mesh occupants from their rooms", injector::stop);
        stopTransport();
        if (scheduler != null) {
            scheduler.shutdownNow();
            scheduler = null;
        }
        contacts.clear();
        Log.info("SAMessageBridge stopped");
    }

    /** Runs one shutdown step; a failure is logged so the steps after it still run. */
    private static void stopStep(String what, Runnable step) {
        try {
            step.run();
        } catch (RuntimeException e) {
            Log.warn("could not {}", what, e);
        }
    }

    /** Brings the shared contact-list group in line with the setting and the mesh, or empties it. */
    private void startRosterSharing() {
        if (!SAMessageProperties.ROSTER_SHARING.getValue()) {
            rosterGroup.stop();
            return;
        }
        rosterGroup.start(SAMessageProperties.ROSTER_GROUP.getValue(),
            SAMessageProperties.ROSTER_VISIBLE_TO.getValue(), injector.jidsFor(contacts.all()));
    }

    /** Joins the multicast groups and starts the periodic tasks. Safe to call when already up. */
    public synchronized void startTransport() {
        if (transportRunning) return;

        try {
            transport.start(
                SAMessageProperties.INTERFACE.getValue(),
                new InetSocketAddress(SAMessageProperties.SA_GROUP.getValue(),
                    SAMessageProperties.SA_PORT.getValue()),
                new InetSocketAddress(SAMessageProperties.CHAT_GROUP.getValue(),
                    SAMessageProperties.CHAT_PORT.getValue()),
                SAMessageProperties.TTL.getValue(),
                SAMessageProperties.LOOPBACK.getValue());
            transportRunning = true;
            lastStartError = null;
        } catch (IOException e) {
            // The usual cause is a container on a bridge network, so the message names the fix.
            lastStartError = e.getMessage();
            Log.error("SAMessage transport could not start: {}. If Openfire runs in Docker, the "
                + "container needs host networking or a macvlan on the mesh NIC — the default "
                + "bridge network does not deliver LAN multicast. Interfaces visible here: {}",
                e.getMessage(), MulticastTransport.available(), e);
            return;
        }

        // The port serves only announced contacts, so it is opened only when they are announced.
        if (SAMessageProperties.MESH_PRESENCE.getValue()) startUnicastListener();
        schedulePeriodicTasks();
    }

    /** Starts the TCP listener for operators' replies; a failure loses only those replies. */
    private void startUnicastListener() {
        try {
            unicast.start(SAMessageProperties.INTERFACE.getValue(), SAMessageProperties.UNICAST_PORT.getValue());
        } catch (IOException e) {
            Log.error("the unicast CoT listener could not start: {}. Mesh operators will "
                + "receive one-to-one messages but their replies will not be delivered.",
                e.getMessage(), e);
        }
    }

    /** Schedules the protocol announcement, the contact sweep and the contact beacon. */
    private void schedulePeriodicTasks() {
        int announceSeconds = SAMessageProperties.TAK_CONTROL_INTERVAL_SECONDS.getValue();
        scheduler.scheduleWithFixedDelay(guarded("broadcast the TAK protocol announcement", this::announce),
            2, announceSeconds, TimeUnit.SECONDS);
        scheduler.scheduleWithFixedDelay(guarded("sweep expired mesh contacts", contacts::sweep),
            SWEEP_INTERVAL_SECONDS, SWEEP_INTERVAL_SECONDS, TimeUnit.SECONDS);
        scheduler.scheduleWithFixedDelay(guarded("beacon announced contacts onto the mesh", contactBeacon::beacon),
            CONTACT_BEACON_INTERVAL_SECONDS, CONTACT_BEACON_INTERVAL_SECONDS, TimeUnit.SECONDS);
    }

    /**
     * Wraps a periodic task so a failure is logged and the task runs again next time. An exception
     * escaping a scheduled task would cancel it for good, silently (CERT TPS03-J).
     */
    private static Runnable guarded(String what, Runnable task) {
        return () -> {
            try {
                task.run();
            } catch (RuntimeException e) {
                Log.warn("could not {}; the bridge continues and will retry on the next run", what, e);
            }
        };
    }

    /** Applies the announced-contact settings. */
    private void configureContactBeacon() {
        contactBeacon.configure(
            SAMessageProperties.MESH_TEAM.getValue(),
            SAMessageProperties.MESH_ROLE.getValue(),
            SAMessageProperties.MESH_CONTACT_STALE_SECONDS.getValue(),
            SAMessageProperties.MESH_ACTIVE_TTL_SECONDS.getValue(),
            SAMessageProperties.FLOW_TAG.getValue());
    }

    /** Withdraws the announced contacts while there is still a socket to say so on, then stops the transport. */
    public synchronized void stopTransport() {
        stopStep("withdraw announced mesh contacts", () -> {
            if (contactBeacon != null) contactBeacon.withdrawAll();
        });
        stopStep("stop the unicast CoT listener", () -> {
            if (unicast != null) unicast.stop();
        });
        stopStep("leave the multicast groups", () -> {
            if (transport != null && transport.isRunning()) transport.stop();
        });
        transportRunning = false;
    }

    /** Re-reads the settings and restarts the transport, so a saved change applies without a reload. */
    public synchronized void reconfigure() {
        // A no-op unless the subdomain changed, in which case the old domain's occupants leave first.
        injector.start(SAMessageProperties.MESH_SUBDOMAIN.getValue(), directMessages,
            SAMessageProperties.MESH_NICKNAME_SUFFIX.getValue());
        startRosterSharing();
        contacts.setGraceSeconds(SAMessageProperties.CONTACT_STALE_GRACE_SECONDS.getValue());
        loopGuard.configure(SAMessageProperties.UID_PREFIX.getValue(),
            SAMessageProperties.FLOW_TAG.getValue());
        negotiator.setProtocolVersion(SAMessageProperties.PROTOCOL_VERSION.getValue());
        negotiator.setAnnounceIntervalSeconds(SAMessageProperties.TAK_CONTROL_INTERVAL_SECONDS.getValue());
        egress.configure(SAMessageProperties.UID_PREFIX.getValue(),
            SAMessageProperties.FLOW_TAG.getValue(),
            SAMessageProperties.REMARKS_SOURCE_PREFIX.getValue(),
            SAMessageProperties.EGRESS_MAX_PER_MINUTE.getValue());
        configureContactBeacon();

        stopTransport();
        if (SAMessageProperties.ENABLED.getValue()) startTransport();
        presenceBridge.syncAll();
    }

    /**
     * Re-reads {@code conf/openfire.xml} and applies what changed. The groups are rejoined only when
     * a setting changed, because rejoining drops whatever is in flight on the radio side.
     */
    public synchronized SAMessageFileConfig.IngestResult reloadConfigFile() {
        SAMessageFileConfig.IngestResult result = fileConfig.ingest(this);
        if (result.settingsUpdated() > 0) {
            reconfigure();
        } else if (result.roomsAdded() + result.roomsUpdated() > 0) {
            presenceBridge.syncAll();
        }
        return result;
    }

    @Override
    public void onCot(MulticastTransport.Channel channel, TakFrame.Decoded frame, InetAddress source) {
        negotiator.observe(frame);

        CotEvent event = frame.event();
        if (event == null) return;                    // a standalone version announcement

        if (channel == MulticastTransport.Channel.SA && event.isSituationalAwareness()) {
            if (!loopGuard.isOwnTraffic(event)) contacts.observe(event);
            return;
        }
        // Chat arriving on the SA group is still relayed: some setups use one group for both.
        if (event.isChat() || event.isChatReceipt()) {
            ingress.handle(event);
        }
    }

    /** Broadcasts our protocol-version announcement on both groups, as the spec requires. */
    private void announce() {
        byte[] payload = TakFrame.encodeMesh(negotiator.announcement());
        transport.send(MulticastTransport.Channel.SA, payload);
        transport.send(MulticastTransport.Channel.CHAT, payload);
    }

    /** The gateway's own contact UID, derived from the XMPP domain so it is stable across restarts. */
    private String ourContactUid() {
        String domain = XMPPServer.getInstance().getServerInfo().getXMPPDomain();
        return SAMessageProperties.UID_PREFIX.getValue() + "." + Sha256.hexPrefix(domain, GATEWAY_UID_HASH_LENGTH);
    }

    public boolean isTransportRunning() {
        return transportRunning;
    }

    public String lastStartError() {
        return lastStartError;
    }

    /** Announced-contact counters for the admin console. */
    public MeshContactBeacon.Stats contactBeaconStats() {
        return contactBeacon == null
            ? new MeshContactBeacon.Stats(false, 0, "", null, 0, 0)
            : contactBeacon.stats();
    }

    /** Unicast listener counters for the admin console. */
    public UnicastCotServer.Stats unicastStats() {
        return unicast == null
            ? new UnicastCotServer.Stats(false, null, 0, 0, 0, 0, 0)
            : unicast.stats();
    }

    public RoomBindingStore getBindings() {
        return bindings;
    }

    public MeshContactRegistry getContacts() {
        return contacts;
    }

    public RoomDefaults getDefaults() {
        return defaults;
    }

    public SAMessageFileConfig getFileConfig() {
        return fileConfig;
    }

    public MulticastTransport getTransport() {
        return transport;
    }

    public ProtocolNegotiator getNegotiator() {
        return negotiator;
    }

    public GeoChatIngress getIngress() {
        return ingress;
    }

    public GeoChatEgress getEgress() {
        return egress;
    }

    public MeshPresenceBridge getPresenceBridge() {
        return presenceBridge;
    }

    public MeshRosterGroup getRosterGroup() {
        return rosterGroup;
    }

    public DirectMessageBridge getDirectMessages() {
        return directMessages;
    }
}
