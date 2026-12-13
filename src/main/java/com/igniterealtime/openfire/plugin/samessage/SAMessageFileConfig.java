package com.igniterealtime.openfire.plugin.samessage;

import com.igniterealtime.openfire.plugin.samessage.net.SourceFilter;
import org.dom4j.Document;
import org.dom4j.DocumentException;
import org.dom4j.Element;
import org.dom4j.io.SAXReader;
import org.jivesoftware.util.JiveGlobals;
import org.jivesoftware.util.SystemProperty;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.xml.sax.SAXException;
import org.xmpp.packet.JID;

import java.io.File;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Predicate;

/**
 * Applies the {@code <samessage>} block of {@code conf/openfire.xml} through the same methods the
 * admin console uses. Declare-only: what the file omits is left alone, and the file is never
 * written. The format is documented in the README under "Declarative config".
 */
public class SAMessageFileConfig {

    private static final Logger Log = LoggerFactory.getLogger(SAMessageFileConfig.class);

    /** Enough warnings to see the shape of a mistake; past that the file itself is the problem. */
    private static final int MAX_WARNINGS = 20;

    /** The element read from {@code openfire.xml}; Openfire ignores elements it does not know. */
    private static final String CONFIG_ELEMENT = "samessage";

    /** Anything at all, including empty, which is a meaningful value for the interface. */
    private static final Predicate<String> ANYTHING = v -> true;

    /** A multicast address: non-empty and with nothing in it that could be two arguments. */
    private static final Predicate<String> ADDRESS =
        v -> !v.isEmpty() && v.chars().noneMatch(Character::isWhitespace);

    /** One DNS label: the component subdomain is prefixed to the XMPP domain. */
    private static final Predicate<String> LABEL = v -> v.matches("[A-Za-z0-9][A-Za-z0-9-]*");

    private static final Predicate<String> NOT_EMPTY = v -> !v.isEmpty();

    /** Sender addresses and subnets, every entry parseable; empty ignores no one. */
    private static final Predicate<String> SOURCES = v -> SourceFilter.parse(v).rejected().isEmpty();

    private static final Predicate<String> PROTOCOL =
        v -> v.equalsIgnoreCase("auto") || v.equals("0") || v.equals("1");

    /** ATAK's fixed team palette, in the client's own spelling; a client ignores any other team. */
    static final List<String> ATAK_TEAMS = List.of("White", "Yellow", "Orange", "Magenta", "Red",
        "Maroon", "Purple", "Dark Blue", "Blue", "Cyan", "Teal", "Green", "Dark Green", "Brown");

    /** What one pass over the file did; shown on the settings page. */
    public record IngestResult(boolean blockPresent, int settingsUpdated, int rulesUpdated,
                               int roomsAdded, int roomsUpdated, List<String> warnings) {

        static final IngestResult EMPTY = new IngestResult(false, 0, 0, 0, 0, List.of());

        /** Total changes applied — zero means the file agreed with the server already. */
        public int changes() {
            return settingsUpdated + rulesUpdated + roomsAdded + roomsUpdated;
        }
    }

    private volatile IngestResult lastResult = IngestResult.EMPTY;
    private volatile Long lastLoadedAtMillis;

    /** The {@code conf/openfire.xml} this reads. */
    public Path configFile() {
        return JiveGlobals.getHomePath().resolve("conf").resolve("openfire.xml");
    }

    public IngestResult lastResult() {
        return lastResult;
    }

    /** When the file was last read, or null if it never has been. */
    public Long lastLoadedAtMillis() {
        return lastLoadedAtMillis;
    }

    /** A reader that refuses DTDs and external entities (CERT IDS17-J); defence in depth for an admin-owned file. */
    private static SAXReader hardenedReader() throws SAXException {
        SAXReader reader = new SAXReader();
        reader.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        reader.setFeature("http://xml.org/sax/features/external-general-entities", false);
        reader.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        reader.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
        return reader;
    }

