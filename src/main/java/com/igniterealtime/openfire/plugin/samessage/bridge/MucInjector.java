package com.igniterealtime.openfire.plugin.samessage.bridge;

import com.igniterealtime.openfire.plugin.samessage.LogSafe;
import com.igniterealtime.openfire.plugin.samessage.mesh.MeshContact;
import org.dom4j.Element;
import org.jivesoftware.openfire.XMPPServer;
import org.jivesoftware.openfire.muc.MUCOccupant;
import org.jivesoftware.openfire.muc.MUCRoom;
import org.jivesoftware.openfire.muc.MultiUserChatService;
import org.jivesoftware.openfire.user.UserNotFoundException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.xmpp.packet.JID;
import org.xmpp.packet.Message;
import org.xmpp.packet.Presence;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Puts mesh operators into MUC rooms as real occupants, and their GeoChat in as real messages, by
 * routing ordinary XEP-0045 stanzas from {@link MeshComponent} addresses. No membership is tracked
 * here: the room itself is asked every time.
 */
public class MucInjector {

    private static final Logger Log = LoggerFactory.getLogger(MucInjector.class);

    private static final String NS_MUC = "http://jabber.org/protocol/muc";

    private volatile MeshComponent component;
    private volatile MeshContactFeed contactFeed;

    /**
     * Claims the mesh domain, then clears out occupants a previous run left behind. A mesh occupant
     * has no session, so nothing else would ever remove one.
     */
    public synchronized void start(String subdomain, MeshDirectory directory, String nicknameSuffix) {
        if (component != null && component.subdomain().equals(subdomain) && component.isRegistered()) {
            // Already registered, but the directory may have been rebuilt since.
            component.setDirectory(directory);
            component.setNicknameSuffix(nicknameSuffix);
            component.setContactFeed(contactFeed);
            return;
        }
        stop();
        MeshComponent registering = new MeshComponent(subdomain);
        registering.setDirectory(directory);
        registering.setNicknameSuffix(nicknameSuffix);
        registering.setContactFeed(contactFeed);
        if (!registering.register()) return;
        component = registering;

        int swept = withdrawEverywhere();
        if (swept > 0) {
            Log.info("removed {} mesh occupant(s) left over from a previous run", swept);
        }
    }

    /** Leaves every room before giving up the domain, so no ghost occupants are left behind. */
    public synchronized void stop() {
        if (component == null) return;
        try {
            withdrawEverywhere();
        } catch (RuntimeException e) {
            // The domain must still be given up, or the next start cannot claim it.
            Log.warn("could not withdraw every mesh occupant on shutdown", e);
        }
        component.unregister();
        component = null;
    }

    /** Hands the contact-list feed to this component and to any it registers later. */
    public void setContactFeed(MeshContactFeed feed) {
        this.contactFeed = feed;
        MeshComponent c = component;
        if (c != null) c.setContactFeed(feed);
    }

    /** Null until {@link #start} has claimed the domain; callers must tolerate that. */
    public MeshComponent component() {
        return component;
    }

    /** Whether a JID belongs to a mesh contact. False when the component is not registered. */
    public boolean isMeshJid(JID jid) {
        MeshComponent c = component;
        return c != null && c.isMeshJid(jid);
    }

    /**
     * Announces a mesh contact in a room: joins if absent, renames if the callsign changed, and
     * refreshes the status otherwise. All three are the same available presence to MUC.
     *
     * @param nickname the operator's callsign; disambiguated if another occupant already holds it
     * @param status   free text shown by clients that display it, or null
     * @return true if the contact is an occupant of the room when this returns
     */
    public boolean announce(String roomJid, String contactUid, String nickname, String status) {
        MeshComponent c = component;
        if (c == null || nickname == null || nickname.isBlank()) return false;

        MUCRoom room = findRoom(roomJid);
        if (room == null) return false;

        JID occupantJid = c.jidFor(contactUid, nickname);
        MUCOccupant current = room.getOccupantByFullJID(occupantJid);
        String wanted = availableNickname(room, nickname, occupantJid);

        if (current != null && wanted.equals(current.getNickname())) {
            // Already here under the right name; re-sending would broadcast a pointless update.
            if (status == null || status.isBlank()) return true;
        }

        sendPresence(room, occupantJid, wanted, status, current == null);

        MUCOccupant joined = room.getOccupantByFullJID(occupantJid);
        if (joined == null) {
            // MUC refused it; the component logs the error presence that says why.
            Log.debug("{} was not admitted to {}", LogSafe.text(nickname), roomJid);
            return false;
        }
        if (current == null) {
            Log.info("mesh contact {} joined {}", LogSafe.text(joined.getNickname()), roomJid);
        }
        return true;
    }

