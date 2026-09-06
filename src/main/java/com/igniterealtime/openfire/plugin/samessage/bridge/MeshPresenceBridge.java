package com.igniterealtime.openfire.plugin.samessage.bridge;

import com.igniterealtime.openfire.plugin.samessage.RoomBinding;
import com.igniterealtime.openfire.plugin.samessage.RoomBindingStore;
import com.igniterealtime.openfire.plugin.samessage.mesh.MeshContact;
import com.igniterealtime.openfire.plugin.samessage.mesh.MeshContactRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Locale;

/**
 * Makes mesh operators visible in the occupant list of the rooms that follow their conversation.
 *
 * <p>Seeing who is actually on the air is most of the practical value of the bridge — an XMPP user
 * can tell at a glance whether the person they need is reachable — and it costs nothing on the
 * radio link, because the presence is synthesised locally from beacons the plugin already
 * receives.</p>
 *
 * <h2>Which contacts appear where</h2>
 * A room bound to {@code "All Chat Rooms"} shows every contact, since that conversation genuinely
 * is everyone on the segment. A room bound to a team shows only contacts on that team, which keeps
 * a team room's roster meaningful rather than listing the whole mesh.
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
                injector.injectPresence(binding.roomJid, contact.displayName(), contact.uid, true, statusOf(contact));
            }
        }
    }

    @Override
    public void onContactUpdated(MeshContact contact, String previousCallsign, String previousTeam) {
        for (RoomBinding binding : bindings.all()) {
            boolean showsNow = shows(binding, contact);
            boolean showedBefore = showedUnder(binding, previousTeam);

            // A rename is a leave-then-join in MUC terms: the nickname is the occupant's identity,
            // so the old one has to be withdrawn explicitly or the room shows the contact twice.
            if (previousCallsign != null && !previousCallsign.equals(contact.displayName()) && showedBefore) {
                injector.injectPresence(binding.roomJid, previousCallsign, contact.uid, false, null);
            } else if (showedBefore && !showsNow) {
                // Re-tasked to another team: they leave this room's roster.
                injector.injectPresence(binding.roomJid, contact.displayName(), contact.uid, false, null);
            }

            if (showsNow) {
                injector.injectPresence(binding.roomJid, contact.displayName(), contact.uid, true, statusOf(contact));
            }
        }
    }

    @Override
    public void onContactExpired(MeshContact contact) {
        for (RoomBinding binding : bindings.all()) {
            if (shows(binding, contact)) {
                injector.injectPresence(binding.roomJid, contact.displayName(), contact.uid, false, null);
                Log.debug("{} left {} (beacons stopped)", contact.displayName(), binding.roomJid);
            }
        }
    }

    /**
     * Sends the full current mesh roster to a room. Called when a real user joins, since presence
     * broadcast at the moment a contact appeared reached only whoever was in the room then.
     */
    public void sendRosterTo(String roomJid) {
        RoomBinding binding = bindings.forRoom(roomJid);
        if (binding == null || !binding.enabled || !binding.showMeshOccupants) return;

        int sent = 0;
        for (MeshContact contact : contacts.all()) {
            if (!shows(binding, contact)) continue;
            injector.injectPresence(roomJid, contact.displayName(), contact.uid, true, statusOf(contact));
            sent++;
        }
        if (sent > 0) Log.debug("announced {} mesh contact(s) to {}", sent, roomJid);
    }

    /** Withdraws every mesh contact from a room — used when a binding is disabled or removed. */
    public void withdrawAllFrom(String roomJid) {
        for (MeshContact contact : contacts.all()) {
            injector.injectPresence(roomJid, contact.displayName(), contact.uid, false, null);
        }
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
    private static String statusOf(MeshContact contact) {
        if (contact.team == null || contact.team.isBlank()) return "ATAK mesh";
        return "ATAK mesh — " + contact.team
            + (contact.role == null || contact.role.isBlank() ? "" : " (" + contact.role + ")");
    }
}
