package com.igniterealtime.openfire.plugin.samessage;

import org.dom4j.DocumentException;
import org.dom4j.DocumentHelper;
import org.dom4j.Element;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * How a {@code <samessage>} block in {@code openfire.xml} is read.
 *
 * <p>Only the parts that turn file text into values are exercised — applying them needs a live
 * {@code XMPPServer} for {@code JiveGlobals} and {@code SystemProperty}. Those are the parts worth
 * testing anyway: everything here fails <em>quietly</em> when it fails. A misread boolean leaves
 * the bridge switched off, a room JID that keeps its capitals produces a binding that matches no
 * room, and a rule stored in a shape the parser splits differently comes back as a different rule.
 * None of that raises anything; the plugin starts, logs nothing unusual, and does the wrong
 * thing.</p>
 */
class SAMessageFileConfigTest {

    /** Parses one element out of a literal, so each test reads like the file an admin writes. */
    private static Element xml(String text) {
        try {
            return DocumentHelper.parseText(text).getRootElement();
        } catch (DocumentException e) {
            throw new IllegalArgumentException("test fixture is not XML: " + text, e);
        }
    }

    private final List<String> warnings = new ArrayList<>();

    @Nested
    @DisplayName("booleans")
    class Booleans {

        @Test
        @DisplayName("true and false are read, either case, either side padded")
        void readsBothValues() {
            assertEquals(Boolean.TRUE, SAMessageFileConfig.boolAttr(
                xml("<mesh loopback='true'/>"), "loopback", warnings));
            assertEquals(Boolean.FALSE, SAMessageFileConfig.boolAttr(
                xml("<mesh loopback='FALSE'/>"), "loopback", warnings));
            assertEquals(Boolean.TRUE, SAMessageFileConfig.boolAttr(
                xml("<mesh loopback=' true '/>"), "loopback", warnings));
            assertTrue(warnings.isEmpty(), "nothing here should have warned: " + warnings);
        }

        @Test
        @DisplayName("an absent attribute is silence, not false")
        void absentIsNull() {
            // The whole declare-only contract rests on this: absent must be distinguishable from
            // declared-false, or reading the file would reset every setting it does not mention.
            assertNull(SAMessageFileConfig.boolAttr(xml("<mesh/>"), "loopback", warnings));
            assertTrue(warnings.isEmpty());
        }

        @Test
        @DisplayName("a typo is refused and reported, not read as false")
        void typoIsRefused() {
            // The negative half: this is exactly what the JDK would have done with it, and why
            // parseBoolean is not used. 'enabled=\"ture\"' would read as switching the bridge off,
            // and a bridge that is off looks identical to a bridge that was never turned on.
            assertFalse(Boolean.parseBoolean("ture"),
                "parseBoolean no longer swallows unknown values, so strictness proves nothing");

            assertNull(SAMessageFileConfig.boolAttr(xml("<samessage enabled='ture'/>"), "enabled", warnings));
            assertEquals(1, warnings.size());
            assertTrue(warnings.get(0).contains("ture"), warnings.get(0));
        }
    }

    @Nested
    @DisplayName("room JIDs")
    class RoomJids {

        @Test
        @DisplayName("a declared room is normalised the way Openfire would have stored it")
        void isNormalised() {
            // Bindings are looked up by this exact string, and every other route into the store
            // comes from Openfire, which has already lowered the case.
            assertEquals("ops@conference.example.org",
                SAMessageFileConfig.roomJid("Ops@Conference.Example.org"));
            assertEquals("ops@conference.example.org",
                SAMessageFileConfig.roomJid("  ops@conference.example.org  "));
        }

        @Test
        @DisplayName("a resource is dropped rather than making a binding nothing matches")
        void resourceIsDropped() {
            assertEquals("ops@conference.example.org",
                SAMessageFileConfig.roomJid("ops@conference.example.org/someone"));
        }

        @Test
        @DisplayName("something that is not a room is refused")
        void nonRoomsAreRefused() {
            assertNull(SAMessageFileConfig.roomJid(null));
            assertNull(SAMessageFileConfig.roomJid("   "));
            // A MUC service, not a room in it: binding this would match nothing, silently.
            assertNull(SAMessageFileConfig.roomJid("conference.example.org"));
            assertNull(SAMessageFileConfig.roomJid("not a jid@@example.org"));
        }
    }

    @Nested
    @DisplayName("direction")
    class Directions {

