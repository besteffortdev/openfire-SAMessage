package com.igniterealtime.openfire.plugin.samessage;

import com.igniterealtime.openfire.plugin.samessage.cot.GeoChatMessage;

/**
 * Ties one Openfire MUC room to one ATAK conversation.
 *
 * <p>The ATAK side is named by a plain string because that is genuinely all ATAK uses: the literal
 * {@code "All Chat Rooms"} for an unaddressed broadcast, or a team name ({@code "Cyan"},
 * {@code "Red"}) for team chat. Teams are the group boundary operators actually work in, which is
 * why a room binds to one rather than to a list of individuals.</p>
 */
public class RoomBinding {

    /** Which way messages are allowed to flow across the bridge. */
    public enum Direction {
        /** Mesh operators and XMPP users see each other's messages. */
        BOTH,
        /** Mesh traffic appears in the room, but the room never transmits. A listening post. */
        MESH_TO_XMPP,
        /** The room transmits to the mesh but does not show mesh traffic. Broadcast-only. */
        XMPP_TO_MESH;

        public boolean allowsIngress() {
            return this == BOTH || this == MESH_TO_XMPP;
        }

        public boolean allowsEgress() {
            return this == BOTH || this == XMPP_TO_MESH;
        }
    }

    /** Bare room JID, {@code node@conference.example.org}. */
    public String roomJid;

    /** Whether this binding does anything at all. */
    public boolean enabled;

    /** The ATAK conversation name — {@code "All Chat Rooms"} or a team name. */
    public String chatroom = GeoChatMessage.ALL_CHAT_ROOMS;

    public Direction direction = Direction.BOTH;

    /**
     * Whether mesh contacts appear in the room's occupant list. On by default: seeing who is
     * actually reachable on the radio side is most of the value of the bridge, and it costs
     * nothing on the wire — the presence is synthesised locally from SA traffic the plugin is
     * already receiving.
     */
    public boolean showMeshOccupants = true;

    /** Per-room outbound cap; 0 means "use the server-wide limit". */
    public int egressMaxPerMinute;

    public RoomBinding() {
    }

    public RoomBinding(String roomJid) {
        this.roomJid = roomJid;
    }

    /** True when this binding should relay mesh traffic into the room right now. */
    public boolean ingressActive() {
        return enabled && direction.allowsIngress();
    }

    /** True when this binding should relay room traffic onto the mesh right now. */
    public boolean egressActive() {
        return enabled && direction.allowsEgress();
    }

    public boolean isBroadcast() {
        return GeoChatMessage.ALL_CHAT_ROOMS.equals(chatroom);
    }

    public RoomBinding copy() {
        RoomBinding c = new RoomBinding(roomJid);
        c.enabled = enabled;
        c.chatroom = chatroom;
        c.direction = direction;
        c.showMeshOccupants = showMeshOccupants;
        c.egressMaxPerMinute = egressMaxPerMinute;
        return c;
    }

    @Override
    public String toString() {
        return "RoomBinding[" + roomJid + " <-> " + chatroom + ", " + direction
            + (enabled ? "" : ", disabled") + "]";
    }
}
