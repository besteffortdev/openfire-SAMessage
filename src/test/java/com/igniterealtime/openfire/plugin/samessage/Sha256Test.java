package com.igniterealtime.openfire.plugin.samessage;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The digest that every synthetic UID, gateway UID and mesh resource is derived from. */
class Sha256Test {

    @Test
    @DisplayName("matches the published SHA-256 test vector")
    void knownVector() {
        // FIPS 180-2, appendix B.1: SHA-256("abc").
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            Sha256.hexPrefix("abc", 64));
    }

    @Test
    @DisplayName("returns exactly the requested number of lower-case hex digits")
    void prefixLength() {
        assertEquals("ba7816bf", Sha256.hexPrefix("abc", 8));
        assertEquals("ba7816bf8f01", Sha256.hexPrefix("abc", 12));
    }

    @Test
    @DisplayName("hashes the UTF-8 bytes, so a name outside ASCII gives the same UID on every platform")
    void utf8() {
        // Computed independently; Latin-1 bytes would give 3fa853b5ddcf instead.
        assertEquals("4af42e8cb4ec", Sha256.hexPrefix("Équipe", 12));
    }
}
