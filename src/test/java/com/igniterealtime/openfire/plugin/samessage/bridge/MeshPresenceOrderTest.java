package com.igniterealtime.openfire.plugin.samessage.bridge;

import com.igniterealtime.openfire.plugin.samessage.RoomBinding;
import com.igniterealtime.openfire.plugin.samessage.RoomBindingStore;
import com.igniterealtime.openfire.plugin.samessage.mesh.MeshContact;
import com.igniterealtime.openfire.plugin.samessage.mesh.MeshContactRegistry;
import org.junit.jupiter.api.Test;
import org.xmpp.packet.JID;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The contact-list group never changes for a contact while it is in a room. Openfire 5.1 tells every
 * room when a group gains or loses a member, and a room holding that member as an occupant, with no
 * moderator presence broadcast, recursed until the stack overflowed: on the multicast receive
 * thread, which died, so no contact on the SA group was ever heard again (seen on 2026-12-10).
 */
class MeshPresenceOrderTest {

    private static final String ROOM = "stride-all@conference.example.org";

    private final List<String> steps = new ArrayList<>();

    private final RoomBindingStore bindings = new RoomBindingStore() {
        @Override
        public Collection<RoomBinding> all() {
            RoomBinding b = new RoomBinding(ROOM);
            b.enabled = true;
            return List.of(b);
        }
    };

    private final MucInjector injector = new MucInjector() {
        @Override
        public boolean announce(String roomJid, String contactUid, String nickname, String status) {
            steps.add("join " + nickname);
            return true;
        }

        @Override
        public void leave(String roomJid, String contactUid, String callsign) {
            steps.add("leave " + callsign);
        }

        @Override
        public JID jidFor(String contactUid, String callsign) {
            return new JID(callsign.toLowerCase(Locale.ROOT), "mesh.example.org", "hash");
        }
    };

    private final MeshRosterGroup roster = new MeshRosterGroup() {
        @Override
        public void add(JID contactJid) {
            steps.add("group+ " + contactJid.getNode());
        }

        @Override
        public void remove(JID contactJid) {
            steps.add("group- " + contactJid.getNode());
        }
    };

    private final MeshPresenceBridge bridge =
        new MeshPresenceBridge(bindings, new MeshContactRegistry(), injector, roster);

    private static MeshContact contact(String callsign) {
        MeshContact c = new MeshContact("S-1-5-21-500");
        c.callsign = callsign;
        c.team = "Cyan";
        return c;
    }

    @Test
    void aNewContactJoinsTheGroupBeforeAnyRoom() {
        bridge.onContactAppeared(contact("BLAZER"));
        assertEquals(List.of("group+ blazer", "join BLAZER"), steps);
    }

    @Test
    void aRenameSwapsGroupAddressesWhileInNoRoom() {
        bridge.onContactUpdated(contact("BLAZER2"), "BLAZER", "Cyan");
        assertEquals(List.of("leave BLAZER", "group- blazer", "group+ blazer2", "join BLAZER2"), steps);
    }

    @Test
    void aDepartureLeavesTheRoomsBeforeTheGroup() {
        bridge.onContactExpired(contact("BLAZER"));
        assertEquals(List.of("leave BLAZER", "group- blazer"), steps);
    }
}
