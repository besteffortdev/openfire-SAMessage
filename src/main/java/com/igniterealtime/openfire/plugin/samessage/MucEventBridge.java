package com.igniterealtime.openfire.plugin.samessage;

import com.igniterealtime.openfire.plugin.samessage.bridge.GeoChatEgress;
import com.igniterealtime.openfire.plugin.samessage.bridge.MeshContactBeacon;
import com.igniterealtime.openfire.plugin.samessage.bridge.MeshPresenceBridge;
import com.igniterealtime.openfire.plugin.samessage.bridge.MucInjector;
import org.jivesoftware.openfire.muc.MUCEventListener;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.xmpp.packet.JID;
import org.xmpp.packet.Message;

import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

/**
 * The plugin's MUC event listener: relays room messages onto the mesh, keeps mesh occupants in step
 * with real ones, announces real ones on the mesh, applies the room defaults to new rooms and drops
 * the binding of a destroyed room.
 */
public class MucEventBridge implements MUCEventListener {

    private static final Logger Log = LoggerFactory.getLogger(MucEventBridge.class);

    private final RoomBindingStore bindings;
    private final RoomDefaults defaults;
    private final GeoChatEgress egress;
    private final MeshPresenceBridge presence;
    private final MeshContactBeacon beacon;
    private final MucInjector injector;
    private final Executor offThread;

    public MucEventBridge(RoomBindingStore bindings, RoomDefaults defaults, GeoChatEgress egress,
                          MeshPresenceBridge presence, MeshContactBeacon beacon,
                          MucInjector injector, Executor offThread) {
        this.bindings = bindings;
        this.defaults = defaults;
        this.egress = egress;
        this.presence = presence;
        this.beacon = beacon;
        this.injector = injector;
        this.offThread = offThread;
    }

    /**
     * Runs room-roster work on the plugin's own thread. These events fire inside the MUC service,
     * and joining or withdrawing mesh occupants routes stanzas back into it.
     */
    private void later(String what, Runnable work) {
        try {
            offThread.execute(() -> {
                try {
                    work.run();
                } catch (RuntimeException e) {
                    Log.warn("could not {}", what, e);
                }
            });
        } catch (RejectedExecutionException shuttingDown) {
            // The bridge is stopping and is about to withdraw every occupant anyway.
            Log.debug("skipped '{}': the bridge is shutting down", what);
        }
    }

    /** Relays a message posted in a bridged room onto the mesh. */
    @Override
    public void messageReceived(JID roomJID, JID user, String nickname, Message message) {
        if (roomJID == null || message == null) return;

        // The XMPP-side loop guard: GeoChat the bridge injected comes back through here like any message.
        if (injector.isMeshJid(user)) return;

        String body = message.getBody();
        if (body == null || body.isBlank()) return;      // typing notifications, subject changes

        String roomJid = roomJID.toBareJID();
        RoomBinding binding = bindings.forRoom(roomJid);
        if (binding == null || !binding.egressActive()) return;

        try {
            egress.send(roomJid, nickname, user, body);
        } catch (RuntimeException e) {
            // The room has already delivered the message; a transmit failure must not reach MUC.
            Log.warn("failed to relay a message from {} in {} onto the mesh", nickname, roomJid, e);
        }
    }

    /**
     * Re-syncs the room's mesh occupants, giving a contact whose earlier join was refused another try,
     * and announces the newcomer on the mesh if the room relays there.
     */
    @Override
    public void occupantJoined(JID roomJID, JID user, String nickname) {
        if (roomJID == null || injector.isMeshJid(user)) return;    // our own joins, re-entrantly
        String roomJid = roomJID.toBareJID();
        later("sync the mesh roster into " + roomJid, () -> presence.syncRoom(roomJid));
        syncRoomPresence(roomJid);
    }

    /**
     * Withdraws the mesh occupants once the last real one leaves, so a temporary room can close, and
     * withdraws the leaver from the mesh unless another bridged room or a conversation holds them.
     */
    @Override
    public void occupantLeft(JID roomJID, JID user, String nickname) {
        if (roomJID == null || injector.isMeshJid(user)) return;    // our own leaves, re-entrantly
        String roomJid = roomJID.toBareJID();
        later("release " + roomJid + " after its last occupant left",
            () -> injector.releaseIfDeserted(roomJid));
        syncRoomPresence(roomJid);
    }

    /** Reconciles the room-presence beacons when a room that relays onto the mesh gains or loses someone. */
    private void syncRoomPresence(String roomJid) {
        if (beacon == null || !beacon.roomsEnabled()) return;
        RoomBinding binding = bindings.forRoom(roomJid);
        if (binding == null || !binding.egressActive()) return;
        later("announce the occupants of " + roomJid + " on the mesh", beacon::syncRooms);
    }

    /** Bridges a new room whose name matches a default rule. */
    @Override
    public void roomCreated(long timestamp, JID roomJID) {
        if (roomJID == null || roomJID.getNode() == null) return;
        try {
            defaults.applyTo(roomJID.toBareJID());
        } catch (RuntimeException e) {
            Log.warn("could not apply bridge defaults to {}", roomJID, e);
        }
    }

    /** Drops the binding, so a new room of the same name is not bridged without anyone choosing to. */
    @Override
    public void roomDestroyed(long timestamp, JID roomJID) {
        if (roomJID == null) return;
        try {
            bindings.remove(roomJID.toBareJID());
        } catch (RuntimeException e) {
            Log.warn("could not remove the binding for destroyed room {}", roomJID, e);
        }
        // Its occupants may hold no other reason to stay announced.
        if (beacon != null && beacon.roomsEnabled()) {
            later("withdraw the occupants of destroyed room " + roomJID + " from the mesh", beacon::syncRooms);
        }
    }

    @Override public void roomClearChatHistory(long timestamp, JID roomJID) { }
    @Override public void occupantNickKicked(JID roomJID, String nickname) { }
    @Override public void nicknameChanged(JID roomJID, JID user, String oldNickname, String newNickname) { }
    @Override public void privateMessageRecieved(JID toJID, JID fromJID, Message message) { }
    @Override public void roomSubjectChanged(JID roomJID, JID user, String newSubject) { }
}
