package com.igniterealtime.openfire.plugin.samessage.bridge;

import com.igniterealtime.openfire.plugin.samessage.cot.XmlText;
import com.igniterealtime.openfire.plugin.samessage.mesh.KnownContact;
import com.igniterealtime.openfire.plugin.samessage.mesh.KnownContacts;
import com.igniterealtime.openfire.plugin.samessage.mesh.MeshContact;
import com.igniterealtime.openfire.plugin.samessage.mesh.MeshContactRegistry;
import org.dom4j.DocumentHelper;
import org.dom4j.Element;
import org.dom4j.QName;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.xmpp.packet.IQ;
import org.xmpp.packet.JID;
import org.xmpp.packet.Packet;
import org.xmpp.packet.PacketError;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Tells XMPP clients which mesh operators the bridge knows and the address each one is reached at,
 * so a client that also sees those operators as ATAK contacts (TAKconvo, through a TAK Server) can
 * attach the XMPP address to them. Served by the mesh component under {@link #NS}:
 * <ul>
 *   <li>{@code <iq type='get'><contacts xmlns='NS' ver=''/></iq>} answers with the list, or only what
 *       changed since {@code ver}; {@code <contact uid=''/>} or {@code <contact callsign=''/>}
 *       children make it a lookup of those operators instead.</li>
 *   <li>{@code <iq type='set'><subscribe xmlns='NS' ver=''/></iq>} answers the same way and then pushes
 *       changes to that client resource as {@code <iq type='set'><contacts push='true'>}, a second's
 *       changes at a time; {@code <unsubscribe/>} stops it. A subscription also ends with the
 *       client's session, or when a push comes back as an error.</li>
 * </ul>
 * Every answer and push carries {@code ver}; one that holds only changes also carries
 * {@code since}, and one without {@code since} is the complete list. Versions increase across
 * restarts, because the first one is taken from the clock.
 * The specification for client developers is {@code docs/takconvo-mesh-contacts.md}.
 */
public class MeshContactFeed implements MeshContactRegistry.Listener, KnownContacts.Listener {

    private static final Logger Log = LoggerFactory.getLogger(MeshContactFeed.class);

    /** The protocol namespace. Private to this plugin, hence the experimental {@code x-} URN. */
    public static final String NS = "urn:x-samessage:mesh-contacts:0";

    /** Most client resources pushed to at once; more are refused rather than letting a server's worth pile up. */
    static final int MAX_SUBSCRIBERS = 1000;

    /** Prefix of the stanza ids of our pushes, so their answers can be told from anything else. */
    static final String PUSH_ID_PREFIX = "samessage-contacts-";

    /** How long changes are gathered into one push, so a mesh coming up wakes a phone once, not per operator. */
    static final long BATCH_MILLIS = 1000;

    /** Most operators in one push; a bigger batch goes out as a chain of pushes. */
    static final int MAX_PER_PUSH = 100;

    /**
     * Most operators whose latest change is kept for answering "what changed since". Above the live
     * and remembered limits together, so only operators removed long ago fall out of it.
     */
    static final int MAX_JOURNAL = 4000;

    static final String STATUS_ON_AIR = "on-air";
    static final String STATUS_OFF_AIR = "off-air";
    static final String STATUS_REMOVED = "removed";

    /** Runs a task after a delay; here, the push that sends a second's gathered changes. */
    @FunctionalInterface
    public interface Delayer {
        void after(long millis, Runnable task);
    }

    /** One operator's latest change: the version it was given and the {@code <contact/>} that describes it. */
    private record Change(long ver, Element contact) { }

    /** One operator as the feed describes them. */
    record Entry(String uid, String callsign, String team, String role, boolean onAir, long lastSeen) { }

    private final MeshContactRegistry contacts;
    private final KnownContacts known;
    private final Supplier<MeshComponent> component;
    private final Consumer<Packet> router;
    private final Predicate<JID> online;
    private final Predicate<JID> mayUse;
    private final BooleanSupplier enabled;

    /** Client resources (full JIDs) that subscribed, and when. */
    private final Map<JID, Long> subscribers = new ConcurrentHashMap<>();
    private final AtomicLong pushSequence = new AtomicLong();
    private final AtomicLong pushes = new AtomicLong();

    /** Guards the version state and the journal. Never held while routing. */
    private final Object lock = new Object();

    /** Held while pushes are built and routed, so two batches never reach a client out of order. */
    private final Object sending = new Object();

    /** The latest version handed out. */
    private long version;

    /** The oldest version a "since" can be answered from; anything older gets the complete list. */
    private long floor;

    /** The version the last push brought subscribers up to. */
    private long lastPushed;

    /** Each operator's latest change, oldest first; an operator that changes again moves to the end. */
    private final LinkedHashMap<String, Change> journal = new LinkedHashMap<>();

    /** Set while a push is scheduled, so a burst of changes schedules one. */
    private boolean pushPending;

    /** Set when subscribers must get the complete list but the feed was off; sent once it is on again. */
    private boolean completeOwed;

    private volatile Delayer delayer;

    /** What the UIDs of XMPP users announced on the mesh start with, so clients can leave them out. */
    private volatile String bridgeUidPrefix = "OPENFIRE.";

    /** The address domain and suffix clients were last told about; null before the first {@link #settingsChanged}. */
    private String shownDomain;
    private String shownSuffix;

    /**
     * @param contacts  the operators on the air
     * @param known     the operators remembered while off the air; may be null
     * @param component the mesh component, which owns the addresses; null while it is not registered
     * @param router    sends pushes
     * @param online    whether a client resource still has a session, checked before each push
     * @param mayUse    whether a user may read the list at all
     * @param enabled   whether the feed is switched on
     */
    public MeshContactFeed(MeshContactRegistry contacts, KnownContacts known,
                           Supplier<MeshComponent> component, Consumer<Packet> router,
                           Predicate<JID> online, Predicate<JID> mayUse, BooleanSupplier enabled) {
        this.contacts = Objects.requireNonNull(contacts);
        this.known = known;
        this.component = Objects.requireNonNull(component);
        this.router = Objects.requireNonNull(router);
        this.online = Objects.requireNonNull(online);
        this.mayUse = Objects.requireNonNull(mayUse);
        this.enabled = Objects.requireNonNull(enabled);
        // From the clock, in microseconds: later than any version a previous run handed out, so a
        // client's stored version is never mistaken for one of this run's.
        long first = System.currentTimeMillis() * 1000;
        this.version = first;
        this.floor = first;
        this.lastPushed = first;
    }

    /** Gathers changes for {@link #BATCH_MILLIS} before pushing them; null pushes each change at once. */
    public void setDelayer(Delayer delayer) {
        this.delayer = delayer;
    }

    /** The configured UID prefix; the bridge's own UIDs are that, a dot, and a hash. */
    public void setBridgeUidPrefix(String uidPrefix) {
        this.bridgeUidPrefix = uidPrefix + ".";
    }

    /** Whether disco#info should list {@link #NS} for this asker: on, and the asker may use it. */
    public boolean advertisedTo(JID asker) {
        return enabled.getAsBoolean() && asker != null && mayUse.test(asker);
    }

    public int subscriberCount() {
        return subscribers.size();
    }

    public long pushCount() {
        return pushes.get();
    }

    long version() {
        synchronized (lock) {
            return version;
        }
    }

    /** Forgets every subscriber; their clients subscribe again when they next connect. */
    public void clear() {
        subscribers.clear();
    }

    // ---- requests ----

    /** Answers a get or set in {@link #NS} addressed to the component itself. */
    public IQ handle(IQ iq) {
        IQ reply = IQ.createResultIQ(iq);
        Element child = iq.getChildElement();
        if (!enabled.getAsBoolean()) {
            return error(reply, child, PacketError.Condition.service_unavailable, PacketError.Type.cancel,
                "the mesh contact list is switched off on this server");
        }
        if (iq.getFrom() == null || !mayUse.test(iq.getFrom())) {
            return error(reply, child, PacketError.Condition.forbidden, PacketError.Type.auth,
                "the mesh contact list is for this server's users who are allowed to see it");
        }

        String name = child.getName();
        if (iq.getType() == IQ.Type.get && "contacts".equals(name)) {
            reply.setChildElement(child.elements("contact").isEmpty()
                ? answer(child.attributeValue("ver")) : lookup(child));
        } else if (iq.getType() == IQ.Type.set && "subscribe".equals(name)) {
            JID subscriber = iq.getFrom();
            if (subscriber.getResource() == null) {
                return error(reply, child, PacketError.Condition.bad_request, PacketError.Type.modify,
                    "subscribe from the client resource that is to receive the pushes");
            }
            if (!subscribers.containsKey(subscriber) && subscribers.size() >= MAX_SUBSCRIBERS) {
                // Ended sessions are otherwise only noticed by a push, which a quiet mesh never causes.
                subscribers.keySet().removeIf(s -> !online.test(s));
            }
            if (!subscribers.containsKey(subscriber) && subscribers.size() >= MAX_SUBSCRIBERS) {
                return error(reply, child, PacketError.Condition.resource_constraint, PacketError.Type.wait,
                    "too many clients are subscribed to the mesh contact list");
            }
            subscribers.put(subscriber, System.currentTimeMillis());
            Log.debug("{} subscribed to the mesh contact list", subscriber);
            reply.setChildElement(answer(child.attributeValue("ver")));
        } else if (iq.getType() == IQ.Type.set && "unsubscribe".equals(name)) {
            subscribers.remove(iq.getFrom());
        } else {
            return error(reply, child, PacketError.Condition.bad_request, PacketError.Type.modify,
                "expected a get of <contacts/> or a set of <subscribe/> or <unsubscribe/>");
        }
        return reply;
    }

    /**
     * Takes the answer to one of our pushes. An error means the client is gone or does not want them,
     * so it is unsubscribed.
     *
     * @return true if the IQ answered one of our pushes
     */
    public boolean onResponse(IQ iq) {
        String id = iq.getID();
        if (id == null || !id.startsWith(PUSH_ID_PREFIX)) return false;
        if (iq.getType() == IQ.Type.error && iq.getFrom() != null && subscribers.remove(iq.getFrom()) != null) {
            Log.debug("{} refused a mesh contact push ({}); unsubscribed it", iq.getFrom(),
                iq.getError() == null ? "no reason" : iq.getError().getCondition());
        }
        return true;
    }

    private static IQ error(IQ reply, Element child, PacketError.Condition condition,
                            PacketError.Type type, String text) {
        if (child != null) reply.setChildElement(child.createCopy());
        reply.setError(new PacketError(condition, type, text));
        return reply;
    }

    /**
     * What changed since the client's version, when the journal still covers it; otherwise the
     * complete list. The version is read before the list is built, so a change racing the answer is
     * pushed again rather than missed: every {@code <contact/>} is a whole state, safe to apply twice.
     */
    Element answer(String clientVersion) {
        Long since = parse(clientVersion);
        long current;
        synchronized (lock) {
            current = version;
            if (since != null && since >= floor && since <= version) {
                Element delta = root(null);
                delta.addAttribute("ver", Long.toString(version));
                delta.addAttribute("since", Long.toString(since));
                for (Change change : journal.values()) {
                    if (change.ver() > since) delta.add(change.contact().createCopy());
                }
                return delta;
            }
        }
        return complete(current);
    }

    /** The complete list, labelled with a version no later than the state it shows. */
    private Element complete(long ver) {
        Element answer = root(null);
        answer.addAttribute("ver", Long.toString(ver));
        MeshComponent c = component.get();
        if (c == null) return answer;
        for (Entry entry : entries()) {
            answer.add(describe(c, entry, entry.onAir() ? STATUS_ON_AIR : STATUS_OFF_AIR, null));
        }
        return answer;
    }

    /** A lookup of some operators by UID or callsign. No version: it is not the whole list. */
    private Element lookup(Element request) {
        List<String> uids = new ArrayList<>();
        List<String> callsigns = new ArrayList<>();
        for (Element wanted : request.elements("contact")) {
            String uid = wanted.attributeValue("uid");
            String callsign = wanted.attributeValue("callsign");
            if (uid != null && !uid.isBlank()) uids.add(uid);
            if (callsign != null && !callsign.isBlank()) callsigns.add(callsign.strip());
        }

        Element answer = root(null);
        MeshComponent c = component.get();
        if (c == null) return answer;
        for (Entry entry : entries()) {
            if (!uids.contains(entry.uid())
                && callsigns.stream().noneMatch(cs -> cs.equalsIgnoreCase(entry.callsign()))) continue;
            answer.add(describe(c, entry, entry.onAir() ? STATUS_ON_AIR : STATUS_OFF_AIR, null));
        }
        return answer;
    }

    private static Long parse(String value) {
        if (value == null || value.isBlank()) return null;
        try {
            return Long.parseLong(value.strip());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** Everyone on the air, then everyone remembered off it, once each. */
    List<Entry> entries() {
        Map<String, Entry> byUid = new LinkedHashMap<>();
        for (MeshContact m : contacts.all()) {
            byUid.put(m.uid, live(m, true));
        }
        if (known != null) {
            for (KnownContact k : known.all()) {
                byUid.putIfAbsent(k.uid, new Entry(k.uid, k.displayName(), k.team(), k.role(), false, k.lastSeen()));
            }
        }
        return new ArrayList<>(byUid.values());
    }

    private static Entry live(MeshContact m, boolean onAir) {
        return new Entry(m.uid, m.displayName(), m.team, m.role, onAir, m.lastSeen);
    }

    /** A {@code <contacts/>} carrying the component's domain and suffix; {@code push="true"} on pushes. */
    private Element root(String push) {
        Element root = DocumentHelper.createElement(QName.get("contacts", NS));
        if (push != null) root.addAttribute("push", push);
        MeshComponent c = component.get();
        if (c != null) {
            root.addAttribute("domain", c.domain());
            root.addAttribute("suffix", c.nicknameSuffix());
        }
        root.addAttribute("bridge-uid-prefix", XmlText.clean(bridgeUidPrefix));
        return root;
    }

    /**
     * One {@code <contact/>}: the CoT UID, callsign, the name Openfire shows, and the address to send
     * to. {@code jid} is bare; {@code resource} identifies the operator and does not change with
     * their callsign. Mesh text is cleaned here too, since operators stored by an earlier version may
     * hold characters that would break the client's stream.
     */
    static Element describe(MeshComponent c, Entry entry, String status, String previousJid) {
        Element e = DocumentHelper.createElement(QName.get("contact", NS));
        e.addAttribute("uid", XmlText.clean(entry.uid()));
        JID jid = c.jidFor(entry.uid(), entry.callsign());
        e.addAttribute("jid", jid.toBareJID());
        e.addAttribute("resource", jid.getResource());
        if (previousJid != null && !previousJid.equals(jid.toBareJID())) e.addAttribute("previous-jid", previousJid);
        e.addAttribute("status", status);
        if (STATUS_REMOVED.equals(status)) return e;

        if (entry.callsign() != null) {
            String callsign = XmlText.clean(entry.callsign());
            e.addAttribute("callsign", callsign);
            String suffix = c.nicknameSuffix();
            e.addAttribute("name", suffix == null || suffix.isBlank() ? callsign : callsign + suffix);
        }
        if (entry.team() != null) e.addAttribute("team", XmlText.clean(entry.team()));
        if (entry.role() != null) e.addAttribute("role", XmlText.clean(entry.role()));
        if (entry.lastSeen() > 0) {
            e.addAttribute("last-seen", Instant.ofEpochMilli(entry.lastSeen()).truncatedTo(ChronoUnit.SECONDS).toString());
        }
        return e;
    }

    // ---- changes ----

    @Override
    public void onContactAppeared(MeshContact contact) {
        record(live(contact, true), null);
    }

    @Override
    public void onContactUpdated(MeshContact contact, String previousCallsign, String previousTeam) {
        MeshComponent c = component.get();
        String previousJid = c == null || previousCallsign == null ? null
            : c.jidFor(contact.uid, previousCallsign).toBareJID();
        record(live(contact, true), previousJid);
    }

    /** Off the air: still reachable, messages wait for them, if they are remembered; otherwise gone. */
    @Override
    public void onContactExpired(MeshContact contact) {
        record(live(contact, false), null);
    }

    @Override
    public void onContactForgotten(KnownContact contact) {
        // Forgotten while on the air changes nothing a client sees.
        if (contacts.get(contact.uid) != null) return;
        record(new Entry(contact.uid, contact.displayName(), contact.team(), contact.role(), false, contact.lastSeen()),
            null);
    }

    /**
     * Gives a change the next version, keeps it as the operator's latest, and schedules a push. The
     * status is read here, under the lock, not taken from the event: beacons and expiry run on
     * different threads, so a late expiry could otherwise overwrite an operator's return.
     *
     * @param entry the operator as the event showed them, used if they are no longer on the air
     */
    private void record(Entry entry, String previousJid) {
        MeshComponent c = component.get();
        if (c == null) return;

        boolean schedule;
        synchronized (lock) {
            MeshContact live = contacts.get(entry.uid());
            String status = live != null ? STATUS_ON_AIR
                : known != null && known.contains(entry.uid()) ? STATUS_OFF_AIR : STATUS_REMOVED;
            Element contact = describe(c, live != null ? live(live, true) : entry, status, previousJid);
            version++;
            journal.remove(entry.uid());
            journal.put(entry.uid(), new Change(version, contact));
            while (journal.size() > MAX_JOURNAL) {
                Iterator<Change> oldest = journal.values().iterator();
                floor = oldest.next().ver();
                oldest.remove();
            }
            schedule = !pushPending;
            pushPending = true;
        }
        if (schedule) schedulePush();
    }

    private void schedulePush() {
        Delayer d = delayer;
        if (d == null) {
            pushChanges();
            return;
        }
        try {
            d.after(BATCH_MILLIS, this::pushChanges);
        } catch (RuntimeException e) {
            // No scheduler (the bridge is stopping): send now rather than lose the change.
            pushChanges();
        }
    }

    /**
     * Pushes every change since the last push, as one IQ or a chain of them that each start where the
     * previous one ended, or the complete list if that is owed. If the journal no longer reaches back
     * that far, the first push starts at its floor, which a client behind it sees as a gap and answers
     * by subscribing again. While the feed is off nothing is sent, and it all stays owed.
     */
    void pushChanges() {
        synchronized (sending) {
            List<Element> batches = new ArrayList<>();
            boolean all;
            long upToDate;
            synchronized (lock) {
                pushPending = false;
                if (!subscribers.isEmpty() && !enabled.getAsBoolean()) return;
                long since = Math.max(lastPushed, floor);
                all = completeOwed;
                upToDate = version;
                lastPushed = version;
                completeOwed = false;
                if (subscribers.isEmpty()) return;
                if (!all) batches = changesSince(since);
            }
            if (all) {
                Element complete = complete(upToDate);
                complete.addAttribute("push", "true");
                batches.add(complete);
            }
            batches.forEach(this::sendToSubscribers);
        }
    }

    /** The journal's changes after a version, sliced into chained pushes. Called with {@link #lock} held. */
    private List<Element> changesSince(long version) {
        List<Change> changes = new ArrayList<>();
        for (Change change : journal.values()) {
            if (change.ver() > version) changes.add(change);
        }
        List<Element> batches = new ArrayList<>();
        long since = version;
        for (int i = 0; i < changes.size(); i += MAX_PER_PUSH) {
            List<Change> slice = changes.subList(i, Math.min(changes.size(), i + MAX_PER_PUSH));
            long upTo = slice.get(slice.size() - 1).ver();
            Element batch = root("true");
            batch.addAttribute("ver", Long.toString(upTo));
            batch.addAttribute("since", Long.toString(since));
            slice.forEach(change -> batch.add(change.contact().createCopy()));
            batches.add(batch);
            since = upTo;
        }
        return batches;
    }

    /**
     * Follows a settings change. A new suffix renames everyone, so subscribers get the complete list
     * again; a new subdomain moves everyone to addresses on another component, which clients find
     * again by discovery, so the subscriptions, all to the old one, are dropped. If the feed was
     * switched back on, subscribers get what changed meanwhile. The first call only records what
     * clients are being told.
     */
    public void settingsChanged() {
        MeshComponent c = component.get();
        if (c == null) return;
        String domain = c.domain();
        String suffix = c.nicknameSuffix();

        boolean domainChanged;
        synchronized (lock) {
            boolean first = shownDomain == null;
            domainChanged = !first && !shownDomain.equals(domain);
            boolean suffixChanged = !first && !Objects.equals(shownSuffix, suffix);
            shownDomain = domain;
            shownSuffix = suffix;
            // Every address or name a client holds may be wrong.
            if (domainChanged || suffixChanged) startOver();
        }
        if (domainChanged) {
            Log.info("the mesh subdomain changed; {} contact-list subscriber(s) must find it again", subscribers.size());
            subscribers.clear();
        }
        pushChanges();
    }

    /** Sends subscribers the complete list, after the operators changed in a way no event reported. */
    public void resendAll() {
        synchronized (lock) {
            startOver();
        }
        pushChanges();
    }

    /** A new version no "since" reaches across, so everyone gets the complete list. Called with {@link #lock} held. */
    private void startOver() {
        version++;
        floor = version;
        journal.clear();
        completeOwed = true;
    }

    private void sendToSubscribers(Element contactsElement) {
        MeshComponent c = component.get();
        if (c == null) return;
        for (JID subscriber : new ArrayList<>(subscribers.keySet())) {
            if (!online.test(subscriber) || !mayUse.test(subscriber)) {
                subscribers.remove(subscriber);
                continue;
            }
            IQ iq = new IQ(IQ.Type.set);
            iq.setID(PUSH_ID_PREFIX + pushSequence.incrementAndGet());
            iq.setFrom(c.domain());
            iq.setTo(subscriber);
            iq.setChildElement(contactsElement.createCopy());
            try {
                router.accept(iq);
                pushes.incrementAndGet();
            } catch (RuntimeException e) {
                Log.debug("could not push a mesh contact change to {}", subscriber, e);
            }
        }
    }
}
