package com.igniterealtime.openfire.plugin.samessage.mesh;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Operators are remembered once heard, so a radio dropout or a closed ATAK does not take them out of
 * contact lists; they are forgotten only past the retention period, or by an admin, and never while
 * on the air.
 */
class KnownContactsTest {

    private static final long DAY = 24 * 60 * 60 * 1000L;

    private final AtomicLong now = new AtomicLong(1_000 * DAY);
    private final Set<String> onAir = new HashSet<>();
    private final List<String> forgotten = new ArrayList<>();
    private final KnownContacts known = new KnownContacts(now::get);

    KnownContactsTest() {
        known.addListener(c -> forgotten.add(c.uid));
    }

    private MeshContact live(String uid, String callsign) {
        MeshContact c = new MeshContact(uid);
        c.callsign = callsign;
        c.team = "Cyan";
        c.lastSeen = now.get();
        return c;
    }

    @Test
    void anOperatorHeardOnceIsRemembered() {
        assertNull(known.remember(live("ANDROID-1", "BLAZER")));
        assertTrue(known.contains("ANDROID-1"));
        assertEquals("BLAZER", known.get("ANDROID-1").displayName());
        assertEquals("Cyan", known.get("ANDROID-1").team());
    }

    @Test
    void aRenameReportsTheOldName() {
        known.remember(live("ANDROID-1", "BLAZER"));
        assertEquals("BLAZER", known.remember(live("ANDROID-1", "BLAZER2")));
        assertNull(known.remember(live("ANDROID-1", "BLAZER2")), "no change, nothing to report");
        assertEquals("BLAZER2", known.get("ANDROID-1").callsign());
    }

    @Test
    void onlyOperatorsOffTheAirCanBeForgotten() {
        known.remember(live("ANDROID-1", "BLAZER"));
        onAir.add("ANDROID-1");
        assertFalse(known.forget("ANDROID-1", onAir::contains), "they would be back with the next beacon");
        assertTrue(known.contains("ANDROID-1"));

        onAir.clear();
        assertTrue(known.forget("ANDROID-1", onAir::contains));
        assertFalse(known.contains("ANDROID-1"));
        assertEquals(List.of("ANDROID-1"), forgotten);
    }

    @Test
    void theRetentionPeriodCountsFromLastHeard() {
        known.configure(true, 7);
        known.remember(live("ANDROID-OLD", "OLD"));
        now.addAndGet(5 * DAY);
        known.remember(live("ANDROID-NEW", "NEW"));
        now.addAndGet(3 * DAY);                 // OLD: 8 days off the air, NEW: 3

        assertEquals(1, known.sweep(onAir::contains));
        assertEquals(List.of("ANDROID-OLD"), forgotten);
        assertTrue(known.contains("ANDROID-NEW"));
    }

    @Test
    void zeroRetentionKeepsOperatorsForever() {
        known.configure(true, 0);
        known.remember(live("ANDROID-1", "BLAZER"));
        now.addAndGet(3650 * DAY);
        assertEquals(0, known.sweep(onAir::contains));
        assertTrue(known.contains("ANDROID-1"));
    }

    @Test
    void anOperatorOnTheAirOutlivesTheRetentionPeriod() {
        known.configure(true, 1);
        known.remember(live("ANDROID-1", "BLAZER"));
        onAir.add("ANDROID-1");
        now.addAndGet(30 * DAY);
        assertEquals(0, known.sweep(onAir::contains));
    }

    @Test
    void forgettingEveryoneOffTheAirKeepsThoseOnIt() {
        known.remember(live("ANDROID-1", "ONE"));
        known.remember(live("ANDROID-2", "TWO"));
        onAir.add("ANDROID-2");
        assertEquals(1, known.forgetAll(c -> true, onAir::contains));
        assertFalse(known.contains("ANDROID-1"));
        assertTrue(known.contains("ANDROID-2"));
    }

    @Test
    void newcomersPastTheLimitAreNotKept() {
        for (int i = 0; i < KnownContacts.MAX_KNOWN; i++) known.remember(live("ANDROID-" + i, "OP" + i));
        assertTrue(known.isFull());
        known.remember(live("ANDROID-FLOOD", "FLOOD"));
        assertFalse(known.contains("ANDROID-FLOOD"), "a flood of invented UIDs must not grow the store");
    }

    @Test
    void switchingOffForgetsThoseAwayAndDropsTheRestQuietly() {
        known.remember(live("ANDROID-AWAY", "AWAY"));
        known.remember(live("ANDROID-HERE", "HERE"));
        onAir.add("ANDROID-HERE");

        known.disable(onAir::contains);

        assertEquals(List.of("ANDROID-AWAY"), forgotten, "only the one away leaves contact lists now");
        assertFalse(known.contains("ANDROID-HERE"), "the one on the air leaves when they go off it, as before");
        assertNull(known.remember(live("ANDROID-NEW", "NEW")));
        assertFalse(known.contains("ANDROID-NEW"));
    }

    @Test
    void lastSeenIsWrittenOnlyWhenItMovedEnough() {
        RecordingStore store = new RecordingStore();
        known.load(store);
        MeshContact blazer = live("ANDROID-1", "BLAZER");
        known.remember(blazer);
        MeshContactRegistry registry = new MeshContactRegistry();

        known.flush(registry);
        assertEquals(1, store.saved.size(), "a new contact is written");

        now.addAndGet(60_000);
        known.get("ANDROID-1").seen(now.get());
        known.flush(registry);
        assertEquals(1, store.saved.size(), "a minute later is not worth a write");

        now.addAndGet(KnownContacts.LAST_SEEN_WRITE_STEP_MILLIS);
        known.get("ANDROID-1").seen(now.get());
        known.flush(registry);
        assertEquals(2, store.saved.size());
    }

    @Test
    void storedContactsComeBackAfterARestart() {
        RecordingStore store = new RecordingStore();
        store.rows.add(new KnownContact("ANDROID-1", "BLAZER", "Cyan", "Team Member", 1, 2));
        known.load(store);
        assertEquals("BLAZER", known.get("ANDROID-1").displayName());
        assertEquals(2, known.get("ANDROID-1").lastSeen());
    }

    /** Remembers every write, so the tests can see what reached the database. */
    static final class RecordingStore implements ContactStore {
        final List<KnownContact> rows = new ArrayList<>();
        final List<String> saved = new ArrayList<>();

        @Override
        public List<KnownContact> loadContacts() {
            return rows;
        }

        @Override
        public void saveContact(KnownContact contact) {
            saved.add(contact.uid);
            contact.storedLastSeen = contact.lastSeen();
            contact.dirty = false;
        }

        @Override
        public void deleteContact(String uid) {
        }

        @Override
        public List<HeldRow> loadHeld() {
            return List.of();
        }

        @Override
        public void saveHeld(HeldRow row) {
        }

        @Override
        public void deleteHeld(String id) {
        }
    }
}
