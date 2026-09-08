package com.igniterealtime.openfire.plugin.samessage;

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
 * Reads a declarative {@code <samessage>} block out of Openfire's own {@code conf/openfire.xml} and
 * applies it through the same methods the admin console uses, so the bridge can be configured from
 * a file that config management owns rather than by clicking through a console on every server.
 *
 * <p>Read-only: {@code openfire.xml} is never written to. What it declares lands in the ordinary
 * property store, which means it shows up in the admin console, survives a plugin reload, and can
 * be changed by hand afterwards — the file is a way to <em>seed and correct</em> configuration, not
 * a parallel source of truth consulted at runtime.</p>
 *
 * <p>Safe to re-run, and run it is: once from {@link SAMessageManager#start()} and again whenever
 * an admin presses "Read the configuration file". Semantics are declare-only in both directions —
 * an attribute the file does not mention is left exactly as it is, and configuration present on the
 * server but absent from the file is never removed. So a half-written block is a partial
 * override, never a wipe.</p>
 *
 * <pre>{@code
 * <jive>
 *   <samessage enabled="true">
 *     <mesh interface="eth1" ttl="8" loopback="false" subdomain="mesh">
 *       <sa group="239.2.3.1" port="6969"/>
 *       <geochat group="224.10.10.1" port="17012"/>
 *       <unicast port="4242"/>
 *     </mesh>
 *     <behaviour protocol="auto" egressPerMinute="60" contactGraceSeconds="60"
 *                announceSeconds="60" uidPrefix="OPENFIRE" flowTag="Openfire-SAMessage"
 *                remarksSource="BAO.F.ATAK"/>
 *     <roster sharing="true" group="ATAK Mesh" visibleTo="Ops,Field" directMessages="true"
 *             nicknameSuffix="-mesh"/>
 *     <presence announce="true" team="White" role="Team Member"
 *               staleSeconds="180" activeTtlSeconds="900"/>
 *     <defaults direction="BOTH" occupants="true">
 *       <rule pattern="cyan-*" chatroom="Cyan"/>
 *       <rule pattern="mesh-*" chatroom="All Chat Rooms"/>
 *     </defaults>
 *     <rooms>
 *       <room jid="ops@conference.example.org" chatroom="All Chat Rooms"
 *             enabled="true" direction="BOTH" occupants="true" egressPerMinute="0"/>
 *     </rooms>
 *   </samessage>
 * </jive>
 * }</pre>
 *
 * <p>Two departures from declare-only, both deliberate. A {@code <defaults>} element containing any
 * {@code <rule>} <em>replaces</em> the rule list, because the list is one setting and merging two
 * ordered rule sets has no sensible meaning (first match wins, so order carries intent); a
 * {@code <defaults>} with no rules leaves them alone. And a {@code <room>} the server has never
 * seen comes up enabled unless it says otherwise, since writing a room into this file with no
 * intention of bridging it would be pointless — {@code enabled="false"} stages one.</p>
 */
public class SAMessageFileConfig {

    private static final Logger Log = LoggerFactory.getLogger(SAMessageFileConfig.class);

    /** Enough warnings to see the shape of a mistake; past that the file itself is the problem. */
    private static final int MAX_WARNINGS = 20;

    /** The element we read. Openfire ignores elements it does not know, so this is ours alone. */
    private static final String CONFIG_ELEMENT = "samessage";

    /** Anything at all, including empty — which is a meaningful value for the interface. */
    private static final Predicate<String> ANYTHING = v -> true;

    /** A multicast address: non-empty and with nothing in it that could be two arguments. */
    private static final Predicate<String> ADDRESS =
        v -> !v.isEmpty() && v.chars().noneMatch(Character::isWhitespace);

    /** One DNS label — the component subdomain is prepended to the XMPP domain, not a JID itself. */
    private static final Predicate<String> LABEL = v -> v.matches("[A-Za-z0-9][A-Za-z0-9-]*");

    private static final Predicate<String> NOT_EMPTY = v -> !v.isEmpty();

    private static final Predicate<String> PROTOCOL =
        v -> v.equalsIgnoreCase("auto") || v.equals("0") || v.equals("1");

    /**
     * ATAK's fixed team palette, in the client's own spelling. Not configurable and not extensible:
     * a client matches an incoming {@code __group} name against exactly these and ignores anything
     * else, so this list is a fact about ATAK rather than a policy of ours.
     */
    static final List<String> ATAK_TEAMS = List.of("White", "Yellow", "Orange", "Magenta", "Red",
        "Maroon", "Purple", "Dark Blue", "Blue", "Cyan", "Teal", "Green", "Dark Green", "Brown");

    /** What one pass over the file did. Rendered on the settings page, so every field is public. */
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

    /**
     * A {@link SAXReader} that will not resolve entities (CERT IDS17-J), matching
     * {@link com.igniterealtime.openfire.plugin.samessage.cot.CotXml}'s reader.
     *
     * <p>{@code openfire.xml} is admin-owned, so this is defence in depth rather than a live hole.
     * It is also nearly free, and "the file is trusted" stops being true the moment it is templated
     * out of a config-management system fed from somewhere else. Openfire's own configuration never
     * contains a DTD, so nothing legitimate is lost.</p>
     */
    private static SAXReader hardenedReader() throws SAXException {
        SAXReader reader = new SAXReader();
        reader.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        reader.setFeature("http://xml.org/sax/features/external-general-entities", false);
        reader.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        reader.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
        return reader;
    }

    /**
     * Parses {@code conf/openfire.xml} and applies any {@code <samessage>} block found.
     *
     * <p>Never throws: this runs inside plugin start-up, and a typo in a configuration file must
     * not be able to leave the server without a bridge. Everything it could not use comes back in
     * {@link IngestResult#warnings()} and is logged.</p>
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
            Log.warn("could not parse {} for bridge configuration: {}", file, e.getMessage());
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
            + applyPresence(root.element("presence"), warnings);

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

    // ── sections ────────────────────────────────────────────────────────────────

    /**
     * {@code <mesh interface ttl loopback subdomain>} with {@code <sa>}, {@code <geochat>} and
     * {@code <unicast>}.
     *
     * <p>The three children are the three sockets the bridge opens, which is why the unicast port
     * is declared here and not beside the one-to-one chat settings that give it a purpose: an admin
     * looking for a port number looks at the transport. It has no {@code group} because it is not a
     * multicast socket — it binds the address the {@code interface} attribute resolves to.</p>
     */
    private int applyMesh(Element mesh, List<String> warnings) {
        if (mesh == null) return 0;

        int updated =
            applyString(mesh, "interface", SAMessageProperties.INTERFACE, ANYTHING, null, warnings)
            + applyInt(mesh, "ttl", SAMessageProperties.TTL, warnings)
            + applyBool(mesh, "loopback", SAMessageProperties.LOOPBACK, warnings)
            + applyString(mesh, "subdomain", SAMessageProperties.MESH_SUBDOMAIN, LABEL,
                "a single name such as 'mesh'", warnings);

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

    /**
     * {@code <presence>} — whether XMPP users are announced onto the mesh as ATAK contacts, and
     * under what identity.
     *
     * <p>Separate from {@code <roster>} because it is the opposite direction: {@code <roster>}
     * decides how the mesh appears inside Openfire, this decides how Openfire appears on the mesh.
     * {@code directMessages} stays in {@code <roster>} where it has been since 0.1.6, rather than
     * moving here to sit beside the switch it depends on — a file written against the old spelling
     * has to keep working, and one setting readable from two places is worse than one in a slightly
     * odd place.</p>
     *
     * <p>{@code announce} rather than {@code enabled} deliberately: it is the admin console's own
     * wording, and it says what actually happens, which is that this server starts transmitting
     * beacons for its users.</p>
     */
    private int applyPresence(Element presence, List<String> warnings) {
        if (presence == null) return 0;

        return applyBool(presence, "announce", SAMessageProperties.MESH_PRESENCE, warnings)
            + applyTeam(presence, warnings)
            + applyString(presence, "role", SAMessageProperties.MESH_ROLE, NOT_EMPTY,
                "a non-empty role", warnings)
            + applyInt(presence, "staleSeconds",
                SAMessageProperties.MESH_CONTACT_STALE_SECONDS, warnings)
            + applyInt(presence, "activeTtlSeconds",
                SAMessageProperties.MESH_ACTIVE_TTL_SECONDS, warnings);
    }

    /**
     * {@code team}, which is the one attribute here that fails silently on the far side.
     *
     * <p>ATAK matches the team against a fixed palette and ignores anything else outright, so a
     * value this file accepted verbatim would leave announced users on no team at all — and the
     * whole reason the setting exists is that an operator hides that team in the overlay manager to
     * get the contacts without the map markers. A misspelling would therefore not look like a
     * misspelling; it would look like the feature not working.</p>
     *
     * <p>So the value is matched against the palette and stored in the palette's own spelling.
     * Canonicalising rather than refusing a case mismatch follows {@link #roomJid}: the intent of
     * {@code team="cyan"} is not in doubt, and storing it as written would be a silent failure of
     * exactly the kind this method exists to prevent.</p>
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
     * {@code <roster>} — whether mesh operators appear in ordinary contact lists, which group holds
     * them, who sees it, and whether they can be messaged privately.
     *
     * <p>{@code visibleTo} is the one attribute that may legitimately be set to nothing: empty
     * means everybody, which is different from unset. It is therefore applied through the
     * everything-accepting validator rather than a non-empty one.</p>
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
     * {@code <defaults direction occupants>} and the rules under it. Returns 1 if the rule list
     * changed — the two attributes are folded into that count because all three are one screen in
     * the admin console and one decision to the admin.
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

        // The rule list is replaced wholesale when the file declares one; see the class javadoc.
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
     * One {@code <room>}: creates the binding if the server has never seen it, otherwise updates
     * only the attributes the file declares. Returns {@code {added, updated}}, each 0 or 1.
     *
     * <p>The room itself need not exist yet. A binding written here survives room creation intact,
     * because {@link RoomDefaults#applyTo} leaves an already-configured room alone — so declaring
     * both a room and a matching default rule is not a conflict, the room simply keeps what the
     * file said about it specifically.</p>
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

        RoomBinding binding;
        if (added) {
            // Everything else has a defensible default; the ATAK side of the bridge does not, and
            // guessing "All Chat Rooms" would quietly wire a room to the mesh-wide conversation.
            String chatroom = text(roomEl.attributeValue("chatroom"));
            if (chatroom == null) {
                warn(warnings, "skipped <room jid='" + jid + "'>: it is not configured on this "
                    + "server yet and the file does not say which ATAK conversation to bind it to");
                return new int[]{0, 0};
            }
            binding = new RoomBinding(jid);
            binding.enabled = true;
            binding.chatroom = chatroom;
            binding.direction = manager.getDefaults().defaultDirection();
            binding.showMeshOccupants = manager.getDefaults().defaultShowOccupants();
        } else {
            binding = existing.copy();
        }

        boolean changed = added;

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

        if (changed) store.save(binding);
        return new int[]{added ? 1 : 0, added || !changed ? 0 : 1};
    }

    // ── applying one attribute to one property ──────────────────────────────────

    /**
     * Returns 1 when the attribute is present, valid, and different from what is stored.
     *
     * <p>{@code expectation} completes the sentence "… is not <em>expectation</em>" in the warning,
     * and is unused when {@code valid} accepts everything.</p>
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
     * The same for an integer property, with the declared range enforced by writing and reading
     * back rather than by a copy of the bounds kept here.
     *
     * <p>That works because {@link SystemProperty#getValue()} does not clamp an out-of-range stored
     * value — it returns the <em>default</em> and logs a warning on every single read. So a value
     * that survives the round trip was in range, and one that does not gets put back before it can
     * become a permanent line of log noise. The bounds stay declared in exactly one place,
     * {@link SAMessageProperties}, and a change there cannot silently disagree with this file.</p>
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
        // Unboxed on both sides deliberately: two Boolean references compared with == happen to
        // work while the cached instances are involved, and stop working the day they are not.
        if (declared == null || declared.booleanValue() == prop.getValue()) return 0;
        prop.setValue(declared);
        return 1;
    }

    // ── reading attributes ──────────────────────────────────────────────────────

    /**
     * A declared boolean, or null when the attribute is absent or unusable.
     *
     * <p>Strict on purpose. {@code Boolean.parseBoolean} maps everything it does not recognise to
     * {@code false}, so {@code enabled="ture"} would read as a deliberate instruction to switch the
     * bridge off — the one outcome an admin editing this file would never notice, because the
     * plugin comes up quiet and disabled either way.</p>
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
     * The bare, prepped form of a declared room JID, or null if it cannot be one.
     *
     * <p>Normalising matters more than validating: bindings are stored and looked up by this exact
     * string, and every other route into the store comes from Openfire, which has already lowered
     * the case. A room declared as {@code Ops@Conference.Example.org} that kept its capitals would
     * be a binding that reads back fine in the admin console and never matches a single room.</p>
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

    /**
     * A declared team in ATAK's own spelling, or null if it names no team at all.
     *
     * <p>Case-insensitive because the palette is a set of colour names an admin will reasonably
     * write in lower case, and returning the canonical spelling is what keeps that from being a
     * silent failure on the client.</p>
     */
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
     * The {@code <rule>} elements under {@code <defaults>}, in file order — first match wins, so
     * the order is the admin's intent and is preserved exactly.
     *
     * <p>Rules are stored as one {@code pattern=chatroom} line each, so a pattern carrying an
     * {@code =} or a chatroom carrying a line break or a comma would be split back apart into
     * something else entirely. Those are refused here rather than written out to be misread later.</p>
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

    // ── helpers ─────────────────────────────────────────────────────────────────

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
