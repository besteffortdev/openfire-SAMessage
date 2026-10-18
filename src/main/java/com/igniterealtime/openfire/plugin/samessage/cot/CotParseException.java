package com.igniterealtime.openfire.plugin.samessage.cot;

/**
 * Thrown when a datagram cannot be decoded as CoT. Receive paths drop and count the packet: on a
 * shared multicast group, unrelated or truncated traffic is normal.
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
