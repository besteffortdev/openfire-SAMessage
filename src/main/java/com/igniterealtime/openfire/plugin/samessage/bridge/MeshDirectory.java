package com.igniterealtime.openfire.plugin.samessage.bridge;

import com.igniterealtime.openfire.plugin.samessage.mesh.MeshContact;
import org.xmpp.packet.JID;
import org.xmpp.packet.Message;

import java.util.List;

/**
 * What {@link MeshComponent} asks of the rest of the bridge: who is behind a mesh address, and how
 * to get a message to them. {@link DirectMessageBridge} is the implementation.
 */
public interface MeshDirectory {

    /** The operator behind a mesh JID, or null if nobody by that name is currently on the air. */
    MeshContact lookup(JID meshJid);

    /** What became of a message offered to {@link #holdForReturn}. */
    enum Hold {
        /** Waiting for the operator to come back on the air. */
        HELD,
        /** Too many messages are already waiting. */
        FULL,
        /** Nobody known by that address. */
        UNKNOWN
    }

    /**
     * Holds a message for a known operator who is off the air, or who already has messages waiting,
     * which must go first.
     */
    default Hold holdForReturn(JID meshJid, Message message) {
        return Hold.UNKNOWN;
    }

    /** Whether messages are already waiting for this operator, so a new one must queue behind them. */
    default boolean hasHeld(MeshContact contact) {
        return false;
    }

    /** The callsign of a known operator who is off the air, or null. */
    default String knownName(JID meshJid) {
        return null;
    }

    /** Whether the component answers user searches (XEP-0055). */
    default boolean searchEnabled() {
        return false;
    }

    /** Whether this user may search; only this server's users, and only those who see the contacts. */
    default boolean maySearch(JID user) {
        return false;
    }

    /** Every operator a search covers. */
    default List<MeshSearch.Entry> searchable() {
        return List.of();
    }

    /** The presence status line for a contact — their team, and role if they have one. */
    String statusOf(MeshContact contact);

    /** Whether one-to-one messages are allowed onto the radio at all. */
    boolean directMessagesEnabled();

    /** Whether contacts reach rosters through the shared group, in which case Openfire owns their subscriptions. */
    boolean rosterSharingActive();

    /**
     * Carries a one-to-one message onto the mesh as a directed GeoChat.
     *
     * @return false if it could not be transmitted, in which case the sender is told
     */
    boolean sendDirect(JID sender, MeshContact recipient, String body);

    /** As {@link #sendDirect(JID, MeshContact, String)}, with the stanza, so its receipts can be returned. */
    default boolean sendDirect(MeshContact recipient, Message message) {
        return sendDirect(message.getFrom(), recipient, message.getBody());
    }

    /** A receipt or chat marker a user's client sent for an operator's message; true if it was one. */
    default boolean userAcknowledged(Message ack) {
        return false;
    }

    /** An error returned for a message delivered to a user; true if it was one of the bridge's. */
    default boolean deliveryFailed(Message error) {
        return false;
    }
}
