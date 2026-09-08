package com.igniterealtime.openfire.plugin.samessage.bridge;

import com.igniterealtime.openfire.plugin.samessage.mesh.MeshContact;
import org.dom4j.Element;
import org.jivesoftware.openfire.XMPPServer;
import org.jivesoftware.openfire.component.InternalComponentManager;
import org.jivesoftware.openfire.user.UserNameManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.xmpp.component.Component;
import org.xmpp.component.ComponentException;
import org.xmpp.component.ComponentManager;
import org.xmpp.packet.IQ;
import org.xmpp.packet.JID;
import org.xmpp.packet.Message;
import org.xmpp.packet.Packet;
import org.xmpp.packet.PacketError;
import org.xmpp.packet.Presence;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The XMPP domain that mesh operators live on — {@code mesh.<xmpp domain>} — so that an ATAK
 * operator with no account can still be a <em>real</em> MUC occupant.
 *
 * <h2>Why this exists</h2>
 * The bridge used to fake mesh operators: it built presence stanzas addressed to each connected
 * client and wrote them straight to their sessions. Clients rendered an occupant, but the server
 * had none — {@code room.getOccupants()} was empty of them, and nothing that reads server-side room
 * state could see a mesh contact at all. That broke the sister federation plugin, which propagates
 * a room's roster to peer servers by iterating exactly that collection, so ATAK operators were
 * invisible on every federated server.
 *
 * <p>A MUC occupant needs a JID the server can route <em>to</em>: MUC sends the roster, the
 * subject, every broadcast message and every presence update to each occupant's real address. An
 * unroutable address would leave Openfire attempting S2S to a domain that does not resolve. So the
 * plugin registers this component, which owns {@code mesh.<domain>} and answers for every JID
 * under it. Mesh contacts then join rooms for real, and everything that reads room state — MAM,
 * disco, federation, and anything written later — works without knowing this plugin exists.</p>
 *
 * <h2>Most of what it receives is discarded</h2>
 * That is the design, not an omission. The bridge's real inputs arrive over multicast, not XMPP,
 * and room traffic addressed to a mesh occupant is the room echoing back what the mesh already
 * sent — relaying it would loop. Four things are worth reading, and only four:
 *
 * <ul>
 *   <li>an <em>error</em>, which is how MUC reports a refused join — a nickname conflict, a
 *       members-only room, or a moderated room that will not grant voice;</li>
 *   <li>a <em>presence probe</em>, which is how a client asks whether a roster contact is on the
 *       air. Unanswered, a mesh contact shows in the contact list as permanently offline, which is
 *       worse than not being there at all;</li>
 *   <li>a <em>subscription request</em>, approved on sight — the contacts on a mesh segment are
 *       public to everyone on it, so there is nothing to withhold and nobody to ask;</li>
 *   <li>a <em>one-to-one message</em>, which is carried onto the radio as a directed GeoChat.</li>
 * </ul>
 */
public class MeshComponent implements Component {

    private static final Logger Log = LoggerFactory.getLogger(MeshComponent.class);

    private static final String NS_DISCO_INFO = "http://jabber.org/protocol/disco#info";
    private static final String NS_DISCO_ITEMS = "http://jabber.org/protocol/disco#items";
    private static final String NS_VCARD = "vcard-temp";

    /**
     * How long someone who asked after a mesh contact is remembered, so that later changes can be
     * pushed to them. Refreshed on every probe, and clients probe their roster on each login, so
     * the practical effect is "everyone who has been online recently".
     */
    private static final long INTEREST_TTL_MILLIS = 30 * 60 * 1000L;

    /** Above this, presence pushes stop rather than growing without bound on a large server. */
    private static final int MAX_INTERESTED = 5000;

    private final String subdomain;

    /**
     * Bare JIDs that have asked about a mesh contact, and when they last asked.
     *
     * <p>Openfire probes a shared-group contact both when a user logs in and when the contact is
     * added to a live roster, so answering probes covers a contact <em>appearing</em>. It does not
     * cover one <em>going away</em>: nothing probes for that, so the departure has to be pushed,
     * and this is the list of people to push it to. Entries expire rather than being tracked
     * exactly, because a stale one costs a dropped stanza and a missing one costs a contact stuck
     * online forever.</p>
     */
    private final Map<JID, Long> interested = new ConcurrentHashMap<>();

