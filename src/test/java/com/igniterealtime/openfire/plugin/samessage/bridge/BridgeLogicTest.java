package com.igniterealtime.openfire.plugin.samessage.bridge;

import com.igniterealtime.openfire.plugin.samessage.RoomDefaults;
import com.igniterealtime.openfire.plugin.samessage.cot.CotEvent;
import com.igniterealtime.openfire.plugin.samessage.cot.CotXml;
import com.igniterealtime.openfire.plugin.samessage.cot.GeoChatMessage;
import com.igniterealtime.openfire.plugin.samessage.mesh.MeshContact;
import com.igniterealtime.openfire.plugin.samessage.mesh.MeshContactRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers the bridge decisions that do not need a live Openfire: loop suppression, rate limiting,
 * mesh contact tracking, and the room-name rules that bind a room at creation time.
 */
class BridgeLogicTest {

    @Nested
    @DisplayName("LoopGuard")
    class Loops {

        private final LoopGuard guard = new LoopGuard("OPENFIRE", "Openfire-SAMessage");

        @Test
        @DisplayName("recognises our own message by its UID prefix")
        void recognisesOwnUid() throws Exception {
            GeoChatMessage ours = new GeoChatMessage();
            ours.senderUid = "OPENFIRE.abc123def456";
            ours.senderCallsign = "alice";
            ours.chatroom = GeoChatMessage.ALL_CHAT_ROOMS;
            ours.text = "hello mesh";

            // Round-tripped through the wire, as the echo would actually reach us.
            CotEvent echoed = CotXml.parse(CotXml.toXml(ours.toCotEvent("Openfire-SAMessage")));

            assertTrue(guard.isOwnTraffic(echoed));
        }

        @Test
        @DisplayName("recognises our own message by its flow tag even if the UID was rewritten")
        void recognisesOwnFlowTag() throws Exception {
            GeoChatMessage ours = new GeoChatMessage();
            ours.senderUid = "OPENFIRE.abc123";
            ours.senderCallsign = "alice";
            ours.chatroom = "Cyan";
            ours.text = "hello";
            CotEvent event = ours.toCotEvent("Openfire-SAMessage");

            // A relay that renumbers UIDs must not defeat loop detection.
            event.uid = "GeoChat.SOME-RELAY-REWROTE-THIS.Cyan.0001";

            assertTrue(guard.isOwnTraffic(event));
        }

        @Test
        @DisplayName("does not mistake a real ATAK message for our own")
        void allowsForeignTraffic() throws Exception {
            CotEvent theirs = CotXml.parse("""
                <event version="2.0" uid="GeoChat.ANDROID-7.All Chat Rooms.0001" type="b-t-f"
                       how="h-g-i-g-o" time="2026-04-10T13:41:23.000Z" start="2026-04-10T13:41:23.000Z"
                       stale="2026-04-11T13:41:23.000Z">
                  <point lat="0" lon="0" hae="9999999" ce="9999999" le="9999999"/>
                  <detail><remarks to="All Chat Rooms">hi</remarks></detail>
                </event>
                """);

            assertFalse(guard.isOwnTraffic(theirs));
        }

        @Test
        @DisplayName("suppresses a retransmit of the same message")
        void suppressesRetransmits() {
            String uid = "GeoChat.ANDROID-7.All Chat Rooms.0001";

            assertFalse(guard.isDuplicate(uid), "first sighting must pass");
            assertTrue(guard.isDuplicate(uid), "ATAK retransmits; the second must be dropped");
            assertTrue(guard.isDuplicate(uid));
            assertFalse(guard.isDuplicate("GeoChat.ANDROID-7.All Chat Rooms.0002"),
                "a genuinely different message must still get through");
        }

        @Test
        @DisplayName("keeps the recency cache bounded")
        void boundsMemory() {
            for (int i = 0; i < 10_000; i++) {
                guard.isDuplicate("GeoChat.ANDROID-7.All Chat Rooms." + i);
            }

            assertTrue(guard.trackedCount() <= 4096,
                "unbounded growth here would be a slow leak on a busy segment: " + guard.trackedCount());
        }
    }

    @Nested
    @DisplayName("RateLimiter")
    class Limits {

        @Test
        @DisplayName("allows a burst up to capacity then sheds load")
        void shedsLoad() {
            RateLimiter limiter = new RateLimiter(10);

            int allowed = 0;
            for (int i = 0; i < 50; i++) {
                if (limiter.tryAcquire()) allowed++;
            }

            assertEquals(10, allowed, "the bucket starts full and must not refill measurably in-loop");
            assertEquals(40, limiter.droppedCount());
        }

        @Test
        @DisplayName("refills over time")
        void refills() throws Exception {
            RateLimiter limiter = new RateLimiter(600);       // 10 per second
            while (limiter.tryAcquire()) {
                // drain
            }

            Thread.sleep(250);

            assertTrue(limiter.tryAcquire(), "a quarter second at 600/min must yield at least one permit");
        }

