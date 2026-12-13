package com.igniterealtime.openfire.plugin.samessage.bridge;

import com.igniterealtime.openfire.plugin.samessage.mesh.MeshContact;
import org.junit.jupiter.api.Test;
import org.xmpp.packet.JID;
import org.xmpp.packet.Message;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A message to an operator who is off the air waits for them instead of bouncing, and one to an
 * operator who is back but still has messages waiting queues behind those, so none overtakes.
 */
class MeshComponentHoldTest {

    private final List<String> transmitted = new ArrayList<>();
    private final List<String> heldBodies = new ArrayList<>();
    private MeshContact live;
    private boolean waiting;

    private final MeshComponent component = new MeshComponent("mesh");

    MeshComponentHoldTest() {
        // Normally set when Openfire registers the component; without it no address is ours.
        component.initialize(new JID("mesh.example.org"), null);
        component.setDirectory(new MeshDirectory() {
            @Override
            public MeshContact lookup(JID meshJid) {
                return live;
            }

            @Override
            public String statusOf(MeshContact c) {
                return null;
            }

            @Override
            public boolean directMessagesEnabled() {
                return true;
            }

            @Override
            public boolean rosterSharingActive() {
                return true;
            }

            @Override
            public boolean sendDirect(JID sender, MeshContact recipient, String body) {
                transmitted.add(body);
                return true;
            }

            @Override
            public boolean hasHeld(MeshContact contact) {
                return waiting;
            }

            @Override
            public Hold holdForReturn(JID meshJid, Message message) {
                heldBodies.add(message.getBody());
                return Hold.HELD;
            }
        });
    }

    private void send(String body) {
        Message m = new Message();
        m.setType(Message.Type.chat);
        m.setFrom(new JID("alice@example.org/phone"));
        m.setTo(new JID("blazer@mesh.example.org"));
        m.setBody(body);
        component.processPacket(m);
    }

    @Test
    void anOperatorOffTheAirGetsTheMessageHeld() {
        send("are you there?");
        assertTrue(transmitted.isEmpty());
        assertEquals(List.of("are you there?"), heldBodies);
    }

    @Test
    void anOperatorOnTheAirGetsItAtOnce() {
        live = new MeshContact("ANDROID-1");
        send("on station");
        assertEquals(List.of("on station"), transmitted);
        assertTrue(heldBodies.isEmpty());
    }

    @Test
    void anOperatorBackWithMessagesWaitingGetsItAfterThem() {
        live = new MeshContact("ANDROID-1");
        waiting = true;
        send("third");
        assertTrue(transmitted.isEmpty(), "it would overtake the ones still waiting");
        assertEquals(List.of("third"), heldBodies);
    }
}
