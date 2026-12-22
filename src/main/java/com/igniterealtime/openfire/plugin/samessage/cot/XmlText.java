package com.igniterealtime.openfire.plugin.samessage.cot;

/**
 * Keeps text from the mesh representable in XML 1.0. Protobuf strings, and XML 1.1 documents, can
 * carry control characters that no XML 1.0 document may, not even escaped. One of them in an XMPP
 * stanza makes the receiving client's parser fail and drop its connection.
 */
public final class XmlText {

    private static final char REPLACEMENT = '\uFFFD';

    private XmlText() {
    }

    /** The value with every character XML 1.0 forbids replaced by U+FFFD; null stays null. */
    public static String clean(String value) {
        if (value == null) return null;
        StringBuilder sb = null;                 // allocate only when there is something to change
        for (int i = 0; i < value.length(); ) {
            int c = value.codePointAt(i);
            int width = Character.charCount(c);
            if (!allowed(c)) {
                if (sb == null) sb = new StringBuilder(value.length()).append(value, 0, i);
                sb.append(REPLACEMENT);
            } else if (sb != null) {
                sb.appendCodePoint(c);
            }
            i += width;
        }
        return sb == null ? value : sb.toString();
    }

    /** The XML 1.0 {@code Char} production; an unpaired surrogate is outside it. */
    private static boolean allowed(int c) {
        return c == 0x9 || c == 0xA || c == 0xD
            || (c >= 0x20 && c <= 0xD7FF)
            || (c >= 0xE000 && c <= 0xFFFD)
            || c >= 0x10000;
    }

    /** As {@link #allowed}, for one char of text that may be split inside a surrogate pair. */
    static boolean allowedInRun(char c) {
        return Character.isSurrogate(c) || allowed(c);
    }
}
