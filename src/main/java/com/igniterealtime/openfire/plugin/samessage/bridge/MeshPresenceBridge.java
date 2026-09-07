package com.igniterealtime.openfire.plugin.samessage.bridge;

import com.igniterealtime.openfire.plugin.samessage.RoomBinding;
import com.igniterealtime.openfire.plugin.samessage.RoomBindingStore;
import com.igniterealtime.openfire.plugin.samessage.mesh.MeshContact;
import com.igniterealtime.openfire.plugin.samessage.mesh.MeshContactRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.xmpp.packet.JID;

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
    private final MeshRosterGroup roster;

    public MeshPresenceBridge(RoomBindingStore bindings, MeshContactRegistry contacts,
                              MucInjector injector, MeshRosterGroup roster) {
        this.bindings = bindings;
        this.contacts = contacts;
        this.injector = injector;
        this.roster = roster;
    }

    @Override
    public void onContactAppeared(MeshContact contact) {
        for (RoomBinding binding : bindings.all()) {
            if (shows(binding, contact)) {
                injector.announce(binding.roomJid, contact.uid, contact.displayName(), statusOf(contact));
            }
        }
        share(contact);
    }

    /**
     * A callsign or team change.
     *
     * <p>A rename is a genuine change of address, because the callsign <em>is</em> the JID node.
     * The old one has to be withdrawn explicitly and under the previous callsign — announcing the
     * new name alone would join a second occupant and strand the first, since nothing would match
     * its address any more.</p>
     */
    @Override
    public void onContactUpdated(MeshContact contact, String previousCallsign, String previousTeam) {
        boolean renamed = previousCallsign != null && !previousCallsign.equals(contact.displayName());

        for (RoomBinding binding : bindings.all()) {
            boolean showsNow = shows(binding, contact);
            boolean showedBefore = showedUnder(binding, previousTeam);

            if (renamed && showedBefore) {
                injector.leave(binding.roomJid, contact.uid, previousCallsign);
            } else if (showedBefore && !showsNow) {
                // Re-tasked to another team: they leave this room's roster.
                injector.leave(binding.roomJid, contact.uid, contact.displayName());
            }
            if (showsNow) {
                injector.announce(binding.roomJid, contact.uid, contact.displayName(), statusOf(contact));
            }
        }

        // A rename is a change of address on the roster too, and in the same direction: the old one
        // has to go before the new one arrives, or the contact appears twice under both names.
        if (renamed) {
            JID previous = injector.jidFor(contact.uid, previousCallsign);
            if (previous != null) {
                roster.remove(previous);
                announce(previous, null);
            }
        }
        share(contact);
    }

    @Override
    public void onContactExpired(MeshContact contact) {
        for (RoomBinding binding : bindings.all()) {
            injector.leave(binding.roomJid, contact.uid, contact.displayName());
        }

        JID jid = injector.jidFor(contact.uid, contact.displayName());
        if (jid != null) {
            roster.remove(jid);
            // Pushed rather than left to be discovered: nothing probes for a contact that has gone,
            // so without this the operator stays showing as on the air in every roster forever.
            announce(jid, null);
        }
    }

    // ── roster sharing ──────────────────────────────────────────────────────────

    /** Makes one contact visible in rosters, and tells anyone watching that they are on the air. */
    private void share(MeshContact contact) {
        JID jid = injector.jidFor(contact.uid, contact.displayName());
        if (jid == null) return;
        roster.add(jid);
        announce(jid, statusOf(contact));
    }

    /** Brings the roster group in line with everyone currently on the air. */
    public void syncRoster() {
        List<JID> live = new ArrayList<>();
        for (MeshContact contact : contacts.all()) {
            JID jid = injector.jidFor(contact.uid, contact.displayName());
            if (jid != null) live.add(jid);
        }
        roster.retainOnly(live);
        for (MeshContact contact : contacts.all()) {
            JID jid = injector.jidFor(contact.uid, contact.displayName());
            if (jid != null) announce(jid, statusOf(contact));
        }
    }

    /**
     * Tells everyone the roster made interested in this address whether the contact is on the air.
     *
     * <p>Unlike a room, which delivers presence to its occupants itself, a roster contact's
     * availability is ours to publish. A status of null means gone.</p>
     */
    private void announce(JID contactJid, String status) {
        MeshComponent component = injector.component();
        if (component == null) return;
        try {
            component.broadcastPresence(contactJid, status);
        } catch (Exception e) {
            Log.debug("could not publish presence for {}: {}", contactJid, e.getMessage());
        }
    }

    /** Reports every mesh contact as gone. Used on shutdown, before the domain is given up. */
    public void withdrawPresence() {
        MeshComponent component = injector.component();
        if (component == null) return;
        List<JID> all = new ArrayList<>();
        for (MeshContact contact : contacts.all()) {
            JID jid = injector.jidFor(contact.uid, contact.displayName());
            if (jid != null) all.add(jid);
        }
        try {
            component.withdrawPresence(all);
        } catch (Exception e) {
            Log.warn("could not withdraw mesh presence on shutdown", e);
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
        // Comparing whole addresses also sweeps out anyone still sitting here under a callsign they
        // have since changed, which is the backstop for a rename this process did not see.
        List<JID> keep = new ArrayList<>();
        for (MeshContact contact : belong) {
            JID jid = injector.jidFor(contact.uid, contact.displayName());
            if (jid != null) keep.add(jid);
        }
        injector.retainOnly(roomJid, keep);
        for (MeshContact contact : belong) {
            injector.announce(roomJid, contact.uid, contact.displayName(), statusOf(contact));
        }
        if (!belong.isEmpty()) Log.debug("{} mesh contact(s) belong in {}", belong.size(), roomJid);
    }

    /** Brings every bound room's roster, and the shared contact-list group, in line with the mesh. */
    public void syncAll() {
        for (RoomBinding binding : bindings.all()) {
            try {
                syncRoom(binding.roomJid);
            } catch (Exception e) {
                Log.warn("could not sync the mesh roster into {}", binding.roomJid, e);
            }
        }
        try {
            syncRoster();
        } catch (Exception e) {
            Log.warn("could not sync the shared contact-list group", e);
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
