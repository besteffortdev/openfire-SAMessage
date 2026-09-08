package com.igniterealtime.openfire.plugin.samessage;

/**
 * Renders mesh-supplied strings safe to write into {@code openfire.log} (CERT IDS03-J, "do not log
 * unsanitized user input").
 *
 * <p>The concern is log forging. A log line is newline-delimited, so a value containing a line
 * break can append what looks like a second, genuine entry — a fabricated {@code SECURITY:} line,
 * or a plausible "contact expired" that never happened. Everything this plugin reads arrives as an
 * unauthenticated UDP datagram on a shared radio segment: there is no peer identity to attribute a
 * forged line to, and no handshake that could have rejected it.</p>
 *
 * <p>This plugin needs the guard more than its sister federation plugin does, for a reason worth
 * stating. There, values arrive as XML attributes, and attribute-value normalization folds a
 * <em>literal</em> newline to a space on its own — only a {@code &#10;} character reference
 * survives to become a real newline. Here, half the traffic is TAK protobuf, and
 * {@code ProtoWire.readString} decodes a length-delimited field straight to UTF-8. There is no
 * normalization step at all, so a raw {@code 0x0A} byte in a {@code callsign} field reaches
 * {@code Log.info} exactly as the sender wrote it.</p>
 *
 * <p>Two things are done, and only these two — this is not an escaper and the output is not meant
 * to round-trip:
 * <ul>
 *   <li>every ISO control character becomes {@code ?}, so the value occupies exactly one line and
 *       cannot smuggle a terminal escape sequence past an operator reading with {@code cat};</li>
 *   <li>the result is capped, so one 64 KB datagram cannot become 64 KB of log.</li>
 * </ul>
 *
 * <p>Substitution rather than deletion is deliberate: a stripped value looks like something the
 * operator legitimately sent, whereas {@code BLAZER??ADMIN} makes it obvious on sight that the
 * callsign contained something it had no business containing.</p>
 *
 * <p>Only for values that crossed the mesh boundary. A JID Openfire itself parsed, a room name from
 * {@code openfire.xml}, and a node already through {@code MeshComponent.nodeFor} are clean by
 * construction; wrapping those would only obscure where the real boundary is.</p>
 */
public final class LogSafe {

    /**
     * Cap on a single logged value. Long enough for a real callsign, team name or GeoChat line,
     * short enough that a hostile beacon cannot bloat the log.
     */
    private static final int MAX_CHARS = 300;

    private static final String TRUNCATION_MARKER = "…[truncated]";

    private LogSafe() {
    }

    /**
     * @param value an untrusted string, typically a callsign, UID or chat body off the mesh; may be
     *              null
     * @return a single-line, length-capped rendering safe to pass as an SLF4J {@code {}} argument.
     *         Null becomes {@code "null"}, matching what SLF4J would have printed anyway.
     */
    public static String text(String value) {
        if (value == null) return "null";
        boolean truncated = value.length() > MAX_CHARS;
        String head = truncated ? value.substring(0, MAX_CHARS) : value;

        StringBuilder sb = null;                 // allocate only when there is something to change
        for (int i = 0; i < head.length(); i++) {
            char c = head.charAt(i);
            if (Character.isISOControl(c)) {
                if (sb == null) sb = new StringBuilder(head.length() + 12).append(head, 0, i);
                sb.append('?');
            } else if (sb != null) {
                sb.append(c);
            }
        }
        String clean = sb == null ? head : sb.toString();
        return truncated ? clean + TRUNCATION_MARKER : clean;
    }
}