    private volatile String domain;
    private volatile boolean registered;
    private volatile MeshDirectory directory;
    private volatile String nicknameSuffix = "-mesh";

    public MeshComponent(String subdomain) {
        // Lower-cased because JID domains are: an admin who sets "Mesh" would otherwise get a
        // component on mesh.example.org while isMeshJid compared against "Mesh.example.org" and
        // matched nothing — the bridge would then relay its own traffic straight back to the mesh.
        this.subdomain = subdomain == null || subdomain.isBlank()
            ? "mesh" : subdomain.strip().toLowerCase(Locale.ROOT);
    }

    // ── lifecycle ───────────────────────────────────────────────────────────────

    /**
     * Claims the subdomain. Failure is not fatal to the plugin — the bridge still relays messages,
     * it just cannot represent mesh operators as occupants — so this reports rather than throws.
     *
     * @return true if the domain is ours
     */
    public boolean register() {
        if (registered) return true;
        try {
            InternalComponentManager.getInstance().addComponent(subdomain, this);
            registered = true;
            // Openfire asks this whenever it needs a human-readable name for one of our JIDs, which
            // is what puts the callsign — rather than the address — in a contact list.
            UserNameManager.addUserNameProvider(domain(), this::nicknameFor);
            Log.info("mesh occupants will appear on {}", domain());
            return true;
        } catch (ComponentException e) {
            // Overwhelmingly likely cause: something else already owns the subdomain. Naming the
            // property to change is more use than the stack trace.
            Log.error("could not register the mesh component on '{}.{}' — mesh operators will not "
                + "appear in room rosters. Set plugin.samessage.meshSubdomain to a free subdomain.",
                subdomain, serverDomain(), e);
            return false;
        }
    }

    public void unregister() {
        if (!registered) return;
        registered = false;
        try {
            UserNameManager.removeUserNameProvider(domain());
        } catch (Exception e) {
            Log.debug("could not remove the name provider for {}: {}", domain(), e.getMessage());
        }
        try {
            // The two-argument form is the hot-reload-safe one: it is a no-op if another
            // incarnation of this plugin has already claimed the subdomain, where the
            // single-argument form would tear down whatever is currently registered.
            InternalComponentManager.getInstance().removeComponent(subdomain, this);
        } catch (Exception e) {
            Log.warn("could not unregister the mesh component on {}: {}", domain(), e.getMessage());
        }
    }

    public boolean isRegistered() {
        return registered;
    }

    // ── what an operator is called in Openfire ──────────────────────────────────

    /** Sets the text appended to every callsign; empty means the callsign alone. */
    public void setNicknameSuffix(String suffix) {
        this.nicknameSuffix = suffix == null ? "" : suffix;
    }

    /**
     * The name Openfire shows for a mesh address: the operator's callsign, plus the configured
     * suffix.
     *
     * <p>Taken from the live contact rather than from the address, because the address is a lossy
     * derivation of the callsign — "Alpha 1" becomes {@code alpha-1@mesh...} — and showing the node
     * would present operators under a name they never chose. Falls back to that node for a contact
     * that has gone off the air, so a name is always produced: this feeds contact lists, and
     * returning null there leaves a blank entry.</p>
     */
    String nicknameFor(JID meshJid) {
        MeshDirectory current = directory;
        MeshContact contact = current == null ? null : current.lookup(meshJid);

        String callsign = contact != null ? contact.displayName() : meshJid.getNode();
        if (callsign == null || callsign.isBlank()) return meshJid.toBareJID();

        String suffix = nicknameSuffix;
        return suffix == null || suffix.isBlank() ? callsign : callsign + suffix;
    }

    /**
     * Supplies the two things the component cannot work out on its own: who is behind an address,
     * and how to get a message onto the radio. Null until the bridge sets it, and every path that
     * uses it tolerates that.
     */
    public void setDirectory(MeshDirectory directory) {
        this.directory = directory;
    }

