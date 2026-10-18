package com.igniterealtime.openfire.plugin.samessage;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** Short, stable identifiers derived from SHA-256, which every Java platform is required to provide. */
public final class Sha256 {

    private Sha256() {
    }

    /** The first {@code digits} lower-case hex digits of the SHA-256 of {@code value} in UTF-8. */
    public static String hexPrefix(String value, int digits) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest).substring(0, digits);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required of every Java platform", e);
        }
    }
}
