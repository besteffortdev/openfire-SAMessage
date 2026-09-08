package com.igniterealtime.openfire.plugin.samessage.bridge;

import com.igniterealtime.openfire.plugin.samessage.LogSafe;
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
 * Puts mesh operators into MUC rooms as genuine occupants, and their GeoChat into those rooms as
 * genuine messages.
 *
 * <h2>Real occupants, not a client-side illusion</h2>
 * An earlier version of this class fabricated presence and messages and wrote them directly to each
 * connected client's session, bypassing the room entirely. Clients drew an occupant, but the server
 * had none: {@code room.getOccupants()} never contained a mesh contact, so nothing that reads
 * server-side room state could see one. The sister federation plugin propagates a room's roster by
 * iterating that collection, which is why ATAK operators never reached federated servers. Room
 * history, conversation logging and MAM all had to be driven by hand for the same reason, and each
 * of those hand-driven calls was a separate thing to get wrong.
 *
 * <p>Now a mesh contact joins for real, from a routable JID owned by {@link MeshComponent} —
 * {@code blazer@mesh.example.org/<uid hash>}, the operator's own callsign — and
 * Openfire does the rest: roster, history, logging, MAM, {@code MUCEventDispatcher}, nickname
 * changes with the XEP-0045 self-presence, and federation. All the hand-rolled bookkeeping this
 * class used to carry is gone because the room now performs it natively.</p>
 *
 * <h2>Why stanzas are routed rather than {@code MUCRoom.joinRoom()} called</h2>
 * Calling the room API directly would produce a real occupant too, but it would produce it
 * <em>invisibly</em>: a live join reaches the federation plugin through its {@code PacketInterceptor},
 * which only ever sees stanzas that pass through the router on the incoming path. Routing an
 * ordinary XEP-0045 join presence satisfies both readers at once — MUC turns it into an occupant,
 * and every interceptor sees it go by. It also keeps this plugin off Openfire's internal MUC API,
 * which is worth something: the occupant type was renamed between the version this builds against
 * and the version it runs on, while the stanza has not changed since 2002.
 *
 * <h2>No state is tracked here</h2>
 * Whether a contact is in a room, and under what nickname, is asked of the room every time. The
 * address is derived from the callsign, so a rename is a real change of identity: the old address
 * is withdrawn explicitly (see {@link #leave}) rather than renamed in place. Openfire
 * routes component traffic on the calling thread — there is no queue between
 * {@code PacketRouter.route} and the MUC service — so a join is complete by the time the routing
 * call returns and can be confirmed immediately. A private map of "who we think we joined" would
 * only be a second source of truth to drift.
 */
public class MucInjector {

    private static final Logger Log = LoggerFactory.getLogger(MucInjector.class);

    private static final String NS_MUC = "http://jabber.org/protocol/muc";

    private volatile MeshComponent component;

    // ── lifecycle ───────────────────────────────────────────────────────────────

    /**
     * Claims the mesh domain and clears out any occupants left behind by a previous incarnation.
     *
     * <p>That sweep matters more than it looks. A mesh occupant has no client session, so nothing
     * detects its "disconnection": if the plugin is unloaded or the server killed without leaving
     * the rooms first, the occupants persist and no amount of restarting the plugin removes them.
     * Registering first and sweeping second is deliberate — a leave sent before the domain is ours
     * would have the room replying into a domain with no route.</p>
     */
    public synchronized void start(String subdomain, MeshDirectory directory, String nicknameSuffix) {
        if (component != null && component.subdomain().equals(subdomain) && component.isRegistered()) {
            // Idempotent, but the directory may have been rebuilt since — a component answering
            // probes through a stale one would report every contact as gone.
            component.setDirectory(directory);
            component.setNicknameSuffix(nicknameSuffix);
            return;
        }
        stop();
        MeshComponent registering = new MeshComponent(subdomain);
        registering.setDirectory(directory);
        registering.setNicknameSuffix(nicknameSuffix);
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
        } catch (Exception e) {
            Log.warn("could not withdraw every mesh occupant on shutdown", e);
        }
        component.unregister();
        component = null;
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

    // ── occupancy ───────────────────────────────────────────────────────────────

    /**
     * Announces a mesh contact in a room: joins if absent, renames if the callsign changed, and
     * refreshes the status line otherwise. One method rather than three because MUC makes no
     * distinction — all three are an available presence to {@code room@service/nickname}, and which
     * one it means depends only on what the room already knows.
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
            // Already here under the right name. Re-sending presence would broadcast a pointless
            // update to every occupant, so only do it when there is a status to refresh.
            if (status == null || status.isBlank()) return true;
        }

        Presence presence = new Presence();
        presence.setFrom(occupantJid);
        presence.setTo(new JID(room.getJID().getNode(), room.getJID().getDomain(), wanted));
        if (status != null && !status.isBlank()) presence.setStatus(status);

        if (current == null) {
            // A join, and the only place the MUC payload belongs. maxchars=0 suppresses the
            // history replay: the room would otherwise deliver its whole backlog to an address
            // that discards it, once per contact per room, on every plugin reload.
            Element x = presence.getElement().addElement("x", NS_MUC);
            x.addElement("history").addAttribute("maxchars", "0");
        }

        XMPPServer.getInstance().getPacketRouter().route(presence);

        MUCOccupant joined = room.getOccupantByFullJID(occupantJid);
        if (joined == null) {
            // MUC refused it. The reason came back as an error presence to the component, which
            // logs it with the condition — repeating a guess here would only add noise.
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
     * @param callsign the callsign the contact is <em>currently in the room under</em>, which on a
     *                 rename is the previous one — the address is derived from it, so withdrawing
     *                 under the new name would find nothing and strand the old occupant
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

    /** Withdraws every mesh contact from one room — used when a binding is disabled or removed. */
    public int withdrawFrom(String roomJid) {
        MUCRoom room = findRoom(roomJid);
        return room == null ? 0 : withdrawFrom(room);
    }

    /**
     * The address a contact occupies rooms under, or null if the mesh domain is not registered.
     * Callers that reconcile a roster need this to say which occupants should survive.
     */
    public JID jidFor(String contactUid, String callsign) {
        MeshComponent c = component;
        return c == null ? null : c.jidFor(contactUid, callsign);
    }

    /**
     * Withdraws the mesh occupants of a room whose address is not in the given set — the half of
     * reconciling a roster that adding contacts cannot do.
     *
     * <p>Compared on the whole address rather than on remembered bookkeeping, which makes it work
     * on occupants this process never joined: a room re-pointed at a different team, or one still
     * holding contacts from a previous run. Because the node carries the callsign, it also catches
     * a contact still sitting in the room under a name it has since changed.</p>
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

    /**
     * Withdraws every mesh contact from every room on the server.
     *
     * <p>Scoped to what is actually in the rooms rather than to the plugin's bindings on purpose:
     * a room whose binding was deleted while contacts were in it, or a contact left behind by a
     * previous run, is exactly what needs clearing and is exactly what a binding-driven sweep
     * would miss.</p>
     */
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
     * Withdraws the mesh contacts from a room that has no real occupants left, when the room would
     * otherwise not survive being empty.
     *
     * <p>Openfire destroys a non-persistent room when its last occupant leaves. Mesh contacts never
     * leave of their own accord, so without this a bridged temporary room would be held open
     * forever by occupants nobody can see or talk to.</p>
     */
    public void releaseIfDeserted(String roomJid) {
        MUCRoom room = findRoom(roomJid);
        if (room == null || room.isPersistent()) return;

        List<MUCOccupant> mesh = meshOccupantsOf(room);
        if (mesh.isEmpty() || mesh.size() != room.getOccupantsCount()) return;

        Log.debug("{} has only mesh occupants left and is not persistent; releasing it", roomJid);
        withdrawFrom(room);
    }

    // ── messages ────────────────────────────────────────────────────────────────

    /**
     * Delivers a groupchat message into a room from a mesh contact, joining them first if the
     * message is the first thing heard from them.
     *
     * <p>Nothing is archived, logged or dispatched here: the message goes to the room, so the room
     * does all of that itself, exactly as it does for any other occupant.</p>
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
        // Chat can be the first thing heard from a contact on a lossy link, so the join is part of
        // the send rather than something the caller has to remember.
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

    // ── helpers ─────────────────────────────────────────────────────────────────

    /** Finds a room by bare JID across every MUC service on this server, or null. */
    public MUCRoom findRoom(String roomJid) {
        if (roomJid == null || roomJid.isBlank()) return null;
        try {
            JID jid = new JID(roomJid);
            for (MultiUserChatService service : services()) {
                if (service.getServiceDomain().equals(jid.getDomain())) {
                    return service.getChatRoom(jid.getNode());
                }
            }
        } catch (Exception e) {
            Log.warn("could not resolve room {}: {}", roomJid, e.getMessage());
        }
        return null;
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
     * The callsign, or a disambiguated form of it if a different occupant already holds it.
     *
     * <p>Callsigns are chosen by operators and are not unique — two clients configured "BLAZER" on
     * the same net is an ordinary situation, not an error. MUC would refuse the second join with a
     * conflict, and that contact would simply never appear, so the collision is resolved here
     * instead. The suffix comes from the CoT UID, which makes it stable: the same contact keeps the
     * same disambiguated name across reloads rather than shuffling between them.</p>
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
        // Drawn from the resource, not the node: the node is now the callsign itself, so a suffix
        // taken from it would append part of the name to the name ("BLAZER-azer").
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
