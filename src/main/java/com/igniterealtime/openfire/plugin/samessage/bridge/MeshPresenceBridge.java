package com.igniterealtime.openfire.plugin.samessage.bridge;

import com.igniterealtime.openfire.plugin.samessage.RoomBinding;
import com.igniterealtime.openfire.plugin.samessage.RoomBindingStore;
import com.igniterealtime.openfire.plugin.samessage.mesh.KnownContact;
import com.igniterealtime.openfire.plugin.samessage.mesh.KnownContacts;
import com.igniterealtime.openfire.plugin.samessage.mesh.MeshContact;
import com.igniterealtime.openfire.plugin.samessage.mesh.MeshContactRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.xmpp.packet.JID;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.Locale;

/**
 * Decides which mesh contacts belong in which rooms and contact lists, and keeps them there as
 * contacts appear, change and expire. A room bound to "All Chat Rooms" shows every contact; a team
 * room shows that team. Rooms show only who is on the air; contact lists also keep, as unavailable,
 * the operators {@link KnownContacts} remembers. {@link MucInjector} does the joining and leaving.
 */
public class MeshPresenceBridge implements MeshContactRegistry.Listener, KnownContacts.Listener {

    private static final Logger Log = LoggerFactory.getLogger(MeshPresenceBridge.class);

    private final RoomBindingStore bindings;
    private final MeshContactRegistry contacts;
    private final MucInjector injector;
    private final MeshRosterGroup roster;

    /** Who stays in contact lists while off the air; null keeps nobody. */
    private final KnownContacts known;

    public MeshPresenceBridge(RoomBindingStore bindings, MeshContactRegistry contacts,
                              MucInjector injector, MeshRosterGroup roster) {
        this(bindings, contacts, injector, roster, null);
    }

    public MeshPresenceBridge(RoomBindingStore bindings, MeshContactRegistry contacts,
                              MucInjector injector, MeshRosterGroup roster, KnownContacts known) {
        this.bindings = bindings;
        this.contacts = contacts;
        this.injector = injector;
        this.roster = roster;
        this.known = known;
    }

    /**
     * Shares the contact on the roster before it joins any room: changing the group of a room
     * occupant can send Openfire's MUC into endless recursion (see {@link MucInjector#withoutOccupant}).
     */
    @Override
    public void onContactAppeared(MeshContact contact) {
        // Back under a new callsign: the address it had while off the air goes first.
        String renamedFrom = known == null ? null : known.remember(contact);
        if (renamedFrom != null) withdraw(injector.jidFor(contact.uid, renamedFrom), contact.uid);
        share(contact);
        for (RoomBinding binding : bindings.all()) {
            if (showsTeam(binding, contact.team)) {
                injector.announce(binding.roomJid, contact.uid, contact.displayName(), statusOf(contact));
            }
        }
    }

    /**
     * A callsign or team change. A rename changes the contact's address, so the old one leaves the
     * rooms, then the roster swaps addresses while the contact is in no room, then the new one joins.
     */
    @Override
    public void onContactUpdated(MeshContact contact, String previousCallsign, String previousTeam) {
        if (known != null) known.remember(contact);
        boolean renamed = previousCallsign != null && !previousCallsign.equals(contact.displayName());

        for (RoomBinding binding : bindings.all()) {
            boolean showsNow = showsTeam(binding, contact.team);
            boolean showedBefore = showsTeam(binding, previousTeam);

            if (renamed && showedBefore) {
                injector.leave(binding.roomJid, contact.uid, previousCallsign);
            } else if (showedBefore && !showsNow) {
                // Re-tasked to another team: they leave this room's roster.
                injector.leave(binding.roomJid, contact.uid, contact.displayName());
            }
        }

        // The old address goes first, or the contact shows under both names.
        if (renamed) withdraw(injector.jidFor(contact.uid, previousCallsign), contact.uid);
        share(contact);

        for (RoomBinding binding : bindings.all()) {
            if (showsTeam(binding, contact.team)) {
                injector.announce(binding.roomJid, contact.uid, contact.displayName(), statusOf(contact));
            }
        }
    }

    /**
     * Off the air: out of the rooms. A remembered contact stays in contact lists as unavailable, so
     * messages to them can wait; anyone else leaves the lists too.
     */
    @Override
    public void onContactExpired(MeshContact contact) {
        for (RoomBinding binding : bindings.all()) {
            injector.leave(binding.roomJid, contact.uid, contact.displayName());
        }

        JID jid = injector.jidFor(contact.uid, contact.displayName());
        if (known != null && known.contains(contact.uid)) {
            known.wentOffAir(contact);
            // Pushed, because nothing probes for a contact that has gone.
            announce(jid, null);
        } else {
            withdraw(jid, contact.uid);
        }
    }

