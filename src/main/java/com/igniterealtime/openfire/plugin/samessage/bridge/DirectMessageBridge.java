package com.igniterealtime.openfire.plugin.samessage.bridge;

import com.igniterealtime.openfire.plugin.samessage.LogSafe;
import com.igniterealtime.openfire.plugin.samessage.SAMessageProperties;
import com.igniterealtime.openfire.plugin.samessage.cot.GeoChatMessage;
import com.igniterealtime.openfire.plugin.samessage.mesh.MeshContact;
import com.igniterealtime.openfire.plugin.samessage.mesh.MeshContactRegistry;
import org.jivesoftware.openfire.XMPPServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.xmpp.packet.JID;
import org.xmpp.packet.Message;

import java.util.concurrent.atomic.AtomicLong;

/**
 * One-to-one chat between an XMPP user and a mesh operator, in both directions.
 *
 * <p>Separate from {@link GeoChatIngress} and {@link GeoChatEgress} because it answers a different
 * question. Those two are about <em>rooms</em>: an admin binds a room to an ATAK conversation and
 * traffic flows between them. A direct message has no room and no binding — it is addressed to a
 * person, and the only configuration is whether the path is open at all.</p>
 *
 * <h2>Who can talk to whom</h2>
 * An XMPP user can message any operator currently on the air, because the roster shows exactly
 * those and the address is derived from the callsign. The reverse needs the operator's client to
 * hold the XMPP user as a contact, and ATAK builds contacts from situational-awareness beacons and
 * from nothing else — so {@link MeshContactBeacon} announces a user for as long as they are in a
 * conversation, and this class is what tells it when that starts.
 *
 * <p>Announcing every account continuously was rejected: it would put recurring traffic for the
 * whole directory on a radio link, which is the one thing this bridge avoids. Announcing only
 * participants keeps the cost proportional to conversations actually happening.</p>
 *
 * <h2>The two directions do not use the same transport</h2>
 * Outbound is a directed GeoChat on the multicast group. Inbound is <em>not</em> its mirror: ATAK
 * answers by opening a TCP connection to the endpoint the contact beacon advertised, which is why
 * {@link com.igniterealtime.openfire.plugin.samessage.net.UnicastCotServer} exists. Without it a
 * reply is met with a connection reset and the operator sees a message that never arrives.
 */
public class DirectMessageBridge implements MeshDirectory {

    private static final Logger Log = LoggerFactory.getLogger(DirectMessageBridge.class);

    private final MeshContactRegistry contacts;
    private final GeoChatEgress egress;
    private final MucInjector injector;
    private final MeshRosterGroup roster;
    private final MeshContactBeacon beacon;

    private final AtomicLong toMesh = new AtomicLong();
    private final AtomicLong toXmpp = new AtomicLong();
    private final AtomicLong undeliverable = new AtomicLong();

    public DirectMessageBridge(MeshContactRegistry contacts, GeoChatEgress egress,
                               MucInjector injector, MeshRosterGroup roster,
                               MeshContactBeacon beacon) {
        this.contacts = contacts;
        this.egress = egress;
        this.injector = injector;
        this.roster = roster;
        this.beacon = beacon;
    }

    // ── MeshDirectory: what the component asks of us ────────────────────────────

    /**
     * The operator behind {@code <callsign>@mesh.<domain>}.
     *
     * <p>Matched on the JID <em>node</em>, recomputed from each contact, rather than on the
     * callsign as text. The node is what the address was built from, and building it is lossy —
     * spaces and punctuation become dashes — so comparing callsigns directly would fail to find
     * "Alpha 1" behind {@code alpha-1@mesh...}. Recomputing cannot drift from
     * {@link MeshComponent#jidFor}, which is the only thing that mints these addresses.</p>
     *
     * <p>When a resource is present it decides between operators sharing a callsign; without one,
     * the first match wins, which is faithful — GeoChat addresses by callsign, so both would
     * receive the message on the air regardless.</p>
     *
     * <p>Only the node and resource are compared. The domain belongs to whoever knows it, which is
     * {@link MeshComponent} — it will not hand anything here that is not addressed to the mesh
     * domain, and nothing else calls this.</p>
     */
    @Override
    public MeshContact lookup(JID meshJid) {
        if (meshJid == null || meshJid.getNode() == null) return null;

        String node = meshJid.getNode();
        String resource = meshJid.getResource();
        MeshContact firstMatch = null;

        for (MeshContact contact : contacts.all()) {
            if (!node.equals(MeshComponent.nodeFor(contact.uid, contact.displayName()))) continue;
            if (resource != null && !resource.isBlank()) {
                if (resource.equals(MeshComponent.resourceFor(contact.uid))) return contact;
                continue;
            }
            if (firstMatch == null) firstMatch = contact;
        }
        return firstMatch;
    }

