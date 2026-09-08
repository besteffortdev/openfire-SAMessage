package com.igniterealtime.openfire.plugin.samessage;

import com.igniterealtime.openfire.plugin.samessage.bridge.DirectMessageBridge;
import com.igniterealtime.openfire.plugin.samessage.bridge.GeoChatEgress;
import com.igniterealtime.openfire.plugin.samessage.bridge.GeoChatIngress;
import com.igniterealtime.openfire.plugin.samessage.bridge.LoopGuard;
import com.igniterealtime.openfire.plugin.samessage.bridge.MeshContactBeacon;
import com.igniterealtime.openfire.plugin.samessage.bridge.MeshPresenceBridge;
import com.igniterealtime.openfire.plugin.samessage.bridge.MeshRosterGroup;
import com.igniterealtime.openfire.plugin.samessage.bridge.MucInjector;
import com.igniterealtime.openfire.plugin.samessage.cot.TakFrame;
import com.igniterealtime.openfire.plugin.samessage.mesh.MeshContact;
import com.igniterealtime.openfire.plugin.samessage.mesh.MeshContactRegistry;
import com.igniterealtime.openfire.plugin.samessage.net.CotListener;
import com.igniterealtime.openfire.plugin.samessage.net.MulticastTransport;
import com.igniterealtime.openfire.plugin.samessage.net.ProtocolNegotiator;
import com.igniterealtime.openfire.plugin.samessage.net.UnicastCotServer;
import org.jivesoftware.openfire.XMPPServer;
import org.jivesoftware.openfire.muc.MUCEventDispatcher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.xmpp.packet.JID;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Owns the bridge's runtime and wires the pieces together.
 *
 * <p>Started and stopped by {@link SAMessagePlugin}. The room bindings and the MUC listener are set
 * up whether or not the bridge itself is enabled, so the admin console works — and configuration
 * can be prepared — on a server that is not on the mesh. Only the transport is gated on
 * {@link SAMessageProperties#ENABLED}.</p>
 */
public class SAMessageManager implements CotListener {

    private static final Logger Log = LoggerFactory.getLogger(SAMessageManager.class);

    /**
     * Logged on every successful start. {@code deploy.sh} greps for this line with a timestamp
     * newer than the JAR swap to prove the plugin really reloaded — Openfire's PluginMonitor can
     * extract a new JAR on disk while the old code keeps running, so the on-disk version is not
     * evidence of anything.
     */
    public static final String STARTED_MARKER = "SAMessageBridge started";

    /** How often expired mesh contacts are swept out of the roster. */
    private static final int SWEEP_INTERVAL_SECONDS = 15;

    /**
     * How often announced XMPP contacts are re-beaconed. Well inside the shortest permitted
     * stale time so a contact never expires between beacons on a lossy link.
     */
    private static final int CONTACT_BEACON_INTERVAL_SECONDS = 20;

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

    // ── lifecycle ───────────────────────────────────────────────────────────────

    public void start() {
        bindings.load();
        defaults = new RoomDefaults(bindings);

        // Declarative configuration from openfire.xml (a <samessage> block, if there is one),
        // applied through the same methods the admin console uses. It runs here, before the first
        // property is read below, so a server can be configured entirely from a file it was
        // deployed with — after this point nothing distinguishes a file-declared setting from one
        // typed into the console. A no-op when the block is absent.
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

        // Accepts operators' replies. A private conversation is asymmetric on a mesh: we transmit
        // on the GeoChat group, but ATAK answers by connecting to the endpoint our contact beacon
        // advertises — so without this listener every reply is met with a TCP reset.
        unicast = new UnicastCotServer(this);

        // Announces XMPP users as ATAK contacts while they are in a conversation, which is what
        // gives an operator's client something to hold that conversation with.
        contactBeacon = new MeshContactBeacon(transport, negotiator, egress, loopGuard);
        contactBeacon.setUnicastServer(unicast);
        configureContactBeacon();

        // Answers "who is behind this address" and carries private messages, for the component
        // below. Built before it because the component is useless without it: a probe answered
        // through a null directory reports every contact as gone.
        directMessages = new DirectMessageBridge(contacts, egress, injector, rosterGroup, contactBeacon);
        ingress.setDirect(directMessages);
        egress.indexUsers();

        // Claims mesh.<domain> so mesh operators have a routable address, and clears out any
        // occupants a previous incarnation left behind. Must happen before the listener is
        // registered: MucEventBridge asks the injector whether a JID is ours on every room event.
        injector.start(SAMessageProperties.MESH_SUBDOMAIN.getValue(), directMessages,
            SAMessageProperties.MESH_NICKNAME_SUFFIX.getValue());

        startRosterSharing();

        presenceBridge = new MeshPresenceBridge(bindings, contacts, injector, rosterGroup);
        contacts.addListener(presenceBridge);

        // Created before the MUC listener, which hands it the roster work it must not do on
        // Openfire's own MUC threads.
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

    public void stop() {
        // The listener goes first so the withdrawals below do not re-enter it, and the injector is
        // stopped before anything else can fail: a mesh occupant has no session, so one that is not
        // explicitly withdrawn stays in its room until the server restarts, unreachable and
        // unremovable. That cleanup is the one part of shutdown that cannot be deferred.
        if (mucListener != null) MUCEventDispatcher.removeListener(mucListener);
        // Presence before the group, and the group before the domain goes away: a contact whose
        // roster entry is removed while it still shows as available leaves clients holding presence
        // for a JID they can no longer probe, and the domain has to still be ours to send from.
        try {
            if (presenceBridge != null) presenceBridge.withdrawPresence();
        } catch (Exception e) {
            Log.warn("could not withdraw mesh presence", e);
        }
        try {
            rosterGroup.stop();
        } catch (Exception e) {
            Log.warn("could not empty the shared contact-list group", e);
        }
        try {
            injector.stop();
        } catch (Exception e) {
            Log.warn("could not withdraw mesh occupants from their rooms", e);
        }
        stopTransport();
        if (scheduler != null) {
            scheduler.shutdownNow();
            scheduler = null;
        }
        contacts.clear();
        Log.info("SAMessageBridge stopped");
    }

    /**
     * Brings the shared contact-list group into line with the switch and the current mesh, or
     * empties it when roster sharing has been turned off.
     *
     * <p>Called on start and on every settings change, so switching the feature off through the
     * admin console withdraws the contacts immediately rather than at the next restart.</p>
     */
    private void startRosterSharing() {
        if (!SAMessageProperties.ROSTER_SHARING.getValue()) {
            rosterGroup.stop();
            return;
        }
        List<JID> live = new ArrayList<>();
        for (MeshContact contact : contacts.all()) {
            JID jid = injector.jidFor(contact.uid, contact.displayName());
            if (jid != null) live.add(jid);
        }
        rosterGroup.start(SAMessageProperties.ROSTER_GROUP.getValue(),
            SAMessageProperties.ROSTER_VISIBLE_TO.getValue(), live);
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
            // The overwhelmingly likely cause is that Openfire is in a container on a bridge
            // network with no path to the mesh, so say so rather than leaving a bare stack trace.
            lastStartError = e.getMessage();
            Log.error("SAMessage transport could not start: {}. If Openfire runs in Docker, the "
                + "container needs host networking or a macvlan on the mesh NIC — the default "
                + "bridge network does not deliver LAN multicast. Interfaces visible here: {}",
                e.getMessage(), MulticastTransport.available());
            return;
        }

        // Only worth binding when contacts are actually announced: the port is advertised in those
        // beacons and has no other purpose, so opening it otherwise is exposure with no function.
        if (SAMessageProperties.MESH_PRESENCE.getValue()) {
            try {
                unicast.start(SAMessageProperties.INTERFACE.getValue(),
                    SAMessageProperties.UNICAST_PORT.getValue());
            } catch (IOException e) {
                // Not fatal. Announcing contacts still makes operators able to see and be messaged
                // by XMPP users; it is only their replies that cannot be delivered, so say exactly
                // that rather than failing the whole transport.
                Log.error("the unicast CoT listener could not start: {}. Mesh operators will "
                    + "receive one-to-one messages but their replies will not be delivered.",
                    e.getMessage());
            }
        }

        int announceSeconds = SAMessageProperties.TAK_CONTROL_INTERVAL_SECONDS.getValue();
        scheduler.scheduleWithFixedDelay(guarded("broadcast the TAK protocol announcement", this::announce),
            2, announceSeconds, TimeUnit.SECONDS);
        scheduler.scheduleWithFixedDelay(guarded("sweep expired mesh contacts", contacts::sweep),
            SWEEP_INTERVAL_SECONDS, SWEEP_INTERVAL_SECONDS, TimeUnit.SECONDS);
        // Comfortably inside the contact stale window, so an announced contact never flickers.
        scheduler.scheduleWithFixedDelay(guarded("beacon announced contacts onto the mesh", contactBeacon::beacon),
            CONTACT_BEACON_INTERVAL_SECONDS, CONTACT_BEACON_INTERVAL_SECONDS, TimeUnit.SECONDS);
    }

    /**
     * Wraps a periodic task so that one failure cannot stop it running (CERT TPS03-J).
     *
     * <p>{@code ScheduledExecutorService} cancels a repeating task permanently the first time its
     * body throws, and does it silently — the exception goes into the {@code ScheduledFuture}
     * nobody holds. For these three that is not a missed tick but a bridge that stops working
     * without saying so: contacts would never expire again, or the mesh would stop hearing our
     * version announcement, while everything else kept running and the log stayed clean.</p>
     *
     * <p>This is the one place a broad catch is not a smell but the requirement. It lives at the
     * scheduling site rather than inside each task so that the barrier is visibly uniform: two of
     * the three had no whole-body guard at all, which was not a decision anyone had made.</p>
     */
    private static Runnable guarded(String what, Runnable task) {
        return () -> {
            try {
                task.run();
            } catch (Exception e) {
                Log.warn("could not {}; the bridge continues and will retry on the next run", what, e);
            }
        };
    }

    /** Applies the announced-contact settings; separate so {@link #reconfigure} can reuse it. */
    private void configureContactBeacon() {
        contactBeacon.configure(
            SAMessageProperties.MESH_TEAM.getValue(),
            SAMessageProperties.MESH_ROLE.getValue(),
            SAMessageProperties.MESH_CONTACT_STALE_SECONDS.getValue(),
            SAMessageProperties.MESH_ACTIVE_TTL_SECONDS.getValue(),
            SAMessageProperties.FLOW_TAG.getValue());
    }

    public synchronized void stopTransport() {
        // Expire the announced contacts before the socket goes away — the withdrawal is itself a
        // beacon, so it has to be transmitted while there is still a transport to transmit it on.
        try {
            if (contactBeacon != null) contactBeacon.withdrawAll();
        } catch (Exception e) {
            Log.warn("could not withdraw announced mesh contacts", e);
        }
        if (unicast != null) unicast.stop();
        if (transport != null && transport.isRunning()) transport.stop();
        transportRunning = false;
    }

    /**
     * Re-reads configuration and restarts the transport. Called when the admin saves settings, so
     * a change of interface or multicast group takes effect without a plugin reload.
     */
    public synchronized void reconfigure() {
        // Idempotent unless the subdomain itself changed, in which case it withdraws every occupant
        // from the old domain before claiming the new one.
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
     * Re-reads {@code conf/openfire.xml} and applies what changed — the admin console's "Read the
     * configuration file" button. Safe to call at any time.
     *
     * <p>Only what actually changed is acted on. Re-joining the multicast groups drops whatever is
     * in flight on the radio side, and a reload that found the file already agreed with the server
     * has no business doing that.</p>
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

    // ── receive path ────────────────────────────────────────────────────────────

    @Override
    public void onCot(MulticastTransport.Channel channel, TakFrame.Decoded frame, java.net.InetAddress source) {
        negotiator.observe(frame);

        var event = frame.event();
        if (event == null) return;                    // a standalone version announcement

        if (channel == MulticastTransport.Channel.SA) {
            // Position beacons build the contact roster. Chat arriving on the SA group is not
            // expected but is handled anyway — some configurations collapse both onto one group.
            if (event.isSituationalAwareness()) {
                if (!loopGuard.isOwnTraffic(event)) contacts.observe(event);
                return;
            }
        }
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

    /**
     * This bridge's own contact UID, used in version announcements and as the identity peers see
     * for the gateway itself. Derived from the XMPP domain so it is stable across restarts.
     */
    private String ourContactUid() {
        String domain = XMPPServer.getInstance().getServerInfo().getXMPPDomain();
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(domain.getBytes(StandardCharsets.UTF_8));
            return SAMessageProperties.UID_PREFIX.getValue() + "."
                + HexFormat.of().formatHex(digest).substring(0, 12);
        } catch (NoSuchAlgorithmException e) {
            // SHA-256 is mandated by the Java platform, so this is unreachable in practice. A
            // fixed UID still beats failing to start: it only costs peers the ability to tell two
            // gateways apart.
            return SAMessageProperties.UID_PREFIX.getValue() + ".gateway";
        }
    }

    // ── accessors for the admin console ─────────────────────────────────────────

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