    /**
     * Parses {@code conf/openfire.xml} and applies any {@code <samessage>} block. Never throws, since
     * it runs at plugin start; what it could not use comes back as warnings and is logged.
     */
    public IngestResult ingest(SAMessageManager manager) {
        File file = configFile().toFile();
        if (!file.isFile()) {
            Log.info("no {} — skipping file-based configuration", file);
            return remember(IngestResult.EMPTY);
        }

        Element root;
        try {
            Document doc = hardenedReader().read(file);
            Element jive = doc.getRootElement();
            root = jive == null ? null : jive.element(CONFIG_ELEMENT);
        } catch (DocumentException | SAXException e) {
            Log.warn("could not parse {} for bridge configuration", file, e);
            return remember(IngestResult.EMPTY);
        }

        if (root == null) {
            Log.info("no <{}> block in {} — skipping file-based configuration", CONFIG_ELEMENT, file);
            return remember(IngestResult.EMPTY);
        }

        List<String> warnings = new ArrayList<>();
        int settings = applyBool(root, "enabled", SAMessageProperties.ENABLED, warnings)
            + applyMesh(root.element("mesh"), warnings)
            + applyBehaviour(root.element("behaviour"), warnings)
            + applyRoster(root.element("roster"), warnings)
            + applyPresence(root.element("presence"), warnings)
            + applyDelivery(root.element("delivery"), warnings)
            + applyContacts(root.element("contacts"), warnings);

        int rules = applyDefaults(manager, root.element("defaults"), warnings);

        int added = 0;
        int updated = 0;
        Element roomsEl = root.element("rooms");
        if (roomsEl != null) {
            for (Element roomEl : roomsEl.elements("room")) {
                int[] counts = applyRoom(manager, roomEl, warnings);
                added += counts[0];
                updated += counts[1];
            }
        }

        IngestResult result =
            new IngestResult(true, settings, rules, added, updated, List.copyOf(warnings));
        Log.info("read <{}> from {}: {} setting(s), {} rule set(s), {} room(s) added, "
                + "{} room(s) updated{}",
            CONFIG_ELEMENT, file, settings, rules, added, updated,
            warnings.isEmpty() ? "" : ", " + warnings.size() + " warning(s)");
        for (String w : warnings) Log.warn("{}: {}", file.getName(), w);
        return remember(result);
    }

    private IngestResult remember(IngestResult result) {
        lastResult = result;
        lastLoadedAtMillis = System.currentTimeMillis();
        return result;
    }

    /**
     * {@code <mesh>}: interface, TTL, loopback, subdomain, ignored senders, TAK Servers and sending as
     * the operators they relay, and the three sockets' groups and ports.
     */
    private int applyMesh(Element mesh, List<String> warnings) {
        if (mesh == null) return 0;

        int updated =
            applyString(mesh, "interface", SAMessageProperties.INTERFACE, ANYTHING, null, warnings)
            + applyInt(mesh, "ttl", SAMessageProperties.TTL, warnings)
            + applyBool(mesh, "loopback", SAMessageProperties.LOOPBACK, warnings)
            + applyString(mesh, "subdomain", SAMessageProperties.MESH_SUBDOMAIN, LABEL,
                "a single name such as 'mesh'", warnings)
            + applyString(mesh, "ignoredSources", SAMessageProperties.IGNORED_SOURCES, SOURCES,
                "IP addresses or subnets such as '203.0.113.5, 198.51.100.0/24'", warnings)
            + applyString(mesh, "takServers", SAMessageProperties.TAK_SERVERS, SOURCES,
                "IP addresses or subnets such as '203.0.113.5, 198.51.100.0/24'", warnings)
            + applyBool(mesh, "relayedIdentities", SAMessageProperties.RELAYED_IDENTITIES, warnings);

        Element sa = mesh.element("sa");
        if (sa != null) {
            updated += applyString(sa, "group", SAMessageProperties.SA_GROUP, ADDRESS,
                "a multicast address", warnings);
            updated += applyInt(sa, "port", SAMessageProperties.SA_PORT, warnings);
        }
        Element chat = mesh.element("geochat");
        if (chat != null) {
            updated += applyString(chat, "group", SAMessageProperties.CHAT_GROUP, ADDRESS,
                "a multicast address", warnings);
            updated += applyInt(chat, "port", SAMessageProperties.CHAT_PORT, warnings);
        }
        Element unicast = mesh.element("unicast");
        if (unicast != null) {
            updated += applyInt(unicast, "port", SAMessageProperties.UNICAST_PORT, warnings);
        }
        return updated;
    }

