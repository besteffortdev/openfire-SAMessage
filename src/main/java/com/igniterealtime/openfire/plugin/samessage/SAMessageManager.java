package com.igniterealtime.openfire.plugin.samessage;

import com.igniterealtime.openfire.plugin.samessage.bridge.DirectMessageBridge;
import com.igniterealtime.openfire.plugin.samessage.bridge.GeoChatEgress;
import com.igniterealtime.openfire.plugin.samessage.bridge.GeoChatIngress;
import com.igniterealtime.openfire.plugin.samessage.bridge.HeldMessages;
import com.igniterealtime.openfire.plugin.samessage.bridge.LoopGuard;
import com.igniterealtime.openfire.plugin.samessage.bridge.MeshContactBeacon;
import com.igniterealtime.openfire.plugin.samessage.bridge.MeshPresenceBridge;
import com.igniterealtime.openfire.plugin.samessage.bridge.MeshRetryQueue;
import com.igniterealtime.openfire.plugin.samessage.bridge.MeshContactFeed;
import com.igniterealtime.openfire.plugin.samessage.bridge.MeshRosterGroup;
import com.igniterealtime.openfire.plugin.samessage.bridge.MucInjector;
import com.igniterealtime.openfire.plugin.samessage.bridge.XmppReadTracker;
import com.igniterealtime.openfire.plugin.samessage.cot.CotEvent;
import com.igniterealtime.openfire.plugin.samessage.cot.TakFrame;
import com.igniterealtime.openfire.plugin.samessage.mesh.ContactStore;
import com.igniterealtime.openfire.plugin.samessage.mesh.DbContactStore;
import com.igniterealtime.openfire.plugin.samessage.mesh.KnownContact;
import com.igniterealtime.openfire.plugin.samessage.mesh.KnownContacts;
import com.igniterealtime.openfire.plugin.samessage.mesh.MeshContact;
import com.igniterealtime.openfire.plugin.samessage.mesh.MeshContactRegistry;
import com.igniterealtime.openfire.plugin.samessage.mesh.RelayedIdentities;
import com.igniterealtime.openfire.plugin.samessage.net.CotListener;
import com.igniterealtime.openfire.plugin.samessage.net.MulticastTransport;
import com.igniterealtime.openfire.plugin.samessage.net.ProtocolNegotiator;
import com.igniterealtime.openfire.plugin.samessage.net.SourceFilter;
import com.igniterealtime.openfire.plugin.samessage.net.SourcePolicy;
import com.igniterealtime.openfire.plugin.samessage.net.UnicastCotServer;
import org.jivesoftware.database.DbConnectionManager;
import org.jivesoftware.openfire.SessionManager;
import org.jivesoftware.openfire.XMPPServer;
import org.jivesoftware.openfire.muc.MUCEventDispatcher;
import org.jivesoftware.openfire.session.ClientSession;
import org.jivesoftware.util.SystemProperty;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.xmpp.packet.JID;
import org.xmpp.packet.Packet;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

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

    /** How often messages awaiting a read receipt are checked for a due retransmit. */
    private static final int RETRY_TICK_SECONDS = 5;

    /** How often bounced deliveries to XMPP users are retried and old receipts forgotten. */
    private static final int READ_SWEEP_SECONDS = 30;

    /** How often remembered contacts' changes are written to the database. */
    private static final int KNOWN_FLUSH_SECONDS = 60;

    /** How often contacts off the air past the retention period are forgotten. */
    private static final int RETENTION_SWEEP_SECONDS = 600;

    /** How often held messages are offered to operators back on the air, and old ones returned. */
    private static final int HELD_TICK_SECONDS = 5;

    /** Hex digits of the domain hash in the gateway's own contact UID. */
    private static final int GATEWAY_UID_HASH_LENGTH = 12;

    private final RoomBindingStore bindings = new RoomBindingStore();
    private final MeshContactRegistry contacts = new MeshContactRegistry();
    private final KnownContacts known = new KnownContacts(System::currentTimeMillis);
    private final RelayedIdentities relayed = new RelayedIdentities();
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
    private MeshContactFeed contactFeed;
    private MucEventBridge mucListener;
    private MeshRetryQueue retryQueue;
    private XmppReadTracker readTracker;
    private HeldMessages held;
    private ContactStore contactStore = ContactStore.NONE;
    private ScheduledExecutorService scheduler;

    /** The periodic tasks of the running transport, cancelled when it stops so a restart does not double them. */
    private final List<ScheduledFuture<?>> periodicTasks = new ArrayList<>();

    /** Senders whose CoT is dropped on arrival, before anything else sees it. */
    private volatile SourceFilter ignoredSources = SourceFilter.NONE;
    private final AtomicLong ignoredFrames = new AtomicLong();

    /** TAK Servers relaying their users onto the mesh: not bridged, their beacons only name operators. */
    private volatile SourceFilter takServers = SourceFilter.NONE;
    private volatile SourcePolicy sources = SourcePolicy.NONE;
    private final AtomicLong takServerFrames = new AtomicLong();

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
        // Before anything that adds contacts, so those remembered from before a restart are there first.
        known.configure(SAMessageProperties.KEEP_OFFLINE_CONTACTS.getValue(),
            SAMessageProperties.CONTACT_RETENTION_DAYS.getValue());
        contactStore = new DbContactStore(DbConnectionManager::getConnection);
        known.load(contactStore);
        configureSources();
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

        Consumer<Packet> router = packet -> XMPPServer.getInstance().getPacketRouter().route(packet);
        retryQueue = new MeshRetryQueue(egress::retransmit, router, System::currentTimeMillis);
        readTracker = new XmppReadTracker(egress::transmitReceipt, router, System::currentTimeMillis);
        configureDelivery();
        held = new HeldMessages(router, System::currentTimeMillis);
        held.configure(SAMessageProperties.HOLD_MESSAGES_HOURS.getValue());
        held.load(contactStore);
        egress.setRetryQueue(retryQueue);
        egress.setOnlineUsers(this::onlineLocalUsers);
        ingress.setRetryQueue(retryQueue);
        configureRelayedIdentities();

        // ATAK answers a one-to-one message over TCP, to the endpoint our contact beacon advertises.
        unicast = new UnicastCotServer(this);

        contactBeacon = new MeshContactBeacon(transport, negotiator, egress, loopGuard);
        contactBeacon.setUnicastServer(unicast);
        contactBeacon.setRoomOccupants(this::usersInBridgedRooms);
        configureContactBeacon();

        // Built before the component starts: a probe answered without it reports every contact as gone.
        directMessages = new DirectMessageBridge(contacts, egress, injector, rosterGroup, contactBeacon);
        directMessages.setDeliveryAssurance(retryQueue, readTracker);
        retryQueue.setSenderRefresher(directMessages::refreshSender);
        directMessages.setKnownContacts(known, held);
        ingress.setDirect(directMessages);
        egress.indexUsers();

        // Tells clients such as TAKconvo which operators there are and the address of each.
        contactFeed = new MeshContactFeed(contacts, known, injector::component, router,
            jid -> SessionManager.getInstance().getSession(jid) != null,
            SAMessageManager::mayReadContactFeed, SAMessageProperties.CONTACT_FEED::getValue);
        contactFeed.setBridgeUidPrefix(SAMessageProperties.UID_PREFIX.getValue());
        injector.setContactFeed(contactFeed);

        // Before the MUC listener, which asks the injector on every room event whether a JID is ours.
        injector.start(SAMessageProperties.MESH_SUBDOMAIN.getValue(), directMessages,
            SAMessageProperties.MESH_NICKNAME_SUFFIX.getValue());
        contactFeed.settingsChanged();

        // Before the roster group starts, which keeps exactly the contacts this bridge says belong.
        presenceBridge = new MeshPresenceBridge(bindings, contacts, injector, rosterGroup, known);
        rosterGroup.setFence(injector::withoutOccupant);
        startRosterSharing();
        contacts.addListener(presenceBridge);
        contacts.addListener(new BackOnAir());
        known.addListener(presenceBridge);
        known.addListener(this::onForgotten);
        contacts.addListener(contactFeed);
        known.addListener(contactFeed);

        // Before the MUC listener, which runs its roster work on this thread rather than Openfire's.
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "samessage-scheduler");
            t.setDaemon(true);
            return t;
        });

        configureFirstMessageDelay();
        // A second's changes go to subscribers as one push; without the scheduler they go at once.
        contactFeed.setDelayer((millis, task) -> scheduler.schedule(task, millis, TimeUnit.MILLISECONDS));

        mucListener = new MucEventBridge(bindings, defaults, egress, presenceBridge, contactBeacon,
            injector, scheduler);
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
        // Presence while the domain is still ours to send from, then the occupants, then the roster
        // group: emptying the group while they are still in rooms can send Openfire's MUC into
        // endless recursion (see MucInjector.withoutOccupant).
        stopStep("withdraw mesh presence", () -> {
            if (presenceBridge != null) presenceBridge.withdrawPresence();
        });
        stopStep("withdraw mesh occupants from their rooms", injector::stop);
        stopStep("empty the shared contact-list group", rosterGroup::stop);
        stopTransport();
        stopStep("store the known mesh contacts", () -> known.flush(contacts));
        stopStep("drop the contact-list subscribers", () -> {
            if (contactFeed != null) contactFeed.clear();
        });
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

    /** This server's users, and of those only the groups the contact feed is limited to. */
    static boolean mayReadContactFeed(JID user) {
        if (user == null || user.getNode() == null) return false;
        try {
            if (!XMPPServer.getInstance().isLocal(user)) return false;
        } catch (RuntimeException e) {
            return false;
        }
        return MeshRosterGroup.inAudience(SAMessageProperties.CONTACT_FEED_VISIBLE_TO.getValue(), user);
    }

    /** The contact-list feed for XMPP clients; null before the bridge has started. */
    public MeshContactFeed getContactFeed() {
        return contactFeed;
    }

    /** Brings the shared contact-list group in line with the setting and the mesh, or empties it. */
    private void startRosterSharing() {
        if (!SAMessageProperties.ROSTER_SHARING.getValue()) {
            rosterGroup.stop();
            return;
        }
        rosterGroup.start(SAMessageProperties.ROSTER_GROUP.getValue(),
            SAMessageProperties.ROSTER_VISIBLE_TO.getValue(), presenceBridge.rosterJids());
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

        // The port serves only contacts whose beacon names it: announced users, and relayed operators
        // users send as, whose copied beacons do. It is opened only when either can happen.
        if (SAMessageProperties.MESH_PRESENCE.getValue() || relayedRepliesWanted()) startUnicastListener();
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
        schedule("broadcast the TAK protocol announcement", this::announce, 2, announceSeconds);
        schedule("sweep expired mesh contacts", contacts::sweep, SWEEP_INTERVAL_SECONDS, SWEEP_INTERVAL_SECONDS);
        schedule("beacon announced contacts onto the mesh", contactBeacon::beacon,
            CONTACT_BEACON_INTERVAL_SECONDS, CONTACT_BEACON_INTERVAL_SECONDS);
        schedule("retransmit messages awaiting a read receipt", retryQueue::tick,
            RETRY_TICK_SECONDS, RETRY_TICK_SECONDS);
        schedule("redeliver returned messages to XMPP users", readTracker::sweep,
            READ_SWEEP_SECONDS, READ_SWEEP_SECONDS);
        schedule("store the known mesh contacts", () -> known.flush(contacts),
            KNOWN_FLUSH_SECONDS, KNOWN_FLUSH_SECONDS);
        schedule("forget mesh contacts off the air past the retention period", () -> known.sweep(this::isOnAir),
            RETENTION_SWEEP_SECONDS, RETENTION_SWEEP_SECONDS);
        schedule("send messages held for operators back on the air", () -> {
            held.release();
            held.expire();
        }, HELD_TICK_SECONDS, HELD_TICK_SECONDS);
    }

    private void schedule(String what, Runnable task, long initialSeconds, long periodSeconds) {
        periodicTasks.add(scheduler.scheduleWithFixedDelay(guarded(what, task),
            initialSeconds, periodSeconds, TimeUnit.SECONDS));
    }

    /**
     * Wraps a periodic task so a failure is logged and the task runs again next time. An exception
     * escaping a scheduled task would cancel it for good, silently (CERT TPS03-J).
     */
    private static Runnable guarded(String what, Runnable task) {
        return () -> {
            try {
                task.run();
            } catch (RuntimeException | StackOverflowError e) {
                // A stack overflow, unlike other Errors, leaves the thread sound; Openfire's MUC can
                // recurse without end (see MucInjector.withoutOccupant).
                Log.warn("could not {}; the bridge continues and will retry on the next run", what, e);
            }
        };
    }

    /**
     * Applies the ignored senders and the TAK Servers, and removes contacts already heard from either,
     * so they leave rosters and rooms now rather than when their beacons go stale.
     */
    private void configureSources() {
        ignoredSources = parseSources(SAMessageProperties.IGNORED_SOURCES);
        takServers = parseSources(SAMessageProperties.TAK_SERVERS);
        SourcePolicy policy = new SourcePolicy(takServers, ignoredSources);
        sources = policy;

        // Forgotten as well, or they would stay in contact lists as operators off the air.
        List<String> excludedUids = new ArrayList<>();
        for (MeshContact c : contacts.all()) {
            if (c.source != null && policy.excludes(c.source)) excludedUids.add(c.uid);
        }
        if (excludedUids.isEmpty()) return;
        int removed = contacts.removeFrom(policy::excludes);
        for (String uid : excludedUids) known.forget(uid, this::isOnAir);
        Log.info("removed {} mesh contact(s) heard from TAK Servers {} or ignored senders {}",
            removed, takServers.entries(), ignoredSources.entries());
    }

    private static SourceFilter parseSources(SystemProperty<String> property) {
        SourceFilter filter = SourceFilter.parse(property.getValue());
        if (!filter.rejected().isEmpty()) {
            Log.warn("ignoring entries in {} that are not an IP address or subnet: {}",
                property.getKey(), LogSafe.text(String.join(", ", filter.rejected())));
        }
        return filter;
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

    /**
     * Applies the hold on a user's first private message, which waits for their beacon to settle, and
     * the same wait for messages held while their operator was off the air.
     */
    private void configureFirstMessageDelay() {
        int delay = SAMessageProperties.FIRST_MESSAGE_DELAY_MILLIS.getValue();
        directMessages.setFirstMessageDelay(scheduler, delay);
        held.wire(contacts::get, directMessages::releaseHeld, scheduler, delay);
    }

    /**
     * Applies the settings for operators off the air. Switched off, those off the air are forgotten
     * at once; switched on, the stored ones come back and everyone on the air is remembered.
     */
    private void configureKnownContacts() {
        boolean wasOn = known.isEnabled();
        boolean on = SAMessageProperties.KEEP_OFFLINE_CONTACTS.getValue();
        known.configure(on, SAMessageProperties.CONTACT_RETENTION_DAYS.getValue());
        if (wasOn && !on) {
            known.disable(this::isOnAir);
        } else if (!wasOn && on) {
            known.load(contactStore);
            // Loading tells no listener, and clients following the feed do not know these operators.
            if (contactFeed != null) contactFeed.resendAll();
        }
        held.configure(SAMessageProperties.HOLD_MESSAGES_HOURS.getValue());
    }

    /** Whether an operator's beacon is current. */
    public boolean isOnAir(String uid) {
        return contacts.get(uid) != null;
    }

    /** Whether a message to this operator is worth transmitting now: always, unless they are known to be away. */
    private boolean reachable(String uid) {
        return !known.isEnabled() || isOnAir(uid);
    }

    /** A forgotten operator's held messages go back to their senders, and their retries stop. */
    private void onForgotten(KnownContact contact) {
        held.returnAll(contact.uid, "not delivered: " + contact.displayName()
            + " was forgotten before coming back on the air");
        retryQueue.forget(contact.uid);
    }

    /** An operator back on the air gets what waited for them, and what they had not yet acknowledged. */
    private final class BackOnAir implements MeshContactRegistry.Listener {
        @Override
        public void onContactAppeared(MeshContact contact) {
            retryQueue.resume(contact.uid);
            if (held.hasHeld(contact.uid)) held.requestRelease(0);
        }

        @Override
        public void onContactUpdated(MeshContact contact, String previousCallsign, String previousTeam) {
        }

        @Override
        public void onContactExpired(MeshContact contact) {
        }
    }

    /** Applies the receipt and retransmit settings. */
    private void configureDelivery() {
        retryQueue.configure(
            SAMessageProperties.RETRY_UNTIL_READ.getValue(),
            SAMessageProperties.RETRY_ROOM_MESSAGES.getValue(),
            SAMessageProperties.RECEIPTS.getValue(),
            SAMessageProperties.RETRY_INTERVAL_SECONDS.getValue(),
            SAMessageProperties.RETRY_WINDOW_SECONDS.getValue());
        retryQueue.setOnAir(this::reachable, SAMessageProperties.HOLD_MESSAGES_HOURS.getValue());
        readTracker.setEnabled(SAMessageProperties.RECEIPTS.getValue());
    }

    /** Withdraws the announced contacts while there is still a socket to say so on, then stops the transport. */
    public synchronized void stopTransport() {
        stopTransport(true);
    }

    /**
     * Stops the periodic tasks and the transport.
     *
     * @param withdraw whether announced contacts are withdrawn first; not when they will be back on air at once
     */
    private synchronized void stopTransport(boolean withdraw) {
        for (ScheduledFuture<?> task : periodicTasks) {
            task.cancel(false);
        }
        periodicTasks.clear();
        if (withdraw) {
            stopStep("withdraw announced mesh contacts", () -> {
                if (contactBeacon != null) contactBeacon.withdrawAll();
            });
        }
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
        if (contactFeed != null) {
            contactFeed.setBridgeUidPrefix(SAMessageProperties.UID_PREFIX.getValue());
            contactFeed.settingsChanged();
        }
        startRosterSharing();
        contacts.setGraceSeconds(SAMessageProperties.CONTACT_STALE_GRACE_SECONDS.getValue());
        configureKnownContacts();
        loopGuard.configure(SAMessageProperties.UID_PREFIX.getValue(),
            SAMessageProperties.FLOW_TAG.getValue());
        configureSources();
        configureRelayedIdentities();
        negotiator.setProtocolVersion(SAMessageProperties.PROTOCOL_VERSION.getValue());
        negotiator.setAnnounceIntervalSeconds(SAMessageProperties.TAK_CONTROL_INTERVAL_SECONDS.getValue());
        egress.configure(SAMessageProperties.UID_PREFIX.getValue(),
            SAMessageProperties.FLOW_TAG.getValue(),
            SAMessageProperties.REMARKS_SOURCE_PREFIX.getValue(),
            SAMessageProperties.EGRESS_MAX_PER_MINUTE.getValue());
        configureContactBeacon();
        configureFirstMessageDelay();
        configureDelivery();

        // A save that keeps users announced must not withdraw them: an operator mid-conversation
        // would lose the contact, and with it the way to reply, until the user wrote again.
        boolean staysAnnounced = SAMessageProperties.ENABLED.getValue()
            && SAMessageProperties.MESH_PRESENCE.getValue();
        stopTransport(!staysAnnounced);
        if (SAMessageProperties.ENABLED.getValue()) startTransport();
        if (staysAnnounced && transportRunning) {
            scheduler.execute(guarded("re-announce contacts after a restart", contactBeacon::beacon));
        }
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
        // First, so a sender that is not bridged cannot sway the protocol version either.
        switch (sources.verdict(source)) {
            case TAK_SERVER -> {
                takServerFrames.incrementAndGet();
                learnRelayedIdentity(channel, frame, source);
                return;
            }
            case IGNORE -> {
                ignoredFrames.incrementAndGet();
                return;
            }
            case BRIDGE -> { }
        }
        negotiator.observe(frame);

        CotEvent event = frame.event();
        if (event == null) return;                    // a standalone version announcement

        if (channel == MulticastTransport.Channel.SA && event.isSituationalAwareness()) {
            if (!loopGuard.isOwnTraffic(event)) contacts.observe(event, source);
            return;
        }
        // Chat arriving on the SA group is still relayed: some setups use one group for both.
        if (event.isChat() || event.isChatReceipt()) {
            ingress.handle(event);
        }
    }

    /**
     * Learns the operator identity in a beacon from a TAK Server, which relays its users onto the mesh, and re-sends it with this bridge as reply address while a user converses as
     * that operator. The operator still does not become a contact.
     */
    private void learnRelayedIdentity(MulticastTransport.Channel channel, TakFrame.Decoded frame, InetAddress source) {
        if (channel != MulticastTransport.Channel.SA || !SAMessageProperties.RELAYED_IDENTITIES.getValue()) return;
        CotEvent event = frame.event();
        // A TAK Server subscribed to the mesh may relay our own users' beacons back to us.
        if (event == null || loopGuard.isOwnTraffic(event)) return;
        if (relayed.observe(event, source) && contactBeacon != null) contactBeacon.onRelayedBeacon(event);
    }

    /**
     * Lets users send as the operators a TAK Server relays, while that is switched on and a TAK Server
     * is listed; identities relayed by an address no longer listed are forgotten.
     */
    private void configureRelayedIdentities() {
        SourceFilter filter = takServers;
        boolean on = SAMessageProperties.RELAYED_IDENTITIES.getValue() && !filter.isEmpty();
        if (on) {
            relayed.retainFrom(filter::matches);
        } else {
            relayed.clear();
        }
        egress.setRelayedIdentities(on ? relayed : null);
    }

    /** Whether users may send as relayed operators, whose replies then come to the reply listener. */
    private boolean relayedRepliesWanted() {
        return SAMessageProperties.RELAYED_IDENTITIES.getValue() && !takServers.isEmpty();
    }

    /** The operator identities learned from TAK Servers, most recently heard first; empty while off. */
    public List<RelayedIdentities.Identity> relayedIdentities() {
        return relayed.all();
    }

    /** The XMPP user a relayed operator's messages reach now; null if none. */
    public JID relayedUserFor(String uid) {
        return egress == null ? null : egress.relayedUserFor(uid);
    }

    /**
     * Deletes one operator learned from a TAK Server and stops re-sending their beacon; false if no
     * operator had this UID. The operator is learned again at their next relayed beacon.
     */
    public boolean forgetRelayedIdentity(String uid) {
        boolean known = relayed.forget(uid) != null;
        egress.forgetRelayed(uid);
        boolean copying = contactBeacon != null && contactBeacon.stopCopying(uid);
        return known || copying;
    }

    /** Whether the mesh reaches this relayed operator through the bridge right now. */
    public boolean relayedThroughBridge(String uid) {
        return contactBeacon != null && contactBeacon.isCopying(uid);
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

    /** The ignored senders in effect, entries the setting could not parse, and how many frames were dropped. */
    public IgnoredSourceStats ignoredSourceStats() {
        SourceFilter filter = ignoredSources;
        return new IgnoredSourceStats(filter.entries(), filter.rejected(), ignoredFrames.get());
    }

    public record IgnoredSourceStats(List<String> entries, List<String> rejected, long framesIgnored) {
    }

    /** The TAK Servers in effect, entries the setting could not parse, and how many frames they sent. */
    public IgnoredSourceStats takServerStats() {
        SourceFilter filter = takServers;
        return new IgnoredSourceStats(filter.entries(), filter.rejected(), takServerFrames.get());
    }

    /** Announced-contact counters for the admin console. */
    public MeshContactBeacon.Stats contactBeaconStats() {
        return contactBeacon == null
            ? new MeshContactBeacon.Stats(false, 0, 0, "", null, 0, 0)
            : contactBeacon.stats();
    }

    /** Announces or withdraws room occupants now, after a binding changed, rather than at the next sweep. */
    public void syncRoomPresence() {
        if (contactBeacon != null) contactBeacon.syncRooms();
    }

    /** This server's users in every room that relays onto the mesh: the room-presence beacon's source. */
    /** Bare JIDs of the users signed in to this server now. */
    private Set<JID> onlineLocalUsers() {
        Set<JID> users = new HashSet<>();
        for (ClientSession session : SessionManager.getInstance().getSessions()) {
            JID address = session.getAddress();
            if (address != null && address.getNode() != null) users.add(address.asBareJID());
        }
        return users;
    }

    private Set<JID> usersInBridgedRooms() {
        Set<JID> users = new HashSet<>();
        for (RoomBinding binding : bindings.all()) {
            if (binding.egressActive()) users.addAll(injector.localUsersIn(binding.roomJid));
        }
        return users;
    }

    /** Held-message counters for the admin console. */
    public HeldMessages.Stats heldStats() {
        return held == null ? new HeldMessages.Stats(0, 0, 0, 0) : held.stats();
    }

    /** How many messages wait for one operator. */
    public int heldFor(String uid) {
        return held == null ? 0 : held.count(uid);
    }

    /** Forgets one operator who is off the air; false if they are on the air or unknown. */
    public boolean forgetContact(String uid) {
        return known.forget(uid, this::isOnAir);
    }

    /** Forgets every operator who is off the air; returns how many. */
    public int forgetOffAirContacts() {
        return known.forgetAll(c -> true, this::isOnAir);
    }

    public KnownContacts getKnownContacts() {
        return known;
    }

    /** Retransmit counters for the admin console. */
    public MeshRetryQueue.Stats retryStats() {
        return retryQueue == null ? new MeshRetryQueue.Stats(0, 0, 0, 0, 0) : retryQueue.stats();
    }

    /** Receipt counters for messages delivered to XMPP users, for the admin console. */
    public XmppReadTracker.Stats readStats() {
        return readTracker == null ? new XmppReadTracker.Stats(0, 0, 0, 0, 0, 0) : readTracker.stats();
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
