package com.igniterealtime.openfire.plugin.samessage.bridge;

import com.igniterealtime.openfire.plugin.samessage.Sha256;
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

import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The XMPP component that owns {@code mesh.<domain>}, giving mesh operators routable addresses so
 * they can be real MUC occupants and roster contacts. Room traffic echoed to them is discarded; it
 * answers errors, presence probes, subscriptions, disco and vCard queries, and one-to-one messages.
 */
public class MeshComponent implements Component {

    private static final Logger Log = LoggerFactory.getLogger(MeshComponent.class);

    private static final String NS_DISCO_INFO = "http://jabber.org/protocol/disco#info";
    private static final String NS_DISCO_ITEMS = "http://jabber.org/protocol/disco#items";
    private static final String NS_VCARD = "vcard-temp";

    /** How long an asker is remembered for presence pushes; refreshed on every probe. */
    private static final long INTEREST_TTL_MILLIS = 30 * 60 * 1000L;

    /** Above this, presence pushes stop rather than growing without bound on a large server. */
    private static final int MAX_INTERESTED = 5000;

    /** Longest node this will produce. Well inside the 1023-byte limit; short enough to read. */
    private static final int MAX_NODE = 60;

    /** Hex digits of UID hash appended when the readable form had to be altered. */
    private static final int HASH_LENGTH = 8;

    private final String subdomain;

    /** Bare JIDs that asked about a mesh contact, and when; a contact going away is pushed to them. */
    private final Map<JID, Long> interested = new ConcurrentHashMap<>();

    private volatile String domain;
    private volatile boolean registered;
    private volatile MeshDirectory directory;
    private volatile String nicknameSuffix = "-mesh";
    private volatile MeshContactFeed contactFeed;

    public MeshComponent(String subdomain) {
        // Lower-cased like every JID domain, or isMeshJid would never match and our traffic would loop.
        this.subdomain = subdomain == null || subdomain.isBlank()
            ? "mesh" : subdomain.strip().toLowerCase(Locale.ROOT);
    }

    /**
     * Claims the subdomain. A failure is logged, not thrown: the bridge still relays messages, it
     * just cannot show mesh operators as occupants.
     *
     * @return true if the domain is ours
     */
    public boolean register() {
        if (registered) return true;
        try {
            InternalComponentManager.getInstance().addComponent(subdomain, this);
            registered = true;
            // Lets contact lists show an operator's callsign rather than their address.
            UserNameManager.addUserNameProvider(domain(), this::nicknameFor);
            Log.info("mesh occupants will appear on {}", domain());
            return true;
        } catch (ComponentException e) {
            // Usually something else owns the subdomain, so the message names the property to change.
            Log.error("could not register the mesh component on '{}.{}' — mesh operators will not "
                + "appear in room rosters. Set plugin.samessage.meshSubdomain to a free subdomain.",
                subdomain, serverDomain(), e);
            return false;
        }
    }

    /** Gives up the subdomain and the name provider. */
    public void unregister() {
        if (!registered) return;
        registered = false;
        try {
            UserNameManager.removeUserNameProvider(domain());
        } catch (RuntimeException e) {
            Log.debug("could not remove the name provider for {}", domain(), e);
        }
        try {
            // The two-argument form leaves alone a component another plugin incarnation registered since.
            InternalComponentManager.getInstance().removeComponent(subdomain, this);
        } catch (RuntimeException e) {
            Log.warn("could not unregister the mesh component on {}", domain(), e);
        }
    }

    public boolean isRegistered() {
        return registered;
    }

    /** Sets the text appended to every callsign; empty means the callsign alone. */
    public void setNicknameSuffix(String suffix) {
        this.nicknameSuffix = suffix == null ? "" : suffix;
    }

    /** The text appended to every callsign; empty for the callsign alone. */
    public String nicknameSuffix() {
        return nicknameSuffix;
    }

    /** Serves the mesh contact list to clients that ask; null leaves it unanswered. */
    public void setContactFeed(MeshContactFeed feed) {
        this.contactFeed = feed;
    }

    /**
     * The name Openfire shows for a mesh address: the callsign plus the suffix, from the live contact
     * or, while they are off the air, the remembered one; the node for a contact nobody knows. Never
     * null, since a contact list would show a blank entry.
     */
    String nicknameFor(JID meshJid) {
        MeshDirectory current = directory;
        MeshContact contact = current == null ? null : current.lookup(meshJid);
        String known = contact != null || current == null ? null : current.knownName(meshJid);

        String callsign = contact != null ? contact.displayName() : known != null ? known : meshJid.getNode();
        if (callsign == null || callsign.isBlank()) return meshJid.toBareJID();

        String suffix = nicknameSuffix;
        return suffix == null || suffix.isBlank() ? callsign : callsign + suffix;
    }

    /** Supplies contact lookup and sending; null until the bridge sets it, which every caller tolerates. */
    public void setDirectory(MeshDirectory directory) {
        this.directory = directory;
    }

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