    // ── identity ────────────────────────────────────────────────────────────────

    /** The full component domain, {@code mesh.example.org}. */
    public String domain() {
        String current = domain;
        if (current == null) {
            current = subdomain + "." + serverDomain();
            domain = current;
        }
        return current;
    }

    public String subdomain() {
        return subdomain;
    }

    /** Longest node this will produce. Well inside the 1023-byte limit; short enough to read. */
    private static final int MAX_NODE = 60;

    /** Hex digits of UID hash appended when the readable form had to be altered. */
    private static final int HASH_LENGTH = 8;

    /**
     * The routable full JID a mesh contact occupies rooms under:
     * {@code <callsign>@mesh.example.org/<uid hash>}, e.g. {@code blazer@mesh.example.org/4f2a91c7}.
     *
     * <h2>Why the callsign is the node and the UID is the resource</h2>
     * The bare JID is what a person sees — clients show an occupant's real address in a
     * non-anonymous room, and it is what archived messages attribute to. A callsign is the name an
     * operator actually goes by; a WinTAK machine SID
     * ({@code s-1-5-21-3930077077-2944213393-...}) says nothing to anyone reading a roster.
     *
     * <p>But a callsign is chosen by its operator, so it is neither unique nor fixed, and identity
     * built on it alone breaks in two ways: two operators both called BLAZER would share one full
     * JID, which MUC reads as one user on two clients and collapses into a single occupant with a
     * shared message history; and a callsign change would produce a JID that matches nothing,
     * leaving the old occupant stranded in the room. The UID — which really is unique and really
     * is fixed — goes in the resource, where it costs nothing visually and makes the full JID
     * unique per contact regardless of what the callsign does. The rename is then a genuine
     * identity change, and {@link MucInjector} withdraws the old address before announcing the
     * new one.</p>
     */
    public JID jidFor(String contactUid, String callsign) {
        return new JID(nodeFor(contactUid, callsign), domain(), resourceFor(contactUid));
    }

    /**
     * The node: the operator's callsign, sanitised, falling back to the UID for a contact heard
     * from before it has named itself — a beacon can arrive without a {@code <contact callsign>},
     * and an unreadable address beats no occupant at all.
     */
    static String nodeFor(String contactUid, String callsign) {
        String fromCallsign = sanitise(callsign);
        return fromCallsign == null ? nodeForUid(contactUid) : fromCallsign;
    }

    /**
     * Distinguishes contacts that share a node. Derived from the UID so it is stable for the life
     * of the contact and survives every callsign change.
     */
    static String resourceFor(String contactUid) {
        return contactUid == null || contactUid.isBlank() ? "mesh" : shortHash(contactUid);
    }

    /** A JID node, or null when there is nothing usable left after sanitising. */
    private static String sanitise(String value) {
        if (value == null || value.isBlank()) return null;
        String safe = value.strip().toLowerCase(Locale.ROOT)
            .replaceAll("[^a-z0-9._-]", "-")
            .replaceAll("^-+|-+$", "");
        if (safe.isBlank()) return null;
        return safe.length() > MAX_NODE ? safe.substring(0, MAX_NODE) : safe;
    }

    /**
     * The fallback node, built from a CoT UID: the UID itself when it is already usable, and
     * otherwise a readable prefix of it plus a hash of the original.
     *
     * <p>The hash is what keeps this mapping injective. Both repairs it performs — replacing
     * illegal characters and truncating — are lossy on their own: {@code "@@@"} and {@code "///"}
     * flatten onto the same run of dashes, and two long UIDs sharing a prefix truncate to the same
     * node. UIDs that need no repair are passed through untouched.</p>
     */
    static String nodeForUid(String contactUid) {
        if (contactUid == null || contactUid.isBlank()) return "unknown";

        String lower = contactUid.toLowerCase(Locale.ROOT);
        String safe = lower.replaceAll("[^a-z0-9._-]", "-");
        if (safe.equals(lower) && safe.length() <= MAX_NODE) return safe;

        String prefix = safe.substring(0, Math.min(safe.length(), MAX_NODE - HASH_LENGTH - 1));
        return prefix + "-" + shortHash(contactUid);
    }