        @Test
        @DisplayName("never rejects everything, even if configured to zero")
        void survivesZeroRate() {
            // A zero rate would silently disable the bridge; clamp to something usable instead.
            assertTrue(new RateLimiter(0).tryAcquire());
        }
    }

    @Nested
    @DisplayName("MeshContactRegistry")
    class Contacts {

        private CotEvent beacon(String uid, String callsign, String team, String stale) throws Exception {
            return CotXml.parse("""
                <event version="2.0" uid="%s" type="a-f-G-U-C" how="h-e"
                       time="2026-03-15T15:30:00.000Z" start="2026-03-15T15:30:00.000Z" stale="%s">
                  <point lat="12.0" lon="91.0" hae="0" ce="0" le="0"/>
                  <detail>
                    <contact callsign="%s"/>
                    <__group name="%s" role="Team Member"/>
                  </detail>
                </event>
                """.formatted(uid, stale, callsign, team));
        }

        @Test
        @DisplayName("builds a roster from position beacons")
        void tracksContacts() throws Exception {
            MeshContactRegistry registry = new MeshContactRegistry();

            MeshContact contact = registry.observe(beacon("ANDROID-1", "ALPHA", "Cyan", "2099-01-01T00:00:00.000Z"));

            assertNotNull(contact);
            assertEquals("ALPHA", contact.displayName());
            assertEquals("Cyan", contact.team);
            assertEquals("Team Member", contact.role);
            assertEquals(1, registry.size());
        }

        @Test
        @DisplayName("ignores chat events — only beacons build the roster")
        void ignoresNonSaEvents() throws Exception {
            MeshContactRegistry registry = new MeshContactRegistry();

            assertNull(registry.observe(CotXml.parse("""
                <event version="2.0" uid="GeoChat.A.All Chat Rooms.1" type="b-t-f" how="h-g-i-g-o"
                       time="2026-04-10T13:41:23.000Z" start="2026-04-10T13:41:23.000Z"
                       stale="2026-04-11T13:41:23.000Z">
                  <point lat="0" lon="0" hae="9999999" ce="9999999" le="9999999"/><detail/>
                </event>
                """)));
            assertEquals(0, registry.size());
        }

        @Test
        @DisplayName("treats a chat message as proof of presence")
        void chatCountsAsPresence() {
            MeshContactRegistry registry = new MeshContactRegistry();

            // On a lossy link, chat may arrive before any beacon does.
            MeshContact contact = registry.touch("ANDROID-2", "BRAVO");

            assertNotNull(contact);
            assertEquals("BRAVO", contact.displayName());
            assertEquals(1, registry.size());
        }

        @Test
        @DisplayName("evicts a contact once its beacon goes stale")
        void evictsStaleContacts() throws Exception {
            MeshContactRegistry registry = new MeshContactRegistry();
            registry.setGraceSeconds(0);
            List<String> departed = new ArrayList<>();
            registry.addListener(new RecordingListener(new ArrayList<>(), new ArrayList<>(), departed));

            // A stale time before the start time gives no interval, so with no grace the contact
            // expires as soon as our own clock moves on; the absolute timestamp decides nothing.
            registry.observe(beacon("ANDROID-3", "CHARLIE", "Red", "2020-01-01T00:00:00.000Z"));
            assertEquals(1, registry.size());

            Thread.sleep(10);
            registry.sweep();

            assertEquals(0, registry.size());
            assertEquals(List.of("ANDROID-3"), departed);
        }

        @Test
        @DisplayName("keeps a slow beaconer alive via its own stale time, not a fixed timeout")
        void honoursPerClientStaleTime() throws Exception {
            MeshContactRegistry registry = new MeshContactRegistry();
            registry.setGraceSeconds(60);

            registry.observe(beacon("ANDROID-4", "DELTA", "Cyan", "2099-01-01T00:00:00.000Z"));
            registry.sweep();

            assertEquals(1, registry.size(), "a client that beacons rarely must not be evicted early");
        }

        @Test
        @DisplayName("reports a rename so the room roster can follow it")
        void reportsRename() throws Exception {
            MeshContactRegistry registry = new MeshContactRegistry();
            List<String> updated = new ArrayList<>();
            registry.addListener(new RecordingListener(new ArrayList<>(), updated, new ArrayList<>()));

            registry.observe(beacon("ANDROID-5", "ECHO", "Cyan", "2099-01-01T00:00:00.000Z"));
            registry.observe(beacon("ANDROID-5", "ECHO-2", "Cyan", "2099-01-01T00:00:00.000Z"));

            assertEquals(List.of("ANDROID-5"), updated);
            assertEquals(1, registry.size(), "a rename is the same contact, not a new one");
        }

        @Test
        @DisplayName("reports a rename heard in chat as well as one heard in a beacon")
        void reportsRenameFromChat() throws Exception {
            MeshContactRegistry registry = new MeshContactRegistry();
            List<String> updated = new ArrayList<>();
            registry.addListener(new RecordingListener(new ArrayList<>(), updated, new ArrayList<>()));

            registry.observe(beacon("ANDROID-8", "HOTEL", "Cyan", "2099-01-01T00:00:00.000Z"));
            registry.touch("ANDROID-8", "HOTEL-2");

            assertEquals(List.of("ANDROID-8"), updated);
            assertEquals("HOTEL-2", registry.get("ANDROID-8").displayName());
        }