    /** Forgotten while off the air: they leave contact lists too. */
    @Override
    public void onContactForgotten(KnownContact contact) {
        if (contacts.get(contact.uid) != null) return;      // back on the air meanwhile
        withdraw(injector.jidFor(contact.uid, contact.displayName()), contact.uid);
    }

    /**
     * Takes an address out of contact lists and reports it gone, unless another operator still holds
     * it: two who share a callsign share one contact-list entry.
     */
    private void withdraw(JID jid, String uid) {
        if (jid == null) return;
        JID bare = jid.asBareJID();
        for (JID other : rosterJids()) {
            if (other.asBareJID().equals(bare) && !jid.equals(other)) return;
        }
        roster.remove(jid);
        announce(jid, null);
    }

    /** Makes one contact visible in rosters, and tells anyone watching that they are on the air. */
    private void share(MeshContact contact) {
        JID jid = injector.jidFor(contact.uid, contact.displayName());
        if (jid == null) return;
        roster.add(jid);
        announce(jid, statusOf(contact));
    }

    /** Brings the roster group in line with everyone on the air and everyone remembered. */
    public void syncRoster() {
        Collection<MeshContact> live = contacts.all();
        if (known != null) live.forEach(known::remember);
        roster.retainOnly(rosterJids());
        for (MeshContact contact : live) {
            JID jid = injector.jidFor(contact.uid, contact.displayName());
            if (jid != null) announce(jid, statusOf(contact));
        }
    }

    /** Publishes a roster contact's availability to everyone who asked about it; null status means gone. */
    private void announce(JID contactJid, String status) {
        MeshComponent component = injector.component();
        if (component == null) return;
        try {
            component.broadcastPresence(contactJid, status);
        } catch (RuntimeException e) {
            // One step of a contact event: the room and roster updates around it still go ahead.
            Log.debug("could not publish presence for {}", contactJid, e);
        }
    }

    /** The full JIDs that belong in contact lists: everyone on the air, and everyone remembered. */
    public Set<JID> rosterJids() {
        Set<JID> jids = new LinkedHashSet<>(injector.jidsFor(contacts.all()));
        if (known != null) {
            for (KnownContact c : known.all()) {
                if (contacts.get(c.uid) != null) continue;      // the live callsign wins
                JID jid = injector.jidFor(c.uid, c.displayName());
                if (jid != null) jids.add(jid);
            }
        }
        return jids;
    }

    /** Reports every mesh contact as gone. Used on shutdown, before the domain is given up. */
    public void withdrawPresence() {
        MeshComponent component = injector.component();
        if (component != null) component.withdrawPresence(injector.jidsFor(contacts.all()));
    }

    /**
     * Brings one room's mesh occupants in line with the mesh: removes those who no longer belong and
     * joins those who do. Runs when a binding is saved and when a real user joins.
     */
    public void syncRoom(String roomJid) {
        RoomBinding binding = bindings.forRoom(roomJid);
        // Runs on every join in every room, so an unbound room costs nothing.
        if (binding == null) return;

        List<MeshContact> belong = new ArrayList<>();
        for (MeshContact contact : contacts.all()) {
            if (showsTeam(binding, contact.team)) belong.add(contact);
        }

        // Removals first, or a callsign on both the old and new team collides with itself.
        injector.retainOnly(roomJid, injector.jidsFor(belong));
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
            } catch (RuntimeException e) {
                Log.warn("could not sync the mesh roster into {}", binding.roomJid, e);
            }
        }
        try {
            syncRoster();
        } catch (RuntimeException e) {
            Log.warn("could not sync the shared contact-list group", e);
        }
    }

    /** Withdraws every mesh contact from a room — used when a binding is disabled or removed. */
    public void withdrawAllFrom(String roomJid) {
        injector.withdrawFrom(roomJid);
    }

    /** Whether a room shows contacts on this team: a broadcast room shows every team, a team room its own. */
    private static boolean showsTeam(RoomBinding binding, String team) {
        if (binding == null || !binding.enabled || !binding.showMeshOccupants) return false;
        if (!binding.direction.allowsIngress()) return false;
        return binding.isBroadcast() || sameTeam(binding.chatroom, team);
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
