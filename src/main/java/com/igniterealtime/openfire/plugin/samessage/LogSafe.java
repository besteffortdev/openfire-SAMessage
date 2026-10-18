package com.igniterealtime.openfire.plugin.samessage;

/**
 * Makes mesh-supplied text safe to log (CERT IDS03-J). Every control character becomes {@code ?},
 * so a value cannot forge a second log line, and the result is capped in length. Use it only for
 * values that crossed the mesh boundary.
 */
public final class LogSafe {

    /** Long enough for a real callsign or GeoChat line, short enough that a beacon cannot bloat the log. */
    private static final int MAX_CHARS = 300;

    private static final String TRUNCATION_MARKER = "…[truncated]";

    private LogSafe() {
    }

    /** A single-line, length-capped rendering of an untrusted value; null becomes {@code "null"}. */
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