    /**
     * Withdraws one mesh contact from one room. Silent when they are not in it.
     *
     * @param callsign the callsign the contact is in the room under, which on a rename is the previous one
     */
    public void leave(String roomJid, String contactUid, String callsign) {
        MeshComponent c = component;
        if (c == null) return;

        MUCRoom room = findRoom(roomJid);
        if (room == null) return;

        MUCOccupant occupant = room.getOccupantByFullJID(c.jidFor(contactUid, callsign));
        if (occupant == null) return;
        sendLeave(room, occupant);
        Log.info("mesh contact {} left {}", LogSafe.text(occupant.getNickname()), roomJid);
    }

    /**
     * Runs a change to a mesh contact's group membership with the contact out of every room, then
     * puts them back. Openfire tells every room when a group gains or loses a member; a room that
     * holds that member as an occupant and broadcasts no moderator presence then hands its own
     * presence update back to itself until the stack overflows (Openfire 5.1). Outside a room, the
     * change touches no occupant. Normally the callers already order things so nobody is in a room.
     */
    public void withoutOccupant(JID contactJid, Runnable change) {
        List<Seat> held = contactJid == null ? List.of() : seatsOf(contactJid.asBareJID());
        for (Seat seat : held) {
            sendLeave(seat.room(), seat.occupant());
        }
        try {
            change.run();
        } finally {
            for (Seat seat : held) {
                Presence was = seat.occupant().getPresence();
                sendPresence(seat.room(), seat.occupant().getUserAddress(), seat.occupant().getNickname(),
                    was == null ? null : was.getStatus(), true);
            }
            if (!held.isEmpty()) {
                Log.debug("stepped {} out of {} room(s) to change its contact-list group", contactJid, held.size());
            }
        }
    }

    /** One occupancy of a room, kept with its room: the occupant does not expose it. */
    private record Seat(MUCRoom room, MUCOccupant occupant) {
    }

    /** Every room occupancy of one mesh contact, on every MUC service. */
    private List<Seat> seatsOf(JID bareJid) {
        List<Seat> found = new ArrayList<>();
        if (!isMeshJid(bareJid)) return found;
        for (MultiUserChatService service : services()) {
            for (MUCRoom room : service.getActiveChatRooms()) {
                try {
                    for (MUCOccupant occupant : room.getOccupantsByBareJID(bareJid)) {
                        found.add(new Seat(room, occupant));
                    }
                } catch (UserNotFoundException notHere) {
                    // Not in this room.
                }
            }
        }
        return found;
    }

    /**
     * Sends a mesh contact's presence into a room: a join, which asks for no history, or an update.
     * maxchars=0 stops the room replaying its history to an address that discards it.
     */
    private static void sendPresence(MUCRoom room, JID occupantJid, String nickname, String status, boolean join) {
        Presence presence = new Presence();
        presence.setFrom(occupantJid);
        presence.setTo(new JID(room.getJID().getNode(), room.getJID().getDomain(), nickname));
        if (status != null && !status.isBlank()) presence.setStatus(status);
        if (join) {
            Element x = presence.getElement().addElement("x", NS_MUC);
            x.addElement("history").addAttribute("maxchars", "0");
        }
        XMPPServer.getInstance().getPacketRouter().route(presence);
    }

    /** Withdraws every mesh contact from one room — used when a binding is disabled or removed. */
    public int withdrawFrom(String roomJid) {
        MUCRoom room = findRoom(roomJid);
        return room == null ? 0 : withdrawFrom(room);
    }

    /** The address a contact occupies rooms under, or null if the mesh domain is not registered. */
    public JID jidFor(String contactUid, String callsign) {
        MeshComponent c = component;
        return c == null ? null : c.jidFor(contactUid, callsign);
    }

    /** The addresses of these contacts; empty if the mesh domain is not registered. */
    public List<JID> jidsFor(Collection<MeshContact> contacts) {
        List<JID> jids = new ArrayList<>();
        for (MeshContact contact : contacts) {
            JID jid = jidFor(contact.uid, contact.displayName());
            if (jid != null) jids.add(jid);
        }
        return jids;
    }

    /**
     * Withdraws the room's mesh occupants whose address is not in {@code keep}. Compared on whole
     * addresses, so it also clears occupants from a previous run and contacts under an old callsign.
     */
    public int retainOnly(String roomJid, Collection<JID> keep) {
        MUCRoom room = findRoom(roomJid);
        if (room == null) return 0;

        Set<JID> wanted = new HashSet<>(keep);
        int removed = 0;
        for (MUCOccupant occupant : meshOccupantsOf(room)) {
            if (wanted.contains(occupant.getUserAddress())) continue;
            sendLeave(room, occupant);
            removed++;
        }
        return removed;
    }

    private int withdrawFrom(MUCRoom room) {
        int count = 0;
        for (MUCOccupant occupant : meshOccupantsOf(room)) {
            sendLeave(room, occupant);
            count++;
        }
        return count;
    }

    /** Withdraws every mesh contact from every room on the server, bound or not. */
    public int withdrawEverywhere() {
        int count = 0;
        for (MultiUserChatService service : services()) {
            for (MUCRoom room : service.getActiveChatRooms()) {
                count += withdrawFrom(room);
            }
        }
        return count;
    }

