package com.igniterealtime.openfire.plugin.samessage.bridge;

import com.igniterealtime.openfire.plugin.samessage.mesh.MeshContact;
import org.xmpp.packet.JID;

/**
 * The two questions {@link MeshComponent} cannot answer on its own: who is behind an address on the
 * mesh domain, and how to get a message to them.
 *
 * <p>An interface rather than a direct reference so that the component stays what it is — the thing
 * that makes an address routable — and does not acquire an opinion about contact expiry, rate
 * limits or the CoT wire format. {@link DirectMessageBridge} is the implementation.</p>
 */
public interface MeshDirectory {

    /**
     * The operator behind a mesh JID, or null if nobody by that name is currently on the air.
     *
     * <p>Null is a normal answer, not a failure: a roster contact outlives the beacon that created
     * it by design, so a message can arrive for someone who has just gone quiet.</p>
     */
    MeshContact lookup(JID meshJid);

    /** The presence status line for a contact — their team, and role if they have one. */
    String statusOf(MeshContact contact);

    /** Whether one-to-one messages are allowed onto the radio at all. */
    boolean directMessagesEnabled();

    /**
     * Whether contacts are reaching rosters through the shared group.
     *
     * <p>When they are, Openfire owns their subscription state and rejects any attempt to set it —
     * so the component must not answer a subscription request, however reasonable that looks.</p>
     */
    boolean rosterSharingActive();

    /**
     * Carries a one-to-one message onto the mesh as a directed GeoChat.
     *
     * @return false if it could not be transmitted, in which case the sender is told
     */
    boolean sendDirect(JID sender, MeshContact recipient, String body);
}