        @Test
        @DisplayName("a failing listener does not keep the others from hearing about a contact")
        void listenerFailureIsContained() throws Exception {
            MeshContactRegistry registry = new MeshContactRegistry();
            registry.setGraceSeconds(0);
            registry.addListener(new FailingListener());
            List<String> appeared = new ArrayList<>();
            List<String> updated = new ArrayList<>();
            List<String> expired = new ArrayList<>();
            registry.addListener(new RecordingListener(appeared, updated, expired));

            registry.observe(beacon("ANDROID-9", "INDIA", "Cyan", "2020-01-01T00:00:00.000Z"));
            registry.observe(beacon("ANDROID-9", "INDIA-2", "Cyan", "2020-01-01T00:00:00.000Z"));
            Thread.sleep(10);
            registry.sweep();

            assertEquals(List.of("ANDROID-9"), appeared);
            assertEquals(List.of("ANDROID-9"), updated);
            assertEquals(List.of("ANDROID-9"), expired);
        }

        private static final class FailingListener implements MeshContactRegistry.Listener {

            @Override
            public void onContactAppeared(MeshContact contact) {
                throw new IllegalStateException("listener defect");
            }

            @Override
            public void onContactUpdated(MeshContact contact, String previousCallsign, String previousTeam) {
                throw new IllegalStateException("listener defect");
            }

            @Override
            public void onContactExpired(MeshContact contact) {
                throw new IllegalStateException("listener defect");
            }
        }

        @Test
        @DisplayName("selects a team case-insensitively")
        void selectsTeam() throws Exception {
            MeshContactRegistry registry = new MeshContactRegistry();
            registry.observe(beacon("ANDROID-6", "FOXTROT", "Cyan", "2099-01-01T00:00:00.000Z"));
            registry.observe(beacon("ANDROID-7", "GOLF", "Red", "2099-01-01T00:00:00.000Z"));

            // Capitalisation of team names varies between ATAK versions.
            assertEquals(1, registry.onTeam("cyan").size());
            assertEquals(1, registry.onTeam("CYAN").size());
            assertEquals("FOXTROT", registry.onTeam("Cyan").get(0).displayName());
            assertEquals(0, registry.onTeam("Purple").size());
        }

        private record RecordingListener(List<String> appeared, List<String> updated, List<String> expired)
            implements MeshContactRegistry.Listener {

            @Override
            public void onContactAppeared(MeshContact contact) {
                appeared.add(contact.uid);
            }

            @Override
            public void onContactUpdated(MeshContact contact, String previousCallsign, String previousTeam) {
                updated.add(contact.uid);
            }

            @Override
            public void onContactExpired(MeshContact contact) {
                expired.add(contact.uid);
            }
        }
    }

    @Nested
    @DisplayName("Room default rules")
    class Defaults {

        @Test
        @DisplayName("matches a wildcard prefix")
        void matchesPrefix() {
            RoomDefaults.Rule rule = new RoomDefaults.Rule("cyan-*", "Cyan");

            assertTrue(rule.matches("cyan-ops"));
            assertTrue(rule.matches("cyan-"));
            assertFalse(rule.matches("red-ops"));
            assertFalse(rule.matches("acyan-ops"));
        }

        @Test
        @DisplayName("matches case-insensitively without corrupting its own quoting")
        void matchesCaseInsensitively() {
            // The naive implementation lower-cases the assembled regex, turning \Q..\E quoting
            // into \q..\e — \e being the escape character — so the rule silently stops matching.
            RoomDefaults.Rule rule = new RoomDefaults.Rule("MESH-*", "All Chat Rooms");

            assertTrue(rule.matches("mesh-alpha"));
            assertTrue(rule.matches("MESH-ALPHA"));
            assertTrue(rule.matches("Mesh-Alpha"));
        }

        @Test
        @DisplayName("treats regex metacharacters in a pattern as literals")
        void quotesMetacharacters() {
            RoomDefaults.Rule rule = new RoomDefaults.Rule("ops.team+1", "Cyan");

            assertTrue(rule.matches("ops.team+1"));
            assertFalse(rule.matches("opsXteamX1"), "the dot and plus must not act as regex operators");
        }

        @Test
        @DisplayName("supports a bare wildcard and interior wildcards")
        void supportsWildcardForms() {
            assertTrue(new RoomDefaults.Rule("*", "All Chat Rooms").matches("anything"));
            assertTrue(new RoomDefaults.Rule("team-*-ops", "Cyan").matches("team-cyan-ops"));
            assertFalse(new RoomDefaults.Rule("team-*-ops", "Cyan").matches("team-cyan-chat"));
        }

        @Test
        @DisplayName("does not match a null room name")
        void handlesNull() {
            assertFalse(new RoomDefaults.Rule("*", "Cyan").matches(null));
        }
    }
}