    /**
     * Withdraws the mesh contacts from a non-persistent room with no real occupants left, so the room
     * can close; mesh contacts never leave on their own.
     */
    public void releaseIfDeserted(String roomJid) {
        MUCRoom room = findRoom(roomJid);
        if (room == null || room.isPersistent()) return;

        List<MUCOccupant> mesh = meshOccupantsOf(room);
        if (mesh.isEmpty() || mesh.size() != room.getOccupantsCount()) return;

        Log.debug("{} has only mesh occupants left and is not persistent; releasing it", roomJid);
        withdrawFrom(room);
    }

    /**
     * Delivers a groupchat message into a room from a mesh contact, joining them first if needed.
     * The room archives and dispatches it like any occupant's message.
     *
     * @return true if the room accepted the message
     */
    public boolean injectMessage(String roomJid, String nickname, String contactUid, String body) {
        MeshComponent c = component;
        if (c == null || body == null || body.isBlank()) return false;

        MUCRoom room = findRoom(roomJid);
        if (room == null) {
            Log.warn("cannot inject into {}: no such room on this server", roomJid);
            return false;
        }
        // Chat can be the first thing heard from a contact on a lossy link, so the join comes with it.
        if (!announce(roomJid, contactUid, nickname, null)) {
            Log.warn("dropping a message from {} in {}: they could not be admitted to the room",
                LogSafe.text(nickname), roomJid);
            return false;
        }

        Message message = new Message();
        message.setFrom(c.jidFor(contactUid, nickname));
        message.setTo(room.getJID());
        message.setType(Message.Type.groupchat);
        message.setBody(body);
        XMPPServer.getInstance().getPacketRouter().route(message);

        Log.debug("relayed a mesh message from {} into {}", LogSafe.text(nickname), roomJid);
        return true;
    }

    /** Finds a room by bare JID across every MUC service on this server, or null. */
    public MUCRoom findRoom(String roomJid) {
        if (roomJid == null || roomJid.isBlank()) return null;
        JID jid;
        try {
            jid = new JID(roomJid);
        } catch (IllegalArgumentException e) {
            Log.warn("cannot look up room {}: not a valid JID", roomJid, e);
            return null;
        }
        for (MultiUserChatService service : services()) {
            if (service.getServiceDomain().equals(jid.getDomain())) {
                return service.getChatRoom(jid.getNode());
            }
        }
        return null;
    }

    /** Bare JIDs of this server's own users in a room; mesh occupants and remote users are left out. */
    public Set<JID> localUsersIn(String roomJid) {
        MUCRoom room = findRoom(roomJid);
        if (room == null) return Set.of();

        XMPPServer server = XMPPServer.getInstance();
        Set<JID> users = new HashSet<>();
        for (MUCOccupant occupant : room.getOccupants()) {
            JID address = occupant.getUserAddress();
            if (address == null || address.getNode() == null || isMeshJid(address)) continue;
            if (!server.isLocal(address)) continue;
            users.add(address.asBareJID());
        }
        return users;
    }

    private List<MUCOccupant> meshOccupantsOf(MUCRoom room) {
        MeshComponent c = component;
        List<MUCOccupant> mesh = new ArrayList<>();
        if (c == null) return mesh;
        for (MUCOccupant occupant : room.getOccupants()) {
            if (c.isMeshJid(occupant.getUserAddress())) mesh.add(occupant);
        }
        return mesh;
    }

    private static void sendLeave(MUCRoom room, MUCOccupant occupant) {
        Presence leave = new Presence(Presence.Type.unavailable);
        leave.setFrom(occupant.getUserAddress());
        leave.setTo(new JID(room.getJID().getNode(), room.getJID().getDomain(), occupant.getNickname()));
        XMPPServer.getInstance().getPacketRouter().route(leave);
    }

    /**
     * The callsign, or a disambiguated form of it if a different occupant already holds it. The
     * suffix comes from the UID, so a contact keeps the same name across reloads.
     */
    static String availableNickname(MUCRoom room, String desired, JID occupantJid) {
        if (!room.hasOccupant(desired)) return desired;
        try {
            for (MUCOccupant holder : room.getOccupantsByNickname(desired)) {
                if (occupantJid.equals(holder.getUserAddress())) return desired;   // already ours
            }
        } catch (UserNotFoundException free) {
            return desired;
        }
        // From the resource (the UID hash), not the node, which is now the callsign itself.
        return disambiguate(desired, occupantJid.getResource());
    }

    static String disambiguate(String nickname, String discriminator) {
        String tail = discriminator == null || discriminator.isBlank() ? "mesh"
            : discriminator.substring(Math.max(0, discriminator.length() - 4));
        return nickname + "-" + tail;
    }

    private static List<MultiUserChatService> services() {
        return new ArrayList<>(
            XMPPServer.getInstance().getMultiUserChatManager().getMultiUserChatServices());
    }
}
