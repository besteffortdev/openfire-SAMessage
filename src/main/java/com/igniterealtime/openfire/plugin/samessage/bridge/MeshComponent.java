package com.igniterealtime.openfire.plugin.samessage.bridge;

import org.dom4j.Element;
import org.jivesoftware.openfire.XMPPServer;
import org.jivesoftware.openfire.component.InternalComponentManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.xmpp.component.Component;
import org.xmpp.component.ComponentException;
import org.xmpp.component.ComponentManager;
import org.xmpp.packet.IQ;
import org.xmpp.packet.JID;
import org.xmpp.packet.Packet;
import org.xmpp.packet.PacketError;
import org.xmpp.packet.Presence;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;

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
 * <h2>Everything it receives is discarded</h2>
 * That is the design, not an omission. This component exists to make an address routable; the
 * bridge's real inputs arrive over multicast, not XMPP. Room traffic addressed to a mesh occupant
 * is the room echoing back what the mesh already sent, and relaying it would loop. The one thing
 * worth reading is an <em>error</em>, which is how MUC reports a refused join — a nickname
 * conflict, a members-only room, or a moderated room that will not grant voice.
 */
public class MeshComponent implements Component {

    private static final Logger Log = LoggerFactory.getLogger(MeshComponent.class);

    /**
     * Resource on every mesh occupant's JID. MUC identifies an occupant by full JID, so this has to
     * be present and stable; its value is arbitrary and never shown to anyone.
     */
    static final String RESOURCE = "atak";

    private static final String NS_DISCO_INFO = "http://jabber.org/protocol/disco#info";
    private static final String NS_DISCO_ITEMS = "http://jabber.org/protocol/disco#items";

    private final String subdomain;

    private volatile String domain;
    private volatile boolean registered;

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
     * {@code <sanitised uid>@mesh.example.org/atak}.
     *
     * <p>CoT UIDs are mostly JID-safe already (ANDROID-… identifiers, UUIDs, WinTAK machine SIDs),
     * but nothing guarantees it, so anything outside a conservative safe set is replaced rather
     * than risking an {@link IllegalArgumentException} from JID construction on a receive thread.
     * The mapping has to be stable — room occupancy is looked up by full JID on every operation,
     * and archived messages attribute to this address — and it must not merge two contacts into
     * one.</p>
     */
    public JID jidFor(String contactUid) {
        return new JID(nodeFor(contactUid), domain(), RESOURCE);
    }

    /**
     * A JID node for a CoT UID: the UID itself when it is already usable, and otherwise a readable
     * prefix of it plus a hash of the original.
     *
     * <p>The hash is what keeps the mapping injective. Both repairs this performs — replacing
     * illegal characters and truncating — are lossy on their own: {@code "@@@"} and {@code "///"}
     * flatten onto the same run of dashes, and two long UIDs sharing a prefix truncate to the same
     * node. Either would silently merge two operators into one occupant sharing one message
     * history. UIDs that need no repair are passed through untouched, so the address of a normal
     * client stays legible and stable.</p>
     */
    static String nodeFor(String contactUid) {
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
            } else if (packet instanceof Presence presence
                    && presence.getType() == Presence.Type.error) {
                reportRefusal(presence);
            }
            // Everything else — room broadcasts, roster and subject pushes, private messages
            // addressed to an operator who is not really here — is dropped on purpose.
        } catch (Exception e) {
            // A component that throws gets its exception logged by the router on every packet.
            Log.warn("mesh component failed to process a {} from {}",
                packet.getClass().getSimpleName(), packet.getFrom(), e);
        }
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
        } else {
            reply.setError(PacketError.Condition.service_unavailable);
        }
        XMPPServer.getInstance().getPacketRouter().route(reply);
    }

    /**
     * A room refused something we sent. Worth a warning with the condition spelled out: these are
     * all configuration problems an admin can fix, and they are otherwise silent — the contact
     * simply never appears.
     */
    private void reportRefusal(Presence presence) {
        PacketError error = presence.getError();
        PacketError.Condition condition = error == null ? null : error.getCondition();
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
        Log.warn("{} could not join {}: {} ({})",
            presence.getTo() == null ? "a mesh contact" : presence.getTo().getNode(),
            presence.getFrom(), condition, hint);
    }

    private static String serverDomain() {
        return XMPPServer.getInstance().getServerInfo().getXMPPDomain();
    }
}