    /** {@code <presence>}: whether XMPP users are announced on the mesh as ATAK contacts, and as what. */
    private int applyPresence(Element presence, List<String> warnings) {
        if (presence == null) return 0;

        return applyBool(presence, "announce", SAMessageProperties.MESH_PRESENCE, warnings)
            + applyBool(presence, "rooms", SAMessageProperties.MESH_PRESENCE_ROOMS, warnings)
            + applyTeam(presence, warnings)
            + applyString(presence, "role", SAMessageProperties.MESH_ROLE, NOT_EMPTY,
                "a non-empty role", warnings)
            + applyInt(presence, "staleSeconds",
                SAMessageProperties.MESH_CONTACT_STALE_SECONDS, warnings)
            + applyInt(presence, "activeTtlSeconds",
                SAMessageProperties.MESH_ACTIVE_TTL_SECONDS, warnings)
            + applyInt(presence, "firstMessageDelayMillis",
                SAMessageProperties.FIRST_MESSAGE_DELAY_MILLIS, warnings);
    }

    /**
     * {@code <contacts>}: keeping operators who are off the air, the messages held for them, search,
     * and the contact feed for clients such as TAKconvo.
     */
    private int applyContacts(Element contacts, List<String> warnings) {
        if (contacts == null) return 0;

        return applyBool(contacts, "keepOffline", SAMessageProperties.KEEP_OFFLINE_CONTACTS, warnings)
            + applyInt(contacts, "retentionDays", SAMessageProperties.CONTACT_RETENTION_DAYS, warnings)
            + applyInt(contacts, "holdMessagesHours", SAMessageProperties.HOLD_MESSAGES_HOURS, warnings)
            + applyBool(contacts, "search", SAMessageProperties.SEARCH, warnings)
            + applyBool(contacts, "feed", SAMessageProperties.CONTACT_FEED, warnings)
            + applyString(contacts, "feedVisibleTo", SAMessageProperties.CONTACT_FEED_VISIBLE_TO,
                ANYTHING, null, warnings);
    }

    /** {@code <delivery>}: receipts, and retransmitting messages until the mesh has read them. */
    private int applyDelivery(Element delivery, List<String> warnings) {
        if (delivery == null) return 0;

        return applyBool(delivery, "receipts", SAMessageProperties.RECEIPTS, warnings)
            + applyBool(delivery, "retryUntilRead", SAMessageProperties.RETRY_UNTIL_READ, warnings)
            + applyBool(delivery, "retryRooms", SAMessageProperties.RETRY_ROOM_MESSAGES, warnings)
            + applyInt(delivery, "retryIntervalSeconds", SAMessageProperties.RETRY_INTERVAL_SECONDS, warnings)
            + applyInt(delivery, "retryWindowSeconds", SAMessageProperties.RETRY_WINDOW_SECONDS, warnings);
    }

    /**
     * {@code team}, matched against ATAK's palette and stored in its spelling. ATAK ignores any other
     * value, so a typo would look like the feature not working.
     */
    private int applyTeam(Element presence, List<String> warnings) {
        String raw = presence.attributeValue("team");
        if (raw == null) return 0;

        String declared = team(raw);
        if (declared == null) {
            warn(warnings, describe(presence, "team", raw) + " is not one of ATAK's teams ("
                + String.join(", ", ATAK_TEAMS) + "), ignored");
            return 0;
        }
        if (declared.equals(SAMessageProperties.MESH_TEAM.getValue())) return 0;
        SAMessageProperties.MESH_TEAM.setValue(declared);
        return 1;
    }

    /** {@code <behaviour>} — the settings that shape traffic rather than the connection. */
    private int applyBehaviour(Element behaviour, List<String> warnings) {
        if (behaviour == null) return 0;

        return applyString(behaviour, "protocol", SAMessageProperties.PROTOCOL_VERSION, PROTOCOL,
                "'auto', '0' or '1'", warnings)
            + applyInt(behaviour, "egressPerMinute", SAMessageProperties.EGRESS_MAX_PER_MINUTE, warnings)
            + applyInt(behaviour, "contactGraceSeconds",
                SAMessageProperties.CONTACT_STALE_GRACE_SECONDS, warnings)
            + applyInt(behaviour, "announceSeconds",
                SAMessageProperties.TAK_CONTROL_INTERVAL_SECONDS, warnings)
            + applyString(behaviour, "uidPrefix", SAMessageProperties.UID_PREFIX, NOT_EMPTY,
                "a non-empty prefix", warnings)
            + applyString(behaviour, "flowTag", SAMessageProperties.FLOW_TAG, NOT_EMPTY,
                "a non-empty tag", warnings)
            + applyString(behaviour, "remarksSource", SAMessageProperties.REMARKS_SOURCE_PREFIX,
                NOT_EMPTY, "a non-empty prefix", warnings);
    }