    private static String shortHash(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                .digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest).substring(0, HASH_LENGTH);
        } catch (NoSuchAlgorithmException e) {
            // SHA-256 is mandated by the Java platform. If it is genuinely absent, a weaker
            // distinguisher still beats merging two contacts.
            return String.format("%08x", value.hashCode());
        }
    }

    /**
     * Whether a JID is one of ours. This is the loop guard on the XMPP side: a message a mesh
     * contact posts in a room comes back through {@code MUCEventListener}, and relaying it onto the
     * mesh would transmit every received message straight back out.
     */
    public boolean isMeshJid(JID jid) {
        return jid != null && domain().equals(jid.getDomain());
    }

    // ── Component ───────────────────────────────────────────────────────────────

    @Override
    public String getName() {
        return "ATAK mesh contacts";
    }

    @Override
    public String getDescription() {
        return "Operators reachable over the ATAK radio mesh, bridged by the SAMessage plugin.";
    }

    @Override
    public void initialize(JID jid, ComponentManager componentManager) {
        this.domain = jid.getDomain();
    }

    @Override
    public void start() {
    }

    @Override
    public void shutdown() {
        registered = false;
    }

    @Override
    public void processPacket(Packet packet) {
        try {
            if (packet instanceof IQ iq) {
                handleIq(iq);
            } else if (packet instanceof Presence presence) {
                handlePresence(presence);
            } else if (packet instanceof Message message) {
                handleMessage(message);
            }
        } catch (Exception e) {
            // A component that throws gets its exception logged by the router on every packet.
            Log.warn("mesh component failed to process a {} from {}",
                packet.getClass().getSimpleName(), packet.getFrom(), e);
        }
    }

    // ── presence ────────────────────────────────────────────────────────────────

    /**
     * Answers the questions a roster asks about a contact, and ignores the rest.
     *
     * <p>Only the negotiation types are handled. Plain available and unavailable presence arriving
     * here is a room broadcasting its occupant list back at us, which is exactly what must not be
     * acted on — and it is indistinguishable from anything else by its address alone, since a room
     * and a user both send from {@code node@domain/resource}. Selecting on type rather than on
     * sender is what keeps the two apart.</p>
     */
    private void handlePresence(Presence presence) {
        Presence.Type type = presence.getType();
        JID from = presence.getFrom();
        JID contactJid = presence.getTo();

        if (type == Presence.Type.error) {
            reportRefusal(presence);
            return;
        }
        if (from == null || !addressesAContact(contactJid)) return;

        if (type == Presence.Type.probe) {
            remember(from);
            send(currentPresence(contactJid, from));
        } else if (type == Presence.Type.subscribe) {
            remember(from);
            // Approved on sight when the approval is ours to give: everything on a mesh segment is
            // visible to everyone on it, and there is no operator here to ask, so a pending request
            // would stay pending forever.
            //
            // But not while the shared group is doing the work. Openfire grants the subscription
            // itself for a shared-group contact and refuses to have it changed by hand —
            // PresenceSubscribeHandler throws SharedGroupException and bounces not_acceptable at
            // us, once per user, every time a contact is added to the group. The request we are
            // answering is Openfire's own, sent because the contact is not local; the subscription
            // it is asking about already exists.
            MeshDirectory d = directory;
            if (d == null || !d.rosterSharingActive()) {
                send(reply(contactJid, from, Presence.Type.subscribed));
            }
            send(currentPresence(contactJid, from));
        } else if (type == Presence.Type.unsubscribe) {
            send(reply(contactJid, from, Presence.Type.unsubscribed));
        }
    }

    /**
     * Tells everyone who has shown an interest that a contact's availability changed.
     *
     * @param contactJid the contact's full JID
     * @param status     the status line to show, or null to report the contact as gone
     */
    public void broadcastPresence(JID contactJid, String status) {
        if (!registered || contactJid == null) return;

        long cutoff = System.currentTimeMillis() - INTEREST_TTL_MILLIS;
        for (Iterator<Map.Entry<JID, Long>> it = interested.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<JID, Long> entry = it.next();
            if (entry.getValue() < cutoff) {
                it.remove();
                continue;
            }
            send(presenceFor(contactJid, entry.getKey(), status));
        }
    }

    /** Reports every contact as gone — used on shutdown so nobody is left showing as on the air. */
    public void withdrawPresence(Iterable<JID> contactJids) {
        if (contactJids == null) return;
        for (JID contactJid : contactJids) {
            broadcastPresence(contactJid, null);
        }
        interested.clear();
    }

    /** The contact's presence as it stands right now, addressed to one asker. */
    private Presence currentPresence(JID contactJid, JID asker) {
        MeshDirectory d = directory;
        MeshContact contact = d == null ? null : d.lookup(contactJid);
        // A contact nobody has heard from is reported unavailable rather than left unanswered: an
        // unanswered probe is what makes a client show a contact as offline *and* never ask again.
        return presenceFor(contactJid, asker, contact == null ? null : d.statusOf(contact));
    }

    /** The presence a contact publishes: available with a status line, or unavailable when gone. */
    static Presence presenceFor(JID contactJid, JID asker, String status) {
        Presence presence = new Presence();
        presence.setFrom(contactJid);
        presence.setTo(asker);
        if (status == null) {
            presence.setType(Presence.Type.unavailable);
        } else {
            presence.setStatus(status);
        }
        return presence;
    }

    static Presence reply(JID from, JID to, Presence.Type type) {
        Presence presence = new Presence();
        presence.setFrom(from);
        presence.setTo(to);
        presence.setType(type);
        return presence;
    }

    /**
     * Whether an address names a contact on this domain rather than the domain itself.
     *
     * <p>The domain half is the router's job and is checked here anyway, because it is the only
     * place that knows the domain: {@link MeshDirectory#lookup} matches on the node alone, so
     * anything that reached it from elsewhere carrying {@code blazer@example.org} would be answered
     * as though it were the operator BLAZER.</p>
     */
    private boolean addressesAContact(JID jid) {
        return jid != null && jid.getNode() != null && !jid.getNode().isBlank() && isMeshJid(jid);
    }

    private void remember(JID asker) {
        if (asker == null) return;
        JID bare = asker.asBareJID();
        // Bounded: on a large server this list is every account, and a presence push per contact
        // per account is the kind of thing that only misbehaves once it is in production.
        if (interested.size() >= MAX_INTERESTED && !interested.containsKey(bare)) return;
        interested.put(bare, System.currentTimeMillis());
    }

    // ── one-to-one messages ─────────────────────────────────────────────────────

    /**
     * Carries a private message to the operator behind the address.
     *
     * <p>Groupchat is skipped: that is a room echoing its own traffic back to a mesh occupant, and
     * relaying it would put every room message on the radio a second time. So is an empty body,
     * which is how typing notifications and read receipts arrive — they are meaningless on a link
     * where the whole point is to send as little as possible.</p>
     */
    private void handleMessage(Message message) {
        if (message.getType() == Message.Type.groupchat) return;

        String body = message.getBody();
        if (body == null || body.isBlank()) return;

        JID sender = message.getFrom();
        JID contactJid = message.getTo();
        MeshDirectory d = directory;
        if (sender == null || !addressesAContact(contactJid)) return;

        if (d == null || !d.directMessagesEnabled()) {
            bounce(message, PacketError.Condition.service_unavailable,
                "one-to-one messages to the mesh are switched off on this server");
            return;
        }

        MeshContact contact = d.lookup(contactJid);
        if (contact == null) {
            bounce(message, PacketError.Condition.recipient_unavailable,
                "that operator is not on the air");
            return;
        }
        if (!d.sendDirect(sender, contact, body)) {
            bounce(message, PacketError.Condition.resource_constraint,
                "the message could not be transmitted on the mesh");
        }
    }

    /**
     * Returns a message to its sender as an error.
     *
     * <p>Worth the stanza. The alternative is a message that vanishes: the sender's client shows it
     * as sent, and nobody on either side ever learns that an operator went off the air between the
     * roster being drawn and the message being typed.</p>
     */
    private void bounce(Message message, PacketError.Condition condition, String reason) {
        Message error = message.createCopy();
        error.setTo(message.getFrom());
        error.setFrom(message.getTo());
        error.setError(condition);
        error.getError().setText(reason);
        send(error);
        Log.debug("bounced a message to {}: {}", message.getTo(), reason);
    }

    private static void send(Packet packet) {
        XMPPServer.getInstance().getPacketRouter().route(packet);
    }

    /**
     * Answers service discovery and refuses everything else. Openfire advertises this component in
     * the server's disco#items, so a client that browses services will query it; leaving that
     * unanswered makes the client wait for a timeout.
     */
    private void handleIq(IQ iq) {
        if (iq.getType() != IQ.Type.get && iq.getType() != IQ.Type.set) return;   // result / error

        Element child = iq.getChildElement();
        String namespace = child == null ? null : child.getNamespaceURI();

        IQ reply = IQ.createResultIQ(iq);
        if (IQ.Type.get == iq.getType() && NS_DISCO_INFO.equals(namespace)) {
            Element query = reply.setChildElement("query", NS_DISCO_INFO);
            Element identity = query.addElement("identity");
            identity.addAttribute("category", "gateway");
            identity.addAttribute("type", "atak");
            identity.addAttribute("name", getName());
            query.addElement("feature").addAttribute("var", NS_DISCO_INFO);
        } else if (IQ.Type.get == iq.getType() && NS_DISCO_ITEMS.equals(namespace)) {
            // Deliberately empty: the mesh roster belongs in the rooms, not in a service listing.
            reply.setChildElement("query", NS_DISCO_ITEMS);
        } else if (IQ.Type.get == iq.getType() && NS_VCARD.equals(namespace)) {
            // The card a client opens on a contact. Without this it gets service-unavailable and
            // shows the raw address, which is how an operator ends up displayed as "blazer".
            Element vcard = reply.setChildElement("vCard", NS_VCARD);
            String nickname = nicknameFor(iq.getTo());
            vcard.addElement("NICKNAME").setText(nickname);
            vcard.addElement("FN").setText(nickname);
        } else {
            reply.setError(PacketError.Condition.service_unavailable);
        }
        send(reply);
    }

    /**
     * Something refused a presence we sent.
     *
     * <p>A refusal from a <em>room</em> is worth a warning with the condition spelled out: those
     * are configuration problems an admin can fix, and they are otherwise completely silent — the
     * contact simply never appears. Anything else is a client or roster-level refusal, which is
     * not actionable in the same way, so it stays at debug rather than filling the log once per
     * account.</p>
     */
    private void reportRefusal(Presence presence) {
        PacketError error = presence.getError();
        PacketError.Condition condition = error == null ? null : error.getCondition();
        String contact = presence.getTo() == null ? "a mesh contact" : presence.getTo().getNode();

        if (!isRoom(presence.getFrom())) {
            Log.debug("{}: presence to {} was refused ({})", contact, presence.getFrom(), condition);
            return;
        }

        // Switched on the enum rather than its name so that a renamed constant is a compile error
        // rather than a hint that silently degrades to the default.
        String hint = condition == null ? "no reason given" : switch (condition) {
            case conflict -> "the callsign is already taken in that room";
            case registration_required -> "the room is members-only";
            case forbidden -> "this contact is banned from the room";
            case not_authorized -> "the room is password-protected";
            case service_unavailable -> "the room is full, or MUC is disabled";
            case not_acceptable -> "the room does not allow this change";
            default -> "see the room's configuration";
        };
        Log.warn("{} could not join {}: {} ({})", contact, presence.getFrom(), condition, hint);
    }

    /** Whether an address belongs to a chat room, as opposed to a user or another service. */
    private static boolean isRoom(JID jid) {
        if (jid == null) return false;
        try {
            return XMPPServer.getInstance().getMultiUserChatManager()
                .getMultiUserChatService(jid) != null;
        } catch (Exception e) {
            return false;
        }
    }

    private static String serverDomain() {
        return XMPPServer.getInstance().getServerInfo().getXMPPDomain();
    }
}
