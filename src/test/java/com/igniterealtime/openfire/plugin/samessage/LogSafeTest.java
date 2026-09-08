package com.igniterealtime.openfire.plugin.samessage;

import com.igniterealtime.openfire.plugin.samessage.mesh.MeshContact;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Guards the log-forging defence (CERT IDS03-J).
 *
 * <p>The property that matters is not the exact substitution character but the invariant: whatever
 * a mesh operator puts in a callsign, the result occupies exactly one log line and carries no
 * terminal escape. These cases are written as the attacks rather than as the implementation, so
 * that a future rewrite of {@link LogSafe} is still held to the same guarantee.</p>
 */
class LogSafeTest {

    /** ESC, as an ANSI sequence would start. */
    private static final String ESC = "\u001B";

    @Test
    @DisplayName("a newline in a callsign cannot forge a second log line")
    void foldsNewlines() {
        String forged = "BLAZER\nSECURITY: mesh contact ADMIN joined ops@conference";
        String safe = LogSafe.text(forged);

        assertFalse(safe.contains("\n"), "a forged line break survived: " + safe);
        assertEquals("BLAZER?SECURITY: mesh contact ADMIN joined ops@conference", safe);
    }

    @Test
    @DisplayName("CR, tab and every other ISO control is folded too")
    void foldsEveryControlCharacter() {
        assertEquals("a?b", LogSafe.text("a\rb"));
        assertEquals("a?b", LogSafe.text("a\tb"));
        assertEquals("a??b", LogSafe.text("a\r\nb"));
        assertEquals("a?b", LogSafe.text("a\u0000b"));
        assertEquals("a?b", LogSafe.text("a\u0007b"));
        assertEquals("a?b", LogSafe.text("a\u001Bb"));
    }

    @Test
    @DisplayName("an ANSI escape cannot reach an operator's terminal")
    void stripsAnsiEscapes() {
        String safe = LogSafe.text(ESC + "[31mBLAZER" + ESC + "[0m");

        assertFalse(safe.contains(ESC), "an escape byte survived");
        assertEquals("?[31mBLAZER?[0m", safe);
    }

    @Test
    @DisplayName("one hostile datagram cannot become an unbounded log entry")
    void capsLength() {
        String safe = LogSafe.text("A".repeat(10_000));

        assertTrue(safe.length() < 400, "not capped: " + safe.length() + " chars");
        assertTrue(safe.endsWith("…[truncated]"), "truncation is not announced");
        assertTrue(safe.startsWith("A".repeat(300)));
    }

    @Test
    @DisplayName("clean text is passed through untouched, and without copying")
    void leavesCleanTextAlone() {
        String clean = "BLAZER (ANDROID-352, team Cyan)";

        // Same instance, not merely equal: the common case must not allocate.
        assertSame(clean, LogSafe.text(clean));
    }

    @Test
    @DisplayName("null renders as SLF4J would have rendered it")
    void handlesNull() {
        assertEquals("null", LogSafe.text(null));
    }

    @Test
    @DisplayName("unicode that is not a control character is preserved")
    void keepsRealText() {
        assertEquals("Équipe Rouge — BLAZER", LogSafe.text("Équipe Rouge — BLAZER"));
    }

    @Test
    @DisplayName("a contact renders safely without the caller having to remember")
    void meshContactToStringIsSafe() {
        MeshContact contact = new MeshContact("ANDROID-352\nforged");
        contact.callsign = "BLAZER\nSECURITY: authorised";
        contact.team = "Cyan\r\nCyan";

        String rendered = contact.toString();

        assertFalse(rendered.contains("\n"), "a forged line break survived: " + rendered);
        assertFalse(rendered.contains("\r"), "a carriage return survived: " + rendered);
        assertTrue(rendered.contains("BLAZER?SECURITY"), rendered);
    }

    @Test
    @DisplayName("displayName stays raw, because addresses are built from it")
    void displayNameIsNotSanitised() {
        MeshContact contact = new MeshContact("ANDROID-352");
        contact.callsign = "BLAZER\nX";

        // If this ever starts folding, MeshComponent.nodeFor would sanitise a *different* string
        // than the one MucInjector logs, and the two would disagree about who is in the room.
        assertEquals("BLAZER\nX", contact.displayName());
    }
}