    @Override
    public String statusOf(MeshContact contact) {
        return MeshPresenceBridge.statusOf(contact);
    }

    @Override
    public boolean directMessagesEnabled() {
        return SAMessageProperties.DIRECT_MESSAGES.getValue();
    }

    @Override
    public boolean rosterSharingActive() {
        return roster != null && roster.isEnabled();
    }

    @Override
    public boolean sendDirect(JID sender, MeshContact recipient, String body) {
        if (recipient == null) return false;

        // Announce the sender as a contact first. ATAK will not open a private conversation
        // with a UID it has never seen beacon, so a message that overtakes its own sender's
        // contact is discarded on arrival — the failure this whole path was missing.
        if (beacon != null) beacon.markActive(sender);

        boolean sent = egress.sendDirect(sender, recipient.uid, recipient.displayName(), body);
        if (sent) {
            toMesh.incrementAndGet();
            Log.debug("carried a direct message from {} to {}", sender, LogSafe.text(recipient.displayName()));
        }
        return sent;
    }

    // ── mesh → XMPP ─────────────────────────────────────────────────────────────

    /**
     * Delivers a GeoChat addressed to one of our XMPP users as an ordinary one-to-one message.
     *
     * @return true if it was delivered, false if this message is not a direct one for us
     */
    public boolean deliver(GeoChatMessage message, MeshContact sender) {
        if (message == null || !directMessagesEnabled()) return false;

        JID recipient = addressee(message);
        if (recipient == null) return false;

        JID from = senderJid(message, sender);
        if (from == null) {
            // Nothing to attribute it to, and a message from an unroutable address would be
            // dropped further down anyway. Counted so it is visible rather than merely absent.
            undeliverable.incrementAndGet();
            Log.warn("a direct message for {} arrived before the mesh component was ready", recipient);
            return false;
        }

        Message chat = new Message();
        chat.setType(Message.Type.chat);
        chat.setFrom(from);
        chat.setTo(recipient);
        chat.setBody(message.text);
        XMPPServer.getInstance().getPacketRouter().route(chat);

        // Keep the recipient announced: they are demonstrably in a conversation, and letting
        // their contact expire mid-exchange would strand the operator's next reply.
        if (beacon != null) beacon.markActive(recipient);

        toXmpp.incrementAndGet();
        Log.debug("delivered a direct message from {} to {}", LogSafe.text(message.senderCallsign), recipient);
        return true;
    }

    /**
     * The XMPP user a GeoChat is addressed to, or null if it is not addressed to one of ours.
     *
     * <p>Both places a recipient can appear are checked, because which one carries it depends on
     * the sending client: ATAK names the other party in {@code chatgrp}, and identifies the
     * conversation by {@code __chat@id}, which for a private conversation is that same UID.</p>
     */
    JID addressee(GeoChatMessage message) {
        for (String uid : message.memberUids) {
            JID user = egress.userFor(uid);
            if (user != null) return user;
        }
        return egress.userFor(message.chatroomId);
    }

    /**
     * The mesh address a delivered message appears to come from — the same one the roster shows,
     * so a reply goes back to the same conversation rather than opening a new one.
     */
    private JID senderJid(GeoChatMessage message, MeshContact sender) {
        String uid = sender != null ? sender.uid : message.senderUid;
        String callsign = sender != null ? sender.displayName() : message.senderCallsign;
        return injector.jidFor(uid, callsign);
    }

    /**
     * Whether a GeoChat is a private message to one of our users rather than room traffic.
     *
     * <p>Asked before the room bindings are consulted: a message naming one of our synthetic UIDs
     * is a private conversation whether or not its chatroom happens to match a bound room, and
     * putting it in the room as well would show a private message to everyone.</p>
     */
    public boolean isAddressedToUs(GeoChatMessage message) {
        return message != null && directMessagesEnabled() && addressee(message) != null;
    }

    public Stats stats() {
        return new Stats(toMesh.get(), toXmpp.get(), undeliverable.get());
    }

    public record Stats(long toMesh, long toXmpp, long undeliverable) {
    }
}
