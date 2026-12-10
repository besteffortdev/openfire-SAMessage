package com.igniterealtime.openfire.plugin.samessage.bridge;

import com.igniterealtime.openfire.plugin.samessage.mesh.MeshContact;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.xmpp.packet.JID;
import org.xmpp.packet.Message;
import org.xmpp.packet.PacketError;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A message Openfire returns to the component as an error still carries its body. Before 0.3.5 that
 * body was sent onto the radio as a new message from the user it had failed to reach.
 */
class MeshComponentBounceTest {

    @Test
    @DisplayName("a returned message goes to the delivery tracker, never back onto the radio")
    void bounceIsNotRetransmitted() {
        List<String> transmitted = new ArrayList<>();
        List<Message> failures = new ArrayList<>();

        MeshComponent component = new MeshComponent("mesh");
        component.setDirectory(new MeshDirectory() {
            @Override
            public MeshContact lookup(JID meshJid) {
                return new MeshContact("ANDROID-1");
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
                return false;
            }

            @Override
            public boolean sendDirect(JID sender, MeshContact recipient, String body) {
                transmitted.add(body);
                return true;
            }

            @Override
            public boolean deliveryFailed(Message error) {
                failures.add(error);
                return true;
            }
        });

        Message error = new Message();
        error.setType(Message.Type.error);
        error.setID("atak-1");
        error.setFrom(new JID("demo-user@demo-xmpp.example.net"));
        error.setTo(new JID("blazer@mesh.demo-xmpp.example.net"));
        error.setBody("on station");
        error.setError(PacketError.Condition.service_unavailable);

        component.processPacket(error);

        assertTrue(transmitted.isEmpty(), "the operator's own words would come back to them from the user");
        assertEquals(1, failures.size());
    }
}