    /**
     * {@code <roster>}: contact-list sharing, its group and audience, and one-to-one messages. An
     * empty {@code visibleTo} is valid and means everybody.
     */
    private int applyRoster(Element roster, List<String> warnings) {
        if (roster == null) return 0;

        return applyBool(roster, "sharing", SAMessageProperties.ROSTER_SHARING, warnings)
            + applyString(roster, "group", SAMessageProperties.ROSTER_GROUP, NOT_EMPTY,
                "a group name", warnings)
            + applyString(roster, "visibleTo", SAMessageProperties.ROSTER_VISIBLE_TO, ANYTHING,
                null, warnings)
            + applyBool(roster, "directMessages", SAMessageProperties.DIRECT_MESSAGES, warnings)
            + applyString(roster, "nicknameSuffix", SAMessageProperties.MESH_NICKNAME_SUFFIX,
                ANYTHING, null, warnings);
    }

    /**
     * {@code <defaults>} and its rules; returns 1 if anything changed. A declared rule list replaces
     * the stored one whole, because rule order carries meaning.
     */
    private int applyDefaults(SAMessageManager manager, Element defaults, List<String> warnings) {
        if (defaults == null) return 0;
        RoomDefaults store = manager.getDefaults();
        if (store == null) return 0;

        boolean changed = false;

        RoomBinding.Direction direction = store.defaultDirection();
        boolean occupants = store.defaultShowOccupants();

        String rawDirection = defaults.attributeValue("direction");
        if (rawDirection != null) {
            RoomBinding.Direction declared = direction(rawDirection);
            if (declared == null) {
                warn(warnings, describe(defaults, "direction", rawDirection) + " is not one of "
                    + "BOTH, MESH_TO_XMPP or XMPP_TO_MESH, ignored");
            } else if (declared != direction) {
                direction = declared;
                changed = true;
            }
        }

        Boolean declaredOccupants = boolAttr(defaults, "occupants", warnings);
        if (declaredOccupants != null && declaredOccupants != occupants) {
            occupants = declaredOccupants;
            changed = true;
        }

        if (changed) store.setDefaults(direction, occupants);

        List<RoomDefaults.Rule> declaredRules = rules(defaults, warnings);
        if (!declaredRules.isEmpty() && !declaredRules.equals(store.rules())) {
            StringBuilder text = new StringBuilder();
            for (RoomDefaults.Rule rule : declaredRules) {
                text.append(rule.pattern()).append('=').append(rule.chatroom()).append('\n');
            }
            store.setRules(text.toString());
            changed = true;
        }

        return changed ? 1 : 0;
    }

    /**
     * One {@code <room>}: creates the binding if it is new, otherwise updates only the declared
     * attributes. Returns {@code {added, updated}}, each 0 or 1.
     */
    private int[] applyRoom(SAMessageManager manager, Element roomEl, List<String> warnings) {
        String raw = roomEl.attributeValue("jid");
        String jid = roomJid(raw);
        if (jid == null) {
            warn(warnings, "skipped <room> with unusable jid '" + raw + "'");
            return new int[]{0, 0};
        }

        RoomBindingStore store = manager.getBindings();
        RoomBinding existing = store.forRoom(jid);
        boolean added = existing == null;
        RoomBinding binding = added ? newBinding(manager.getDefaults(), jid, roomEl, warnings) : existing.copy();
        if (binding == null) return new int[]{0, 0};

        boolean changed = updateBinding(binding, roomEl, warnings) || added;
        if (changed) store.save(binding);
        return new int[]{added ? 1 : 0, added || !changed ? 0 : 1};
    }

