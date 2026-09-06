package com.igniterealtime.openfire.plugin.samessage.bridge;

import org.dom4j.Element;
import org.jivesoftware.openfire.RoutingTable;
import org.jivesoftware.openfire.XMPPServer;
import org.jivesoftware.openfire.muc.MUCEventDispatcher;
import org.jivesoftware.openfire.muc.MUCOccupant;
import org.jivesoftware.openfire.muc.MUCRoom;
import org.jivesoftware.openfire.muc.MultiUserChatService;
import org.jivesoftware.openfire.session.ClientSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.xmpp.packet.JID;
import org.xmpp.packet.Message;
import org.xmpp.packet.Packet;
import org.xmpp.packet.Presence;

import java.util.Collection;
import java.util.Locale;

/**
 * Puts mesh traffic into MUC rooms as if it came from an occupant who is really there.
 *
 * <p>ATAK operators have no XMPP account, so they are represented as <em>virtual occupants</em>:
 * presence and messages are delivered straight to each real occupant's session, addressed
 * {@code room@service/callsign}. To a client this is indistinguishable from a genuine participant.
 * </p>
 *
 * <h2>Why delivery is done this way</h2>
 * This mirrors the approach proven in the sister federation plugin, and each step is there for a
 * reason learned the hard way:
 * <ul>
 *   <li>Delivery goes directly to occupant sessions, bypassing {@link MUCRoom}'s own broadcast
 *       path, because that path rejects messages from a JID that is not a real occupant.</li>
 *   <li>Because it bypasses that path, nothing else fills the room's history — so the message is
 *       written to {@link MUCRoom#getRoomHistory()} explicitly, which is what feeds the
 *       replay-on-join every XEP-0045 client asks for.</li>
 *   <li>And a MAM archiver (the Monitoring plugin) captures messages from a
 *       {@code MUCEventListener}, which Openfire fires only from that same bypassed path. Without
 *       the explicit {@link MUCEventDispatcher#messageReceived} call below, mesh messages are
 *       invisible to MAM — so a client that reconnects and catches up via MAM sees nothing,
 *       even though room history has them.</li>
 * </ul>
 */
public class MucInjector {

    private static final Logger Log = LoggerFactory.getLogger(MucInjector.class);

    /**
     * Domain part of the synthetic bare JID stood up for a mesh contact. Prefixed onto the XMPP
     * domain so archived messages attribute to something that is obviously not a real account and
     * cannot collide with one.
     */
    private static final String MESH_DOMAIN_PREFIX = "mesh.";

    /** Finds a room by bare JID across every MUC service on this server, or null. */
    public MUCRoom findRoom(String roomJid) {
        if (roomJid == null || roomJid.isBlank()) return null;
        try {
            JID jid = new JID(roomJid);
            for (MultiUserChatService svc :
                XMPPServer.getInstance().getMultiUserChatManager().getMultiUserChatServices()) {
                if (svc.getServiceDomain().equals(jid.getDomain())) {
                    return svc.getChatRoom(jid.getNode());
                }
            }
        } catch (Exception e) {
            Log.warn("could not resolve room {}: {}", roomJid, e.getMessage());
        }
        return null;
    }

    /**
     * Delivers a groupchat message into a room from a virtual occupant.
     *
     * @param nickname   the mesh operator's callsign, used as the occupant nickname
     * @param contactUid their CoT UID, used to build a stable synthetic sender JID for the archive
     * @return true if the message reached the room (even with nobody currently in it — it is still
     *         archived, so it will be there on the next join)
     */
    public boolean injectMessage(String roomJid, String nickname, String contactUid, String body) {
        MUCRoom room = findRoom(roomJid);
        if (room == null) {
            Log.warn("cannot inject into {}: no such room on this server", roomJid);
            return false;
        }
        if (nickname == null || nickname.isBlank() || body == null) return false;

        JID roomJID = room.getJID();
        String virtualFrom = roomJID.toBareJID() + "/" + nickname;
        JID senderJid = syntheticJid(contactUid == null ? nickname : contactUid);

        // Archive first and unconditionally: a room that is momentarily empty must not lose the
        // message, and history is what an arriving client asks for.
        archive(room, virtualFrom, body, nickname, senderJid);

        Collection<MUCOccupant> occupants = room.getOccupants();
        for (MUCOccupant occupant : occupants) {
            Message delivery = new Message();
            delivery.setFrom(virtualFrom);
            delivery.setTo(occupant.getUserAddress());
            delivery.setType(Message.Type.groupchat);
            delivery.setBody(body);
            directDeliver(delivery);
        }
        Log.debug("injected mesh message from {} into {} ({} occupant(s))", nickname, roomJid, occupants.size());
        return true;
    }

