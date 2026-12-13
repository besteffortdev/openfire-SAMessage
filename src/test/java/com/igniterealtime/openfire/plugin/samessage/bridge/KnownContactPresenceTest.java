package com.igniterealtime.openfire.plugin.samessage.bridge;

import com.igniterealtime.openfire.plugin.samessage.RoomBinding;
import com.igniterealtime.openfire.plugin.samessage.RoomBindingStore;
import com.igniterealtime.openfire.plugin.samessage.mesh.KnownContacts;
import com.igniterealtime.openfire.plugin.samessage.mesh.MeshContact;
import com.igniterealtime.openfire.plugin.samessage.mesh.MeshContactRegistry;
import org.junit.jupiter.api.Test;
import org.xmpp.packet.JID;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A remembered operator who goes off the air leaves the rooms but stays in contact lists; they leave
 * the lists only when forgotten, and a callsign changed while away replaces the old entry.
 */
class KnownContactPresenceTest {

    private static final String ROOM = "all@conference.example.org";

    private final List<String> steps = new ArrayList<>();
    private final MeshContactRegistry registry = new MeshContactRegistry();
    private final KnownContacts known = new KnownContacts(System::currentTimeMillis);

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
            return new JID(callsign.toLowerCase(Locale.ROOT), "mesh.example.org", contactUid.toLowerCase(Locale.ROOT));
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

    private final MeshPresenceBridge bridge = new MeshPresenceBridge(bindings, registry, injector, roster, known);

    KnownContactPresenceTest() {
        known.addListener(bridge);
    }

    private static MeshContact contact(String uid, String callsign) {
        MeshContact c = new MeshContact(uid);
        c.callsign = callsign;
        c.lastSeen = System.currentTimeMillis();
        return c;
    }

    @Test
    void goingOffTheAirKeepsTheContactListEntry() {
        MeshContact blazer = contact("ANDROID-1", "BLAZER");
        bridge.onContactAppeared(blazer);
        steps.clear();

        bridge.onContactExpired(blazer);

        assertEquals(List.of("leave BLAZER"), steps, "out of the room, still in contact lists");
        assertTrue(known.contains("ANDROID-1"));
    }

    @Test
    void forgettingTakesThemOutOfContactLists() {
        MeshContact blazer = contact("ANDROID-1", "BLAZER");
        bridge.onContactAppeared(blazer);
        bridge.onContactExpired(blazer);
        steps.clear();

        known.forget("ANDROID-1", uid -> false);

        assertEquals(List.of("group- blazer"), steps);
    }

    @Test
    void withNothingRememberedTheyLeaveAsBefore() {
        known.configure(false, 0);
        MeshContact blazer = contact("ANDROID-1", "BLAZER");
        bridge.onContactAppeared(blazer);
        steps.clear();

        bridge.onContactExpired(blazer);

        assertEquals(List.of("leave BLAZER", "group- blazer"), steps);
    }

    @Test
    void aCallsignChangedWhileAwayReplacesTheOldEntry() {
        MeshContact before = contact("ANDROID-1", "BLAZER");
        bridge.onContactAppeared(before);
        bridge.onContactExpired(before);
        steps.clear();

        bridge.onContactAppeared(contact("ANDROID-1", "BLAZER2"));

        assertEquals(List.of("group- blazer", "group+ blazer2", "join BLAZER2"), steps);
    }

    @Test
    void anotherOperatorUnderTheSameCallsignKeepsTheSharedEntry() {
        MeshContact first = contact("ANDROID-1", "BLAZER");
        MeshContact second = contact("ANDROID-2", "BLAZER");
        bridge.onContactAppeared(first);
        bridge.onContactAppeared(second);
        bridge.onContactExpired(first);
        steps.clear();

        known.forget("ANDROID-1", uid -> false);

        assertTrue(steps.isEmpty(), "ANDROID-2 still holds blazer@mesh");
    }

    @Test
    void contactListsHoldEveryoneOnTheAirAndEveryoneRemembered() {
        MeshContact away = contact("ANDROID-1", "AWAY");
        bridge.onContactAppeared(away);
        bridge.onContactExpired(away);
        registry.touch("ANDROID-2", "HERE");

        List<String> nodes = bridge.rosterJids().stream().map(JID::getNode).sorted().toList();
        assertEquals(List.of("away", "here"), nodes);
    }
}