    /** A binding for a room the server has never seen, or null when the file names no conversation for it. */
    private static RoomBinding newBinding(RoomDefaults defaults, String jid, Element roomEl, List<String> warnings) {
        // No default conversation: guessing "All Chat Rooms" would wire the room to everyone.
        String chatroom = text(roomEl.attributeValue("chatroom"));
        if (chatroom == null) {
            warn(warnings, "skipped <room jid='" + jid + "'>: it is not configured on this "
                + "server yet and the file does not say which ATAK conversation to bind it to");
            return null;
        }
        RoomBinding binding = new RoomBinding(jid);
        binding.enabled = true;
        binding.chatroom = chatroom;
        binding.direction = defaults.defaultDirection();
        binding.showMeshOccupants = defaults.defaultShowOccupants();
        return binding;
    }

    /** Applies the attributes a {@code <room>} declares to a binding; true if any of them changed it. */
    private static boolean updateBinding(RoomBinding binding, Element roomEl, List<String> warnings) {
        boolean changed = false;

        String chatroom = text(roomEl.attributeValue("chatroom"));
        if (chatroom != null && !chatroom.equals(binding.chatroom)) {
            binding.chatroom = chatroom;
            changed = true;
        }

        Boolean enabled = boolAttr(roomEl, "enabled", warnings);
        if (enabled != null && enabled != binding.enabled) {
            binding.enabled = enabled;
            changed = true;
        }

        Boolean occupants = boolAttr(roomEl, "occupants", warnings);
        if (occupants != null && occupants != binding.showMeshOccupants) {
            binding.showMeshOccupants = occupants;
            changed = true;
        }

        String rawDirection = roomEl.attributeValue("direction");
        if (rawDirection != null) {
            RoomBinding.Direction declared = direction(rawDirection);
            if (declared == null) {
                warn(warnings, describe(roomEl, "direction", rawDirection) + " is not one of "
                    + "BOTH, MESH_TO_XMPP or XMPP_TO_MESH, ignored");
            } else if (declared != binding.direction) {
                binding.direction = declared;
                changed = true;
            }
        }

        String rawRate = roomEl.attributeValue("egressPerMinute");
        if (rawRate != null) {
            Integer rate = integer(rawRate);
            if (rate == null || rate < 0) {
                warn(warnings, describe(roomEl, "egressPerMinute", rawRate)
                    + " is not a message count (0 means 'use the server-wide limit'), ignored");
            } else if (rate != binding.egressMaxPerMinute) {
                binding.egressMaxPerMinute = rate;
                changed = true;
            }
        }
        return changed;
    }

    /**
     * Applies a string attribute; returns 1 when it was present, valid and different. {@code expectation}
     * completes the warning "… is not <em>expectation</em>".
     */
    private int applyString(Element el, String attr, SystemProperty<String> prop,
                            Predicate<String> valid, String expectation, List<String> warnings) {
        String raw = el.attributeValue(attr);
        if (raw == null) return 0;

        String declared = raw.strip();
        if (!valid.test(declared)) {
            warn(warnings, describe(el, attr, raw) + " is not " + expectation + ", ignored");
            return 0;
        }
        if (declared.equals(prop.getValue())) return 0;
        prop.setValue(declared);
        return 1;
    }

    /**
     * The same for an integer, range-checked by writing it and reading it back: {@link SystemProperty}
     * returns the default for an out-of-range value, so the bounds live only in {@link SAMessageProperties}.
     */
    private int applyInt(Element el, String attr, SystemProperty<Integer> prop, List<String> warnings) {
        String raw = el.attributeValue(attr);
        if (raw == null) return 0;

        Integer declared = integer(raw);
        if (declared == null) {
            warn(warnings, describe(el, attr, raw) + " is not a number, ignored");
            return 0;
        }

        int previous = prop.getValue();
        if (declared == previous) return 0;

        prop.setValue(declared);
        if (prop.getValue() != declared.intValue()) {
            prop.setValue(previous);
            warn(warnings, describe(el, attr, raw) + " is outside the range allowed for "
                + prop.getKey() + ", ignored");
            return 0;
        }
        return 1;
    }

    /** The same for a boolean property. */
    private int applyBool(Element el, String attr, SystemProperty<Boolean> prop, List<String> warnings) {
        Boolean declared = boolAttr(el, attr, warnings);
        // Compared unboxed: == on two Boolean references only works while both are cached instances.
        if (declared == null || declared.booleanValue() == prop.getValue()) return 0;
        prop.setValue(declared);
        return 1;
    }

