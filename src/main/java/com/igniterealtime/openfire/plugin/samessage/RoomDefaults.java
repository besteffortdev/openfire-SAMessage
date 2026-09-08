package com.igniterealtime.openfire.plugin.samessage;

import org.jivesoftware.util.JiveGlobals;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Rules that bind a room to an ATAK conversation the moment it is created.
 *
 * <p>This is how the bridge covers room <em>creation</em>. Openfire's "Create New Room" page is a
 * core precompiled JSP that a plugin cannot add fields to, so instead an admin writes rules here
 * once and any room whose name matches comes up already bridged — no manual step, and no chance of
 * someone creating the room and forgetting.</p>
 *
 * <p>A rule is {@code pattern=chatroom}, where {@code pattern} matches the room's node with
 * {@code *} as a wildcard. The first matching rule wins, so specific rules can be listed above
 * general ones:</p>
 * <pre>
 *   cyan-*=Cyan
 *   red-*=Red
 *   mesh-*=All Chat Rooms
 * </pre>
 */
public class RoomDefaults {

    private static final Logger Log = LoggerFactory.getLogger(RoomDefaults.class);

    private static final String PROP_RULES = "plugin.samessage.defaults.rules";
    private static final String PROP_DIRECTION = "plugin.samessage.defaults.direction";
    private static final String PROP_OCCUPANTS = "plugin.samessage.defaults.occupants";

    /** One rule: a room-name pattern and the ATAK conversation to bind matching rooms to. */
    public record Rule(String pattern, String chatroom) {

        /**
         * Matches the room node against the pattern, {@code *} matching any run of characters.
         *
         * <p>Case is folded on the inputs before the regex is assembled, never on the assembled
         * regex — lower-casing a pattern containing {@code \Q}/{@code \E} quoting turns it into
         * {@code \q}/{@code \e}, and {@code \e} is the escape character, so the pattern would
         * quietly stop matching anything.</p>
         */
        public boolean matches(String roomNode) {
            if (roomNode == null || pattern == null) return false;

            String node = roomNode.toLowerCase(Locale.ROOT);
            String folded = pattern.strip().toLowerCase(Locale.ROOT);

            StringBuilder regex = new StringBuilder();
            String[] literals = folded.split("\\*", -1);
            for (int i = 0; i < literals.length; i++) {
                if (i > 0) regex.append(".*");
                if (!literals[i].isEmpty()) regex.append(java.util.regex.Pattern.quote(literals[i]));
            }
            try {
                return node.matches(regex.toString());
            } catch (java.util.regex.PatternSyntaxException e) {
                // Every literal is Pattern.quote'd above, so this needs a pattern that survived
                // quoting to reach here. No match is the safe answer: a rule that cannot be
                // compiled must not bridge a room by accident.
                return false;
            }
        }
    }

    private final RoomBindingStore bindings;
    private volatile List<Rule> rules = new ArrayList<>();

    public RoomDefaults(RoomBindingStore bindings) {
        this.bindings = bindings;
        load();
    }

    public final void load() {
        List<Rule> parsed = new ArrayList<>();
        String raw = JiveGlobals.getProperty(PROP_RULES, "").strip();
        if (!raw.isEmpty()) {
            for (String line : raw.split("[\\r\\n,]+")) {
                line = line.strip();
                if (line.isEmpty() || line.startsWith("#")) continue;
                int eq = line.indexOf('=');
                if (eq <= 0 || eq == line.length() - 1) {
                    Log.warn("ignoring malformed default rule '{}' (expected pattern=chatroom)", line);
                    continue;
                }
                parsed.add(new Rule(line.substring(0, eq).strip(), line.substring(eq + 1).strip()));
            }
        }
        rules = parsed;
        if (!parsed.isEmpty()) Log.info("loaded {} room default rule(s)", parsed.size());
    }

    public List<Rule> rules() {
        return new ArrayList<>(rules);
    }

    /** Replaces the rule set, as {@code pattern=chatroom} lines. */
    public void setRules(String raw) {
        JiveGlobals.setProperty(PROP_RULES, raw == null ? "" : raw);
        load();
    }

    public RoomBinding.Direction defaultDirection() {
        try {
            return RoomBinding.Direction.valueOf(
                JiveGlobals.getProperty(PROP_DIRECTION, RoomBinding.Direction.BOTH.name()));
        } catch (IllegalArgumentException e) {
            return RoomBinding.Direction.BOTH;
        }
    }

    public boolean defaultShowOccupants() {
        return JiveGlobals.getBooleanProperty(PROP_OCCUPANTS, true);
    }

    public void setDefaults(RoomBinding.Direction direction, boolean showOccupants) {
        JiveGlobals.setProperty(PROP_DIRECTION, direction.name());
        JiveGlobals.setProperty(PROP_OCCUPANTS, Boolean.toString(showOccupants));
    }

    /**
     * Binds a newly created room if any rule matches its name. An existing binding is left alone —
     * a room recreated under a name someone has since configured by hand must keep that
     * configuration.
     */
    public void applyTo(String roomJid) {
        if (roomJid == null || bindings.forRoom(roomJid) != null) return;

        String node = roomJid.contains("@") ? roomJid.substring(0, roomJid.indexOf('@')) : roomJid;
        for (Rule rule : rules) {
            if (!rule.matches(node)) continue;

            RoomBinding binding = new RoomBinding(roomJid);
            binding.enabled = true;
            binding.chatroom = rule.chatroom();
            binding.direction = defaultDirection();
            binding.showMeshOccupants = defaultShowOccupants();
            bindings.save(binding);
            Log.info("room {} matched default rule '{}' and is now bridged to '{}'",
                roomJid, rule.pattern(), rule.chatroom());
            return;
        }
    }
}
