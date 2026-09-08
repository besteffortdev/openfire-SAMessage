package com.igniterealtime.openfire.plugin.samessage.bridge;

import com.igniterealtime.openfire.plugin.samessage.mesh.MeshContact;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.xmpp.packet.JID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * What an ATAK operator is called once they reach Openfire.
 *
 * <p>An operator has no account, so nothing in Openfire knows their name — left alone, clients show
 * the routing address and a user sees "alpha-1" for someone whose callsign is "Alpha 1". The rule
 * here is what a contact list and a user card both read, so the cases that matter are the ones where
 * the address and the callsign disagree.</p>
 */
class MeshNicknameTest {

    /** A component with one contact behind it; nothing here registers anything. */
    private static MeshComponent component(String suffix, MeshContact contact) {
        MeshComponent component = new MeshComponent("mesh");
        component.setNicknameSuffix(suffix);
        component.setDirectory(new MeshDirectory() {
            @Override
            public MeshContact lookup(JID meshJid) {
                return contact;
            }

            @Override
            public String statusOf(MeshContact c) {
                return null;
            }

            @Override
            public boolean directMessagesEnabled() {
                return false;
            }

            @Override
            public boolean rosterSharingActive() {
                return false;
            }

            @Override
            public boolean sendDirect(JID sender, MeshContact recipient, String body) {
                return false;
            }
        });
        return component;
    }

    private static MeshContact contact(String callsign) {
        MeshContact contact = new MeshContact("ANDROID-cafebabe");
        contact.callsign = callsign;
        return contact;
    }

    private static final JID ADDRESS = new JID("alpha-1@mesh.demo-xmpp.example.net");

    @Nested
    @DisplayName("the name itself")
    class Naming {

        @Test
        @DisplayName("it is the callsign, not the address it was flattened into")
        void callsignRatherThanNode() {
            // The whole point. The JID node is a lossy derivation — spaces become dashes — so
            // reading the name off the address shows operators under a name they never chose.
            assertEquals("Alpha 1-mesh", component("-mesh", contact("Alpha 1")).nicknameFor(ADDRESS));
        }

        @Test
        @DisplayName("the suffix defaults to -mesh, so a radio is not mistaken for an account")
        void suffixDefault() {
            MeshComponent component = new MeshComponent("mesh");
            component.setDirectory(null);

            assertEquals("alpha-1-mesh", component.nicknameFor(ADDRESS));
        }

        @Test
        @DisplayName("an empty suffix leaves the callsign alone")
        void emptySuffix() {
            assertEquals("Alpha 1", component("", contact("Alpha 1")).nicknameFor(ADDRESS));
            assertEquals("Alpha 1", component(null, contact("Alpha 1")).nicknameFor(ADDRESS));
        }
    }

    @Nested
    @DisplayName("when there is no contact to read")
    class Unknown {

        @Test
        @DisplayName("a contact off the air still gets a name rather than a blank")
        void fallsBackToTheAddress() {
            // This feeds contact lists. An operator who has just gone off the air must not turn
            // into an empty row, so the address is used and still carries the suffix.
            assertEquals("alpha-1-mesh", component("-mesh", null).nicknameFor(ADDRESS));
        }

        @Test
        @DisplayName("a nameless address never yields an empty name")
        void neverEmpty() {
            MeshComponent component = component("-mesh", null);
            String name = component.nicknameFor(new JID("mesh.demo-xmpp.example.net"));

            assertFalse(name == null || name.isBlank(), "a blank name renders as an empty contact");
        }
    }
}
