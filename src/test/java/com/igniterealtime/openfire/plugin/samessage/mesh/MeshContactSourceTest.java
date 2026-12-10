package com.igniterealtime.openfire.plugin.samessage.mesh;

import com.igniterealtime.openfire.plugin.samessage.cot.CotEvent;
import com.igniterealtime.openfire.plugin.samessage.net.SourceFilter;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/** Contacts remember who sent their beacon, so a newly ignored sender's contacts can leave at once. */
class MeshContactSourceTest {

    private static CotEvent beacon(String uid) {
        long now = System.currentTimeMillis();
        CotEvent event = new CotEvent();
        event.type = "a-f-G-U-C";
        event.uid = uid;
        event.how = "m-g";
        event.startTime = now;
        event.staleTime = now + 300_000L;
        return event;
    }

    @Test
    void contactsFromAnIgnoredSenderAreRemovedAndListenersTold() throws Exception {
        MeshContactRegistry registry = new MeshContactRegistry();
        List<String> expired = new ArrayList<>();
        registry.addListener(new MeshContactRegistry.Listener() {
            @Override
            public void onContactAppeared(MeshContact contact) {
            }

            @Override
            public void onContactUpdated(MeshContact contact, String previousCallsign, String previousTeam) {
            }

            @Override
            public void onContactExpired(MeshContact contact) {
                expired.add(contact.uid);
            }
        });

        InetAddress takServer = InetAddress.getByName("192.0.2.15");
        registry.observe(beacon("TAK-USER-1"), takServer);
        registry.observe(beacon("TAK-USER-2"), takServer);
        registry.observe(beacon("ANDROID-RADIO"), InetAddress.getByName("198.51.100.7"));
        registry.touch("ANDROID-CHAT-ONLY", "chatter");          // heard only through chat: no source

        int removed = registry.removeFrom(SourceFilter.parse("192.0.2.0/24")::matches);

        assertEquals(2, removed);
        assertEquals(List.of("TAK-USER-1", "TAK-USER-2"), expired.stream().sorted().toList());
        assertNull(registry.get("TAK-USER-1"));
        assertNotNull(registry.get("ANDROID-RADIO"));
        assertNotNull(registry.get("ANDROID-CHAT-ONLY"));
    }

    @Test
    void theLatestBeaconDecidesTheSource() throws Exception {
        MeshContactRegistry registry = new MeshContactRegistry();
        registry.observe(beacon("ANDROID-1"), InetAddress.getByName("192.0.2.15"));
        registry.observe(beacon("ANDROID-1"), InetAddress.getByName("198.51.100.7"));   // now heard directly

        assertEquals(0, registry.removeFrom(SourceFilter.parse("192.0.2.15")::matches));
        assertNotNull(registry.get("ANDROID-1"));
    }
}
