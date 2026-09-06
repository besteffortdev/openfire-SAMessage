package com.igniterealtime.openfire.plugin.samessage;

import org.jivesoftware.util.JiveGlobals;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * Persists the room-to-ATAK-conversation bindings and answers lookups in both directions.
 *
 * <p>Storage is {@link JiveGlobals} keyed by room JID, with a separate index property listing the
 * bound rooms — the same shape the sister federation plugin uses, chosen again here because it
 * needs no schema, survives plugin reloads, and is visible and editable in the admin console's
 * system-properties page when something needs unpicking by hand.</p>
 *
 * <p>Both directions of lookup are hot paths: every inbound GeoChat message needs
 * {@link #forChatroom} and every outbound room message needs {@link #forRoom}, so a reverse index
 * is maintained alongside the forward map rather than scanning on each call.</p>
 */
public class RoomBindingStore {

    private static final Logger Log = LoggerFactory.getLogger(RoomBindingStore.class);

    private static final String PROP_INDEX = "plugin.samessage.rooms";
    private static final String PROP_PREFIX = "plugin.samessage.room.";

    /** roomJid → binding. */
    private final Map<String, RoomBinding> byRoom = new ConcurrentHashMap<>();

    /**
     * Lower-cased ATAK chatroom name → room JIDs bound to it. Several rooms may legitimately
     * follow the same conversation (a team room and an "everything" archive room, say), so the
     * value is a list. Keyed case-insensitively because ATAK team names arrive with inconsistent
     * capitalisation across client versions.
     */
    private final Map<String, List<String>> byChatroom = new ConcurrentHashMap<>();

    // ── lifecycle ───────────────────────────────────────────────────────────────

    public synchronized void load() {
        byRoom.clear();
        byChatroom.clear();

        String index = JiveGlobals.getProperty(PROP_INDEX, "").strip();
        if (index.isEmpty()) return;

        for (String jid : index.split(",")) {
            jid = jid.strip();
            if (jid.isEmpty()) continue;
            try {
                byRoom.put(jid, read(jid));
            } catch (Exception e) {
                Log.warn("skipping unreadable binding for {}: {}", jid, e.getMessage());
            }
        }
        reindex();
        Log.info("loaded {} room binding(s)", byRoom.size());
    }

    private RoomBinding read(String roomJid) {
        RoomBinding b = new RoomBinding(roomJid);
        String p = PROP_PREFIX + roomJid + ".";
        b.enabled = JiveGlobals.getBooleanProperty(p + "enabled", false);
        b.chatroom = JiveGlobals.getProperty(p + "chatroom", com.igniterealtime.openfire.plugin.samessage.cot.GeoChatMessage.ALL_CHAT_ROOMS);
        b.showMeshOccupants = JiveGlobals.getBooleanProperty(p + "occupants", true);
        b.egressMaxPerMinute = JiveGlobals.getIntProperty(p + "rate", 0);
        try {
            b.direction = RoomBinding.Direction.valueOf(
                JiveGlobals.getProperty(p + "direction", RoomBinding.Direction.BOTH.name()));
        } catch (IllegalArgumentException e) {
            // A hand-edited or downgraded value must not disable the binding silently.
            Log.warn("{}: unrecognised direction, defaulting to BOTH", roomJid);
            b.direction = RoomBinding.Direction.BOTH;
        }
        return b;
    }

    // ── mutation ────────────────────────────────────────────────────────────────

    /** Creates or replaces a binding and writes it through to storage. */
    public synchronized void save(RoomBinding binding) {
        if (binding == null || binding.roomJid == null || binding.roomJid.isBlank()) {
            throw new IllegalArgumentException("binding needs a room JID");
        }
        if (binding.chatroom == null || binding.chatroom.isBlank()) {
            throw new IllegalArgumentException("binding needs an ATAK chatroom name");
        }

        String p = PROP_PREFIX + binding.roomJid + ".";
        JiveGlobals.setProperty(p + "enabled", Boolean.toString(binding.enabled));
        JiveGlobals.setProperty(p + "chatroom", binding.chatroom);
        JiveGlobals.setProperty(p + "direction", binding.direction.name());
        JiveGlobals.setProperty(p + "occupants", Boolean.toString(binding.showMeshOccupants));
        JiveGlobals.setProperty(p + "rate", Integer.toString(binding.egressMaxPerMinute));

        byRoom.put(binding.roomJid, binding.copy());
        writeIndex();
        reindex();
        Log.info("saved {}", binding);
    }

    /** Removes a binding entirely. The MUC room itself is untouched. */
    public synchronized void remove(String roomJid) {
        if (byRoom.remove(roomJid) == null) return;

        String p = PROP_PREFIX + roomJid + ".";
        for (String key : new String[] {"enabled", "chatroom", "direction", "occupants", "rate"}) {
            JiveGlobals.deleteProperty(p + key);
        }
        writeIndex();
        reindex();
        Log.info("removed binding for {}", roomJid);
    }

    private void writeIndex() {
        JiveGlobals.setProperty(PROP_INDEX, String.join(",", byRoom.keySet()));
    }

    private void reindex() {
        Map<String, List<String>> rebuilt = new ConcurrentHashMap<>();
        for (RoomBinding b : byRoom.values()) {
            if (b.chatroom == null) continue;
            rebuilt.computeIfAbsent(key(b.chatroom), k -> new ArrayList<>()).add(b.roomJid);
        }
        byChatroom.clear();
        byChatroom.putAll(rebuilt);
    }

    // ── lookup ──────────────────────────────────────────────────────────────────

    /** The binding for a room, or null if the room is not bridged. */
    public RoomBinding forRoom(String roomJid) {
        return roomJid == null ? null : byRoom.get(roomJid);
    }

    /**
     * Every binding whose ATAK conversation matches, whether or not it is currently active —
     * callers filter on {@link RoomBinding#ingressActive()} so that a disabled binding can still
     * be reported in diagnostics rather than looking like a missing one.
     */
    public List<RoomBinding> forChatroom(String chatroom) {
        if (chatroom == null) return List.of();
        List<String> jids = byChatroom.get(key(chatroom));
        if (jids == null) return List.of();
        return jids.stream().map(byRoom::get).filter(java.util.Objects::nonNull).collect(Collectors.toList());
    }

    public Collection<RoomBinding> all() {
        return new ArrayList<>(byRoom.values());
    }

    public int size() {
        return byRoom.size();
    }

    /** The distinct ATAK conversations any enabled binding is listening to. */
    public List<String> activeChatrooms() {
        return byRoom.values().stream()
            .filter(RoomBinding::ingressActive)
            .map(b -> b.chatroom)
            .distinct()
            .collect(Collectors.toList());
    }

    private static String key(String chatroom) {
        return chatroom.strip().toLowerCase(Locale.ROOT);
    }
}