    /**
     * A declared boolean, or null when absent or not exactly true or false. Strict because
     * {@code Boolean.parseBoolean} would read a typo such as "ture" as false.
     */
    static Boolean boolAttr(Element el, String attr, List<String> warnings) {
        String raw = el == null ? null : el.attributeValue(attr);
        if (raw == null) return null;

        String declared = raw.strip().toLowerCase(Locale.ROOT);
        if (declared.equals("true")) return Boolean.TRUE;
        if (declared.equals("false")) return Boolean.FALSE;
        warn(warnings, describe(el, attr, raw) + " is not 'true' or 'false', ignored");
        return null;
    }

    /**
     * The bare, prepped form of a declared room JID, or null if it cannot be one. Bindings are looked
     * up by the exact string Openfire produces, so case must be normalised here.
     */
    static String roomJid(String raw) {
        if (raw == null) return null;
        String declared = raw.strip();
        if (declared.isEmpty() || declared.length() > 3071) return null;   // RFC 7622 maximum
        try {
            JID jid = new JID(declared);
            // A bare domain is a MUC service, not a room, and binding one would match nothing.
            if (jid.getNode() == null || jid.getNode().isEmpty()) return null;
            return jid.toBareJID();
        } catch (IllegalArgumentException notAJid) {
            return null;
        }
    }

    /** A declared team in ATAK's own spelling, matched case-insensitively, or null if it names none. */
    static String team(String raw) {
        if (raw == null) return null;
        String declared = raw.strip();
        for (String known : ATAK_TEAMS) {
            if (known.equalsIgnoreCase(declared)) return known;
        }
        return null;
    }

    /** A declared direction, accepting {@code mesh-to-xmpp} as well as {@code MESH_TO_XMPP}. */
    static RoomBinding.Direction direction(String raw) {
        if (raw == null) return null;
        try {
            return RoomBinding.Direction.valueOf(
                raw.strip().toUpperCase(Locale.ROOT).replace('-', '_'));
        } catch (IllegalArgumentException unknown) {
            return null;
        }
    }

    /**
     * The {@code <rule>} elements in file order. Rules are stored one {@code pattern=chatroom} per
     * line, so a pattern containing {@code =} or a chatroom containing a comma or line break is refused.
     */
    static List<RoomDefaults.Rule> rules(Element defaults, List<String> warnings) {
        List<RoomDefaults.Rule> parsed = new ArrayList<>();
        if (defaults == null) return parsed;

        for (Element ruleEl : defaults.elements("rule")) {
            String pattern = text(ruleEl.attributeValue("pattern"));
            String chatroom = text(ruleEl.attributeValue("chatroom"));
            if (pattern == null || chatroom == null) {
                warn(warnings, "skipped <rule> that does not give both a pattern and a chatroom");
                continue;
            }
            if (pattern.indexOf('=') >= 0) {
                warn(warnings, "skipped <rule pattern='" + pattern + "'>: a pattern cannot "
                    + "contain '=', which separates it from the chatroom in storage");
                continue;
            }
            if (chatroom.indexOf(',') >= 0 || chatroom.indexOf('\n') >= 0 || chatroom.indexOf('\r') >= 0) {
                warn(warnings, "skipped <rule pattern='" + pattern + "'>: the chatroom name cannot "
                    + "contain a comma or a line break, which separate one rule from the next");
                continue;
            }
            parsed.add(new RoomDefaults.Rule(pattern, chatroom));
        }
        return parsed;
    }

    /** A stripped attribute value, or null when it is absent or blank. */
    private static String text(String raw) {
        if (raw == null) return null;
        String stripped = raw.strip();
        return stripped.isEmpty() ? null : stripped;
    }

    private static Integer integer(String raw) {
        try {
            return Integer.valueOf(raw.strip());
        } catch (NumberFormatException notANumber) {
            return null;
        }
    }

    /** Names an attribute the way it appears in the file, so a warning can be searched for. */
    private static String describe(Element el, String attr, String raw) {
        return "<" + el.getName() + "> " + attr + "='" + raw + "'";
    }

    private static void warn(List<String> warnings, String message) {
        if (warnings != null && warnings.size() < MAX_WARNINGS) warnings.add(message);
    }
}
