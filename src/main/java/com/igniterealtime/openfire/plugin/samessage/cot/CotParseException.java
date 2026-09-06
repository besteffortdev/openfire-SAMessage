package com.igniterealtime.openfire.plugin.samessage.cot;

/**
 * Thrown when a datagram cannot be decoded as CoT. Every receive path treats this as "drop the
 * packet and count it" rather than an error worth propagating: the plugin listens on a shared
 * multicast group where unrelated or truncated traffic is normal, not exceptional.
 */
public class CotParseException extends Exception {

    private static final long serialVersionUID = 1L;

    public CotParseException(String message) {
        super(message);
    }

    public CotParseException(String message, Throwable cause) {
        super(message, cause);
    }
}