        @Test
        @DisplayName("both spellings of a direction are accepted")
        void spellings() {
            assertEquals(RoomBinding.Direction.MESH_TO_XMPP,
                SAMessageFileConfig.direction("MESH_TO_XMPP"));
            assertEquals(RoomBinding.Direction.MESH_TO_XMPP,
                SAMessageFileConfig.direction("mesh-to-xmpp"));
            assertEquals(RoomBinding.Direction.BOTH, SAMessageFileConfig.direction(" both "));
        }

        @Test
        @DisplayName("an unknown direction is refused rather than defaulted")
        void unknownIsNull() {
            // Returning BOTH here would turn a typo into a room that transmits to the mesh when
            // the admin asked for a listening post.
            assertNull(SAMessageFileConfig.direction("inbound"));
            assertNull(SAMessageFileConfig.direction(""));
        }
    }

    @Nested
    @DisplayName("the announced team")
    class Teams {

        @Test
        @DisplayName("a team is stored in ATAK's spelling, whatever case it was written in")
        void canonicalised() {
            // ATAK matches __group against its palette exactly and ignores anything else, so
            // passing 'cyan' through verbatim would put announced users on no team at all — and
            // the team is the only way an operator hides them from the map.
            assertEquals("Cyan", SAMessageFileConfig.team("cyan"));
            assertEquals("Cyan", SAMessageFileConfig.team("  CYAN  "));
            assertEquals("Cyan", SAMessageFileConfig.team("Cyan"));
        }

        @Test
        @DisplayName("the two-word teams are not split or collapsed")
        void twoWordTeams() {
            assertEquals("Dark Blue", SAMessageFileConfig.team("dark blue"));
            assertEquals("Dark Green", SAMessageFileConfig.team("Dark Green"));
            // A tempting normalisation that would break both of them.
            assertNull(SAMessageFileConfig.team("DarkBlue"));
        }

        @Test
        @DisplayName("something that is not a team is refused rather than defaulted")
        void unknownIsRefused() {
            // Falling back to White would hide the mistake behind a team that half the palette
            // uses, which is the one team an admin picking a hiding place must not be given.
            assertNull(SAMessageFileConfig.team("Chartreuse"));
            assertNull(SAMessageFileConfig.team(""));
            assertNull(SAMessageFileConfig.team(null));
        }
    }

    @Nested
    @DisplayName("room creation rules")
    class Rules {

        @Test
        @DisplayName("rules keep the order they were written in")
        void orderIsPreserved() {
            // First match wins, so a general rule listed above a specific one shadows it. The order
            // is the admin's intent and nothing here may sort it.
            List<RoomDefaults.Rule> rules = SAMessageFileConfig.rules(xml(
                "<defaults>"
                    + "<rule pattern='cyan-*' chatroom='Cyan'/>"
                    + "<rule pattern='*' chatroom='All Chat Rooms'/>"
                    + "</defaults>"), warnings);

            assertEquals(List.of(new RoomDefaults.Rule("cyan-*", "Cyan"),
                new RoomDefaults.Rule("*", "All Chat Rooms")), rules);
            assertTrue(warnings.isEmpty());
        }

        @Test
        @DisplayName("a rule that storage would split differently is refused")
        void unstorableRulesAreRefused() {
            // Rules are stored one per line as pattern=chatroom. Both of these round-trip into
            // something else: the first splits at the wrong '=', the second becomes two rules.
            List<RoomDefaults.Rule> rules = SAMessageFileConfig.rules(xml(
                "<defaults>"
                    + "<rule pattern='a=b*' chatroom='Cyan'/>"
                    + "<rule pattern='red-*' chatroom='Red, Team'/>"
                    + "<rule pattern='ok-*' chatroom='Blue'/>"
                    + "</defaults>"), warnings);

            assertEquals(List.of(new RoomDefaults.Rule("ok-*", "Blue")), rules);
            assertEquals(2, warnings.size(), "both bad rules should have been reported: " + warnings);
        }

        @Test
        @DisplayName("a rule missing half of itself is reported")
        void incompleteRuleIsRefused() {
            List<RoomDefaults.Rule> rules = SAMessageFileConfig.rules(
                xml("<defaults><rule pattern='cyan-*'/></defaults>"), warnings);

            assertTrue(rules.isEmpty());
            assertEquals(1, warnings.size());
        }

        @Test
        @DisplayName("no rules declared is not an empty rule list")
        void noRulesDeclared() {
            // The caller tells these apart to decide whether to replace what is stored, so an
            // empty result must mean "the file said nothing", never "the file said none".
            assertTrue(SAMessageFileConfig.rules(xml("<defaults direction='BOTH'/>"), warnings).isEmpty());
            assertTrue(SAMessageFileConfig.rules(null, warnings).isEmpty());
            assertTrue(warnings.isEmpty());
        }
    }
}
