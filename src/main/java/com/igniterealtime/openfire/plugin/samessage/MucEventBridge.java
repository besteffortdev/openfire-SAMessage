package com.igniterealtime.openfire.plugin.samessage;

import com.igniterealtime.openfire.plugin.samessage.bridge.GeoChatEgress;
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
 * The single {@link MUCEventListener} registration, doing three unrelated jobs — Openfire
 * dispatches every event to every registered listener regardless, so splitting these into separate
 * objects would buy nothing.
 *
 * <ul>
 *   <li>{@link #messageReceived} is the XMPP→mesh trigger: a message posted in a bridged room goes
 *       out over the radio.</li>
 *   <li>{@link #occupantJoined} re-syncs the mesh roster into the room, catching contacts whose
 *       join was refused earlier.</li>
 *   <li>{@link #occupantLeft} lets a deserted non-persistent room die instead of being held open
 *       by mesh occupants.</li>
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
    private final MucInjector injector;
    private final Executor offThread;

    public MucEventBridge(RoomBindingStore bindings, RoomDefaults defaults, GeoChatEgress egress,
                          MeshPresenceBridge presence, MucInjector injector, Executor offThread) {
        this.bindings = bindings;
        this.defaults = defaults;
        this.egress = egress;
        this.presence = presence;
        this.injector = injector;
        this.offThread = offThread;
    }

    /**
     * Runs a room-roster change away from the thread that reported the event.
     *
     * <p>Openfire fires these listeners from inside the MUC service, on the thread that is
     * processing the stanza and holding the room's lock. Joining or withdrawing mesh occupants
     * means routing stanzas back into that same service, so doing it inline would re-enter MUC from
     * within its own callback and make a real user's join wait on presence being broadcast for
     * every mesh contact in the room. The room lock is reentrant, so this is a latency and
     * clarity fix rather than a deadlock fix — but it is not a good place to rely on that.</p>
     */
    private void later(String what, Runnable work) {
        try {
            offThread.execute(() -> {
                try {
                    work.run();
                } catch (Exception e) {
                    Log.warn("could not {}", what, e);
                }
            });
        } catch (RejectedExecutionException shuttingDown) {
            // The bridge is stopping and is about to withdraw every occupant anyway.
            Log.debug("skipped '{}': the bridge is shutting down", what);
        }
    }

    @Override
    public void messageReceived(JID roomJID, JID user, String nickname, Message message) {
        if (roomJID == null || message == null) return;

        // THE loop guard on the XMPP side. Mesh contacts are real occupants now, so GeoChat the
        // bridge injects comes back through this listener exactly like any other room message —
        // and relaying it would transmit every received message straight back onto the mesh, where
        // the sender's own client would show it echoed under its own callsign.
        if (injector.isMeshJid(user)) return;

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
        if (roomJID == null || injector.isMeshJid(user)) return;    // our own joins, re-entrantly
        String roomJid = roomJID.toBareJID();
        later("sync the mesh roster into " + roomJid, () -> presence.syncRoom(roomJid));
    }

    /**
     * Mesh contacts never leave on their own, so a non-persistent room they are in would outlive
     * everyone who could see it. When the last real occupant goes, so do they.
     */
    @Override
    public void occupantLeft(JID roomJID, JID user, String nickname) {
        if (roomJID == null || injector.isMeshJid(user)) return;    // our own leaves, re-entrantly
        String roomJid = roomJID.toBareJID();
        later("release " + roomJid + " after its last occupant left",
            () -> injector.releaseIfDeserted(roomJid));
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
    @Override public void occupantNickKicked(JID roomJID, String nickname) { }
    @Override public void nicknameChanged(JID roomJID, JID user, String oldNickname, String newNickname) { }
    @Override public void privateMessageRecieved(JID toJID, JID fromJID, Message message) { }
    @Override public void roomSubjectChanged(JID roomJID, JID user, String newSubject) { }
}