    /**
     * Writes a message into the room's history so it survives an empty room and a client
     * reconnect. See the class javadoc for why all three calls are needed.
     */
    private void archive(MUCRoom room, String virtualFrom, String body, String nickname, JID senderJid) {
        try {
            Message archived = new Message();
            archived.setFrom(virtualFrom);
            archived.setTo(room.getJID());
            archived.setType(Message.Type.groupchat);
            archived.setBody(body);

            // Classic XEP-0045 replay-on-join. The room's own HistoryStrategy decides how much to
            // keep, exactly as it would for a real occupant's message.
            room.getRoomHistory().addMessage(archived);

            if (room.isLogEnabled()) {
                room.getMUCService().logConversation(room, archived, senderJid);
            }

            // The MAM hook. Openfire fires this only from MUCRoom's native broadcast path, which
            // the direct delivery above deliberately bypasses — so it has to be fired by hand or
            // no MAM archiver ever learns the message existed.
            MUCEventDispatcher.messageReceived(room.getJID(), senderJid, nickname, archived);
        } catch (Exception e) {
            Log.warn("could not archive mesh message into {}: {}", room.getJID(), e.getMessage());
        }
    }

    /**
     * Announces a mesh contact joining or leaving a room, so they appear in the occupant list.
     *
     * @param available false to send an unavailable presence (the contact went stale)
     */
    public void injectPresence(String roomJid, String nickname, String contactUid,
                               boolean available, String status) {
        MUCRoom room = findRoom(roomJid);
        if (room == null || nickname == null || nickname.isBlank()) return;

        String virtualFrom = room.getJID().toBareJID() + "/" + nickname;
        JID senderJid = syntheticJid(contactUid == null ? nickname : contactUid);

        for (MUCOccupant occupant : room.getOccupants()) {
            Presence presence = new Presence();
            presence.setFrom(virtualFrom);
            presence.setTo(occupant.getUserAddress());
            if (!available) presence.setType(Presence.Type.unavailable);
            if (available && status != null && !status.isBlank()) presence.setStatus(status);

            Element x = presence.getElement().addElement("x", "http://jabber.org/protocol/muc#user");
            Element item = x.addElement("item");
            item.addAttribute("affiliation", "none");
            item.addAttribute("role", available ? "participant" : "none");
            // Advertising the synthetic JID makes it plain in any client that shows real JIDs that
            // this occupant is a mesh contact rather than an account on the server.
            item.addAttribute("jid", senderJid.toString());

            directDeliver(presence);
        }
    }

    /**
     * Delivers straight to the recipient's session when there is one, falling back to normal
     * routing. The direct path is what lets a non-occupant JID address the room's members at all.
     */
    private void directDeliver(Packet packet) {
        JID to = packet.getTo();
        if (to != null && to.getResource() != null) {
            RoutingTable routingTable = XMPPServer.getInstance().getRoutingTable();
            ClientSession session = routingTable.getClientRoute(to);
            if (session != null) {
                try {
                    session.process(packet);
                    return;
                } catch (Exception e) {
                    Log.warn("direct delivery to {} failed: {}", to, e.getMessage());
                }
            }
        }
        XMPPServer.getInstance().getPacketRouter().route(packet);
    }

    /**
     * A stable, obviously-synthetic bare JID for a mesh contact, used as the "sender" in archived
     * messages where a real account JID would normally go.
     *
     * <p>CoT UIDs are mostly JID-safe already (ANDROID-… identifiers, UUIDs, WinTAK machine SIDs),
     * but nothing guarantees it, so anything outside a conservative safe set is replaced rather
     * than risking an {@link IllegalArgumentException} from JID construction on a receive thread.</p>
     */
    static JID syntheticJid(String contactUid) {
        String node = contactUid == null ? "unknown" : contactUid.toLowerCase(Locale.ROOT)
            .replaceAll("[^a-z0-9._-]", "-");
        if (node.isBlank()) node = "unknown";
        if (node.length() > 60) node = node.substring(0, 60);
        String domain = MESH_DOMAIN_PREFIX + XMPPServer.getInstance().getServerInfo().getXMPPDomain();
        return new JID(node, domain, null);
    }
}
