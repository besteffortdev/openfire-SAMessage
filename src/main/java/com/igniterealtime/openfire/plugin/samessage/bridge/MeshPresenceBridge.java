package com.igniterealtime.openfire.plugin.samessage.bridge;

import com.igniterealtime.openfire.plugin.samessage.RoomBinding;
import com.igniterealtime.openfire.plugin.samessage.RoomBindingStore;
import com.igniterealtime.openfire.plugin.samessage.mesh.MeshContact;
import com.igniterealtime.openfire.plugin.samessage.mesh.MeshContactRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Makes mesh operators occupants of the rooms that follow their conversation.
 *
 * <p>Seeing who is actually on the air is most of the practical value of the bridge — an XMPP user
 * can tell at a glance whether the person they need is reachable — and it costs nothing on the
 * radio link, because the roster is built locally from beacons the plugin already receives.</p>
 *
 * <h2>Which contacts appear where</h2>
 * A room bound to {@code "All Chat Rooms"} shows every contact, since that conversation genuinely
 * is everyone on the segment. A room bound to a team shows only contacts on that team, which keeps
 * a team room's roster meaningful rather than listing the whole mesh.
 *
 * <p>This class decides <em>who belongs where</em> and nothing else; {@link MucInjector} owns the
 * mechanics of getting them in and out of a room.</p>
 */
public class MeshPresenceBridge implements MeshContactRegistry.Listener {

    private static final Logger Log = LoggerFactory.getLogger(MeshPresenceBridge.class);

    private final RoomBindingStore bindings;
    private final MeshContactRegistry contacts;
    private final MucInjector injector;

    public MeshPresenceBridge(RoomBindingStore bindings, MeshContactRegistry contacts, MucInjector injector) {
        this.bindings = bindings;
        this.contacts = contacts;
        this.injector = injector;
    }

    @Override
    public void onContactAppeared(MeshContact contact) {
        for (RoomBinding binding : bindings.all()) {
            if (shows(binding, contact)) {
                injector.announce(binding.roomJid, contact.uid, contact.displayName(), statusOf(contact));
            }
        }
    }

    /**
     * A callsign or team change. The rename half needs no special handling any more: an available
     * presence to a new nickname is what a nickname change <em>is</em> in XEP-0045, so the room
     * performs it properly — one occupant that changes name, rather than the leave-then-join this
     * used to fake, which briefly showed the operator twice in every client.
     */
    @Override
    public void onContactUpdated(MeshContact contact, String previousCallsign, String previousTeam) {
        for (RoomBinding binding : bindings.all()) {
            boolean showsNow = shows(binding, contact);
            if (showedUnder(binding, previousTeam) && !showsNow) {
                // Re-tasked to another team: they leave this room's roster.
                injector.leave(binding.roomJid, contact.uid);
            } else if (showsNow) {
                injector.announce(binding.roomJid, contact.uid, contact.displayName(), statusOf(contact));
            }
        }
    }

    @Override
    public void onContactExpired(MeshContact contact) {
        for (RoomBinding binding : bindings.all()) {
            injector.leave(binding.roomJid, contact.uid);
        }
    }

    /**
     * Brings one room's roster in line with the current mesh: joins every contact that belongs
     * there and is not already in.
     *
     * <p>Called when a binding is saved and when a real user joins. The latter is not about
     * delivering presence — the room does that for a joining client by itself now — but about
     * self-healing: a contact whose join was refused earlier (a nickname clash that has since
     * cleared, a room that was locked) gets another chance without waiting for its next beacon.</p>
     */
    public void syncRoom(String roomJid) {
        RoomBinding binding = bindings.forRoom(roomJid);
        // An unbound room is left alone rather than swept: this runs on every join in every room on
        // the server, and a room the bridge has nothing to do with should cost nothing. Unbinding a
        // room withdraws its contacts at the point the binding is removed.
        if (binding == null) return;

        List<MeshContact> belong = new ArrayList<>();
        for (MeshContact contact : contacts.all()) {
            if (shows(binding, contact)) belong.add(contact);
        }

        // Both halves of the reconciliation, in this order: a room re-pointed from one team to
        // another has to lose the old team before it gains the new one, or a callsign present on
        // both teams collides with itself and gets a disambiguating suffix it does not need.
        injector.retainOnly(roomJid, belong.stream().map(c -> c.uid).toList());
        for (MeshContact contact : belong) {
            injector.announce(roomJid, contact.uid, contact.displayName(), statusOf(contact));
        }
        if (!belong.isEmpty()) Log.debug("{} mesh contact(s) belong in {}", belong.size(), roomJid);
    }

    /** Brings every bound room's roster in line with the current mesh. */
    public void syncAll() {
        for (RoomBinding binding : bindings.all()) {
            try {
                syncRoom(binding.roomJid);
            } catch (Exception e) {
                Log.warn("could not sync the mesh roster into {}", binding.roomJid, e);
            }
        }
    }

    /** Withdraws every mesh contact from a room — used when a binding is disabled or removed. */
    public void withdrawAllFrom(String roomJid) {
        injector.withdrawFrom(roomJid);
    }

    private boolean shows(RoomBinding binding, MeshContact contact) {
        if (binding == null || !binding.enabled || !binding.showMeshOccupants) return false;
        if (!binding.direction.allowsIngress()) return false;
        if (binding.isBroadcast()) return true;
        return sameTeam(binding.chatroom, contact.team);
    }

    /** Whether the contact would have been shown in this room under a previous team. */
    private boolean showedUnder(RoomBinding binding, String previousTeam) {
        if (binding == null || !binding.enabled || !binding.showMeshOccupants) return false;
        if (!binding.direction.allowsIngress()) return false;
        if (binding.isBroadcast()) return true;
        return sameTeam(binding.chatroom, previousTeam);
    }

    /** Team names arrive with inconsistent capitalisation across ATAK versions. */
    private static boolean sameTeam(String a, String b) {
        if (a == null || b == null) return false;
        return a.strip().toLowerCase(Locale.ROOT).equals(b.strip().toLowerCase(Locale.ROOT));
    }

    /** Shown as the occupant's presence status; the team is the useful thing to surface. */
    static String statusOf(MeshContact contact) {
        if (contact.team == null || contact.team.isBlank()) return "ATAK mesh";
        return "ATAK mesh — " + contact.team
            + (contact.role == null || contact.role.isBlank() ? "" : " (" + contact.role + ")");
    }
}
