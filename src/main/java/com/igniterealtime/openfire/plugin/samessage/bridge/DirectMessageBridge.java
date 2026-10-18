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
 * One-to-one chat between XMPP users and mesh operators. Outbound messages go out as directed
 * GeoChat; an operator's reply arrives over TCP through the unicast listener, which works only once
 * {@link MeshContactBeacon} has announced the XMPP user as an ATAK contact.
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

    /**
     * The operator behind {@code <callsign>@mesh.<domain>}, matched on the JID node recomputed from
     * each contact, since the node is a lossy rendering of the callsign. A resource, when present,
     * picks between operators who share a callsign; otherwise the first match wins.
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

        // Announce the sender first: ATAK discards a private message from a UID it has never seen beacon.
        if (beacon != null) beacon.markActive(sender);

        boolean sent = egress.sendDirect(sender, recipient.uid, recipient.displayName(), body);
        if (sent) {
            toMesh.incrementAndGet();
            Log.debug("carried a direct message from {} to {}", sender, LogSafe.text(recipient.displayName()));
        }
        return sent;
    }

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
            // Counted, so a message that could not be attributed shows on the status page.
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

        // The recipient is in a conversation, so keep them announced for the operator's next reply.
        if (beacon != null) beacon.markActive(recipient);

        toXmpp.incrementAndGet();
        Log.debug("delivered a direct message from {} to {}", LogSafe.text(message.senderCallsign), recipient);
        return true;
    }

    /**
     * The XMPP user a GeoChat is addressed to, or null. ATAK names the other party in {@code chatgrp}
     * and, for a private conversation, in {@code __chat@id}.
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
     * Whether a GeoChat is a private message to one of our users. Asked before the room bindings, so
     * a private message never lands in a room that happens to share its conversation name.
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