    /**
     * The full JID a mesh contact occupies rooms under, {@code <callsign>@mesh.example.org/<uid hash>}.
     * The callsign is what people read; the UID hash keeps two operators with one callsign apart.
     */
    public JID jidFor(String contactUid, String callsign) {
        return new JID(nodeFor(contactUid, callsign), domain(), resourceFor(contactUid));
    }

    /** The node: the sanitised callsign, or a node built from the UID for a contact with no callsign yet. */
    static String nodeFor(String contactUid, String callsign) {
        String fromCallsign = sanitise(callsign);
        return fromCallsign == null ? nodeForUid(contactUid) : fromCallsign;
    }

    /** The resource: a hash of the UID, stable across every callsign change. */
    static String resourceFor(String contactUid) {
        return contactUid == null || contactUid.isBlank() ? "mesh" : Sha256.hexPrefix(contactUid, HASH_LENGTH);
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
     * A node built from a CoT UID: the UID itself when usable, otherwise a readable prefix plus a hash
     * of the original, so two UIDs that sanitise or truncate alike still get different nodes.
     */
    static String nodeForUid(String contactUid) {
        if (contactUid == null || contactUid.isBlank()) return "unknown";

        String lower = contactUid.toLowerCase(Locale.ROOT);
        String safe = lower.replaceAll("[^a-z0-9._-]", "-");
        if (safe.equals(lower) && safe.length() <= MAX_NODE) return safe;

        String prefix = safe.substring(0, Math.min(safe.length(), MAX_NODE - HASH_LENGTH - 1));
        return prefix + "-" + Sha256.hexPrefix(contactUid, HASH_LENGTH);
    }

    /** Whether a JID belongs to the mesh domain; the XMPP-side loop guard. */
    public boolean isMeshJid(JID jid) {
        return jid != null && domain().equals(jid.getDomain());
    }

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
        } catch (RuntimeException e) {
            // A component that throws gets its exception logged by the router on every packet.
            Log.warn("mesh component failed to process a {} from {}",
                packet.getClass().getSimpleName(), packet.getFrom(), e);
        }
    }

    /**
     * Answers probes and subscription requests about a contact. Plain available and unavailable
     * presence is a room broadcasting its occupants back at us, and is ignored.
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
            // Approved on sight, except for a shared-group contact, whose subscription Openfire owns.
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
        // Unavailable rather than unanswered: an unanswered probe leaves the client never asking again.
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

    /** Whether an address names a contact on this domain; the directory itself matches on the node alone. */
    private boolean addressesAContact(JID jid) {
        return jid != null && jid.getNode() != null && !jid.getNode().isBlank() && isMeshJid(jid);
    }

    private void remember(JID asker) {
        if (asker == null) return;
        JID bare = asker.asBareJID();
        // Bounded: on a large server this could otherwise be every account.
        if (interested.size() >= MAX_INTERESTED && !interested.containsKey(bare)) return;
        interested.put(bare, System.currentTimeMillis());
    }

    /**
     * Carries a private message to the operator behind the address. Groupchat is a room echoing its
     * own traffic and is dropped. An error is a delivery we made coming back, and an empty body is a
     * receipt, chat marker or typing notification; neither may be sent onto the radio as a message.
     */
    private void handleMessage(Message message) {
        if (message.getType() == Message.Type.groupchat) return;

        MeshDirectory d = directory;
        if (message.getType() == Message.Type.error) {
            if (d != null) d.deliveryFailed(message);
            return;
        }

        JID sender = message.getFrom();
        JID contactJid = message.getTo();
        if (sender == null || !addressesAContact(contactJid)) return;

        String body = message.getBody();
        if (body == null || body.isBlank()) {
            if (d != null) d.userAcknowledged(message);
            return;
        }

        if (d == null || !d.directMessagesEnabled()) {
            bounce(message, PacketError.Condition.service_unavailable,
                "one-to-one messages to the mesh are switched off on this server");
            return;
        }

        // On the air, with nothing ahead of it: straight out. Otherwise it waits its turn.
        MeshContact contact = d.lookup(contactJid);
        if (contact != null && !d.hasHeld(contact)) {
            if (!d.sendDirect(contact, message)) {
                bounce(message, PacketError.Condition.resource_constraint,
                    "the message could not be transmitted on the mesh");
            }
            return;
        }
        switch (d.holdForReturn(contactJid, message)) {
            case HELD -> Log.debug("holding a message to {} until they are back on the air", contactJid);
            case FULL -> bounce(message, PacketError.Condition.resource_constraint,
                "too many messages are already waiting for that operator to come back on the air");
            default -> bounce(message, PacketError.Condition.recipient_unavailable,
                "that operator is not on the air");
        }
    }

    /** Returns a message to its sender as an error, so it does not silently vanish. */
    private void bounce(Message message, PacketError.Condition condition, String reason) {
        send(bounceOf(message, condition, reason));
        Log.debug("bounced a message to {}: {}", message.getTo(), reason);
    }

    /** The error that returns a message to its sender. */
    static Message bounceOf(Message message, PacketError.Condition condition, String reason) {
        Message error = message.createCopy();
        error.setTo(message.getFrom());
        error.setFrom(message.getTo());
        error.setError(condition);
        error.getError().setText(reason);
        return error;
    }

    private static void send(Packet packet) {
        XMPPServer.getInstance().getPacketRouter().route(packet);
    }

    /**
     * Answers disco#info, disco#items, vCard and, when they are on, search and contact-list requests;
     * refuses every other IQ.
     */
    private void handleIq(IQ iq) {
        MeshContactFeed feed = contactFeed;
        if (iq.getType() != IQ.Type.get && iq.getType() != IQ.Type.set) {
            // A result or error: the only ones we expect answer our contact-list pushes.
            if (feed != null) feed.onResponse(iq);
            return;
        }

        Element child = iq.getChildElement();
        String namespace = child == null ? null : child.getNamespaceURI();
        MeshDirectory d = directory;
        boolean toService = iq.getTo() != null && iq.getTo().getNode() == null;
        boolean search = d != null && d.searchEnabled() && toService;

        IQ reply = IQ.createResultIQ(iq);
        if (IQ.Type.get == iq.getType() && NS_DISCO_INFO.equals(namespace)) {
            Element query = reply.setChildElement("query", NS_DISCO_INFO);
            Element identity = query.addElement("identity");
            identity.addAttribute("category", "gateway");
            identity.addAttribute("type", "atak");
            identity.addAttribute("name", getName());
            if (search) {
                // How clients find a user directory: a second identity on the same service.
                Element directoryIdentity = query.addElement("identity");
                directoryIdentity.addAttribute("category", "directory");
                directoryIdentity.addAttribute("type", "user");
                directoryIdentity.addAttribute("name", "ATAK mesh operators");
                query.addElement("feature").addAttribute("var", MeshSearch.NS_SEARCH);
            }
            if (toService && feed != null && feed.advertisedTo(iq.getFrom())) {
                query.addElement("feature").addAttribute("var", MeshContactFeed.NS);
            }
            query.addElement("feature").addAttribute("var", NS_DISCO_INFO);
        } else if (toService && feed != null && MeshContactFeed.NS.equals(namespace)) {
            reply = feed.handle(iq);
        } else if (search && MeshSearch.NS_SEARCH.equals(namespace)) {
            reply = answerSearch(iq, d);
        } else if (IQ.Type.get == iq.getType() && NS_DISCO_ITEMS.equals(namespace)) {
            // Deliberately empty: the mesh roster belongs in the rooms, not in a service listing.
            reply.setChildElement("query", NS_DISCO_ITEMS);
        } else if (IQ.Type.get == iq.getType() && NS_VCARD.equals(namespace)) {
            Element vcard = reply.setChildElement("vCard", NS_VCARD);
            String nickname = nicknameFor(iq.getTo());
            vcard.addElement("NICKNAME").setText(nickname);
            vcard.addElement("FN").setText(nickname);
        } else {
            reply.setError(PacketError.Condition.service_unavailable);
        }
        send(reply);
    }

    /** A search form or its results, for this server's users only: the list names who is on the mesh. */
    private static IQ answerSearch(IQ iq, MeshDirectory d) {
        IQ reply = IQ.createResultIQ(iq);
        if (!d.maySearch(iq.getFrom())) {
            reply.setChildElement(iq.getChildElement().createCopy());
            reply.setError(new PacketError(PacketError.Condition.forbidden, PacketError.Type.auth,
                "Searching the mesh operators is for this server's users who can see them."));
            return reply;
        }
        if (iq.getType() == IQ.Type.get) {
            reply.setChildElement(MeshSearch.searchForm());
        } else {
            reply.setChildElement(MeshSearch.answer(iq.getChildElement(), d.searchable()));
            Log.debug("mesh search by {}", iq.getFrom());
        }
        return reply;
    }

    /**
     * Logs a refused presence. A room's refusal is a configuration problem an admin can fix, so it is
     * a warning with the condition explained; anything else stays at debug.
     */
    private void reportRefusal(Presence presence) {
        PacketError error = presence.getError();
        PacketError.Condition condition = error == null ? null : error.getCondition();
        String contact = presence.getTo() == null ? "a mesh contact" : presence.getTo().getNode();

        if (!isRoom(presence.getFrom())) {
            Log.debug("{}: presence to {} was refused ({})", contact, presence.getFrom(), condition);
            return;
        }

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
        return jid != null && XMPPServer.getInstance().getMultiUserChatManager().getMultiUserChatService(jid) != null;
    }

    private static String serverDomain() {
        return XMPPServer.getInstance().getServerInfo().getXMPPDomain();
    }
}
