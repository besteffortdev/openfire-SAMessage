package com.igniterealtime.openfire.plugin.samessage;

import com.igniterealtime.openfire.plugin.samessage.bridge.GeoChatEgress;
import com.igniterealtime.openfire.plugin.samessage.bridge.MeshPresenceBridge;
import org.jivesoftware.openfire.muc.MUCEventListener;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.xmpp.packet.JID;
import org.xmpp.packet.Message;

/**
 * The single {@link MUCEventListener} registration, doing three unrelated jobs — Openfire
 * dispatches every event to every registered listener regardless, so splitting these into separate
 * objects would buy nothing.
 *
 * <ul>
 *   <li>{@link #messageReceived} is the XMPP→mesh trigger: a message posted in a bridged room goes
 *       out over the radio.</li>
 *   <li>{@link #occupantJoined} announces the current mesh roster to the arriving client, which
 *       otherwise would not know about contacts that appeared before it joined.</li>
 *   <li>{@link #roomCreated} applies the admin's default rules, so a room created by naming
 *       convention comes up already bridged.</li>
 * </ul>
 */
public class MucEventBridge implements MUCEventListener {

    private static final Logger Log = LoggerFactory.getLogger(MucEventBridge.class);

    private final RoomBindingStore bindings;
    private final RoomDefaults defaults;
    private final GeoChatEgress egress;
    private final MeshPresenceBridge presence;

    public MucEventBridge(RoomBindingStore bindings, RoomDefaults defaults,
                          GeoChatEgress egress, MeshPresenceBridge presence) {
        this.bindings = bindings;
        this.defaults = defaults;
        this.egress = egress;
        this.presence = presence;
    }

    @Override
    public void messageReceived(JID roomJID, JID user, String nickname, Message message) {
        if (roomJID == null || message == null) return;

        String body = message.getBody();
        if (body == null || body.isBlank()) return;      // typing notifications, subject changes

        String roomJid = roomJID.toBareJID();
        RoomBinding binding = bindings.forRoom(roomJid);
        if (binding == null || !binding.egressActive()) return;

        try {
            egress.send(roomJid, nickname, user, body);
        } catch (Exception e) {
            // A transmit failure must never propagate back into Openfire's MUC delivery path —
            // the message has already been delivered to the room's XMPP occupants.
            Log.warn("failed to relay a message from {} in {} onto the mesh", nickname, roomJid, e);
        }
    }

    @Override
    public void occupantJoined(JID roomJID, JID user, String nickname) {
        if (roomJID == null) return;
        try {
            presence.sendRosterTo(roomJID.toBareJID());
        } catch (Exception e) {
            Log.warn("could not announce the mesh roster to {}", roomJID, e);
        }
    }

    @Override
    public void roomCreated(long timestamp, JID roomJID) {
        if (roomJID == null || roomJID.getNode() == null) return;
        try {
            defaults.applyTo(roomJID.toBareJID());
        } catch (Exception e) {
            Log.warn("could not apply bridge defaults to {}", roomJID, e);
        }
    }

    @Override
    public void roomDestroyed(long timestamp, JID roomJID) {
        if (roomJID == null) return;
        // Leaving the binding behind would resurrect itself the moment a room of the same name is
        // recreated, silently bridging a room nobody configured.
        try {
            bindings.remove(roomJID.toBareJID());
        } catch (Exception e) {
            Log.warn("could not remove the binding for destroyed room {}", roomJID, e);
        }
    }

    // ── no-ops ──────────────────────────────────────────────────────────────────
    @Override public void roomClearChatHistory(long timestamp, JID roomJID) { }
    @Override public void occupantLeft(JID roomJID, JID user, String nickname) { }
    @Override public void occupantNickKicked(JID roomJID, String nickname) { }
    @Override public void nicknameChanged(JID roomJID, JID user, String oldNickname, String newNickname) { }
    @Override public void privateMessageRecieved(JID toJID, JID fromJID, Message message) { }
    @Override public void roomSubjectChanged(JID roomJID, JID user, String newSubject) { }
}
