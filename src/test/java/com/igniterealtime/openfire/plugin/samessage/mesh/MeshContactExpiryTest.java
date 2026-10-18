package com.igniterealtime.openfire.plugin.samessage.mesh;

import com.igniterealtime.openfire.plugin.samessage.cot.CotEvent;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Expiry must survive a sender whose clock is wrong, because on a mesh it usually is.
 *
 * <p>These are regression tests for an observed production failure: a WinTAK client 44 minutes
 * behind the Openfire host sent beacons that were already stale on arrival, so the contact was
 * re-created by every 3-second beacon and evicted by every 15-second sweep, flapping the virtual
 * occupant in and out of the MUC room.</p>
 */
class MeshContactExpiryTest {

    /** WinTAK's observed beacon behaviour: stale is only 3 seconds after start. */
    private static final long BEACON_INTERVAL_MILLIS = 3_000L;

    private static CotEvent beacon(long startTime, long staleTime) {
        CotEvent event = new CotEvent();
        event.type = "a-f-G-U-C-I";
        event.uid = "S-1-5-21-3930077077-2944213393-2779434791-500";
        event.how = "h-g-i-g-o";
        event.startTime = startTime;
        event.staleTime = staleTime;
        return event;
    }

    @Test
    void contactSurvivesSenderClockFarBehindOurs() {
        MeshContactRegistry registry = new MeshContactRegistry();
        registry.setGraceSeconds(60);

        // The exact skew measured in production: the sender is 44 minutes behind us.
        long sendersNow = System.currentTimeMillis() - 44 * 60 * 1000L;
        MeshContact contact = registry.observe(
            beacon(sendersNow, sendersNow + BEACON_INTERVAL_MILLIS));

        assertNotNull(contact, "an SA beacon with a valid uid must produce a contact");
        assertFalse(contact.isExpired(System.currentTimeMillis()),
            "a beacon that just arrived must not already be expired because the SENDER's clock is "
                + "behind ours — expiry has to be measured against our own clock");

        // And it must still be alive on the next sweep, which is what actually flapped.
        registry.sweep();
        assertEquals(1, registry.all().size(), "the contact must survive an immediate sweep");
    }

    @Test
    void contactDoesNotOutliveASenderClockFarAheadOfOurs() {
        MeshContactRegistry registry = new MeshContactRegistry();
        registry.setGraceSeconds(0);

        // The opposite skew: trusting the absolute stale time here would keep a dead contact in
        // the roster for an hour after its last beacon.
        long sendersNow = System.currentTimeMillis() + 60 * 60 * 1000L;
        MeshContact contact = registry.observe(
            beacon(sendersNow, sendersNow + BEACON_INTERVAL_MILLIS));

        assertNotNull(contact);
        assertTrue(contact.expiresAt <= System.currentTimeMillis() + BEACON_INTERVAL_MILLIS + 1_000L,
            "expiry must be bounded by our clock plus the sender's stale INTERVAL, not by the "
                + "sender's absolute stale timestamp");
    }

    @Test
    void staleIntervalIsHonouredOnTopOfTheGracePeriod() {
        MeshContactRegistry registry = new MeshContactRegistry();
        registry.setGraceSeconds(10);

        long now = System.currentTimeMillis();
        MeshContact contact = registry.observe(beacon(now, now + 30_000L));

        assertNotNull(contact);
        // 30s interval + 10s grace, allowing a second of slack for the clock read inside observe().
        assertTrue(contact.expiresAt >= now + 40_000L - 1_000L
                && contact.expiresAt <= now + 40_000L + 1_000L,
            "expected ~40s (30s stale interval + 10s grace), got "
                + (contact.expiresAt - now) + "ms");
    }

    @Test
    void beaconWithNoUsableStaleTimeFallsBackToTheGracePeriod() {
        MeshContactRegistry registry = new MeshContactRegistry();
        registry.setGraceSeconds(30);

        long now = System.currentTimeMillis();
        // Missing times, and inverted times, must both degrade to grace alone rather than
        // expiring instantly or never.
        for (CotEvent event : new CotEvent[]{beacon(0, 0), beacon(now, now - 5_000L)}) {
            MeshContact contact = registry.observe(event);
            assertNotNull(contact);
            assertFalse(contact.isExpired(now), "must not be born expired");
            assertTrue(contact.expiresAt <= now + 30_000L + 1_000L,
                "must not outlive the grace period when the event carries no usable interval");
        }
    }

    @Test
    void senderCannotAskToBeRememberedForever() {
        MeshContactRegistry registry = new MeshContactRegistry();
        registry.setGraceSeconds(60);

        // A stale time a century out: the interval is the sender's to choose, and was uncapped.
        long now = System.currentTimeMillis();
        MeshContact contact = registry.observe(beacon(now, now + 100L * 365 * 24 * 60 * 60 * 1000));

        assertNotNull(contact);
        assertTrue(contact.expiresAt <= now + MeshContactRegistry.MAX_STALE_INTERVAL_MILLIS + 60_000L + 1_000L,
            "one beacon must not keep a contact alive past the stale cap plus grace, got "
                + (contact.expiresAt - now) + "ms");
    }

    @Test
    void floodOfInventedContactsIsCapped() throws InterruptedException {
        MeshContactRegistry registry = new MeshContactRegistry();
        registry.setGraceSeconds(0);
        long now = System.currentTimeMillis();

        for (int i = 0; i < MeshContactRegistry.MAX_CONTACTS + 100; i++) {
            CotEvent fake = beacon(now, now);
            fake.uid = "FAKE-" + i;
            registry.observe(fake);
        }
        assertEquals(MeshContactRegistry.MAX_CONTACTS, registry.size());
        assertTrue(registry.isAtCapacity());
        assertNull(registry.touch("CHATTY-NEWCOMER", "NEW"), "chat must not bypass the cap");

        // A contact already tracked keeps updating; only newcomers are refused.
        assertNotNull(registry.touch("FAKE-0", "RENAMED"));
        assertEquals("RENAMED", registry.get("FAKE-0").callsign);

        // Once the flood expires, the registry accepts contacts again.
        Thread.sleep(5);
        registry.sweep();
        assertFalse(registry.isAtCapacity());
        assertNotNull(registry.observe(beacon(now, now + BEACON_INTERVAL_MILLIS)));
    }
}
