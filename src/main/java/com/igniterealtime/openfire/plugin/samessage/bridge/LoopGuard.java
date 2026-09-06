package com.igniterealtime.openfire.plugin.samessage.bridge;

import com.igniterealtime.openfire.plugin.samessage.cot.CotEvent;
import org.dom4j.Element;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Stops the bridge from re-injecting its own traffic, and from injecting the same message twice.
 *
 * <p>Two independent mechanisms, because either one alone has a hole:</p>
 * <ul>
 *   <li><strong>Identity.</strong> Every event the bridge sends carries a UID under a known prefix
 *       and a {@code <_flow-tags_>} marker. Either is enough to recognise our own transmission
 *       echoed back — by multicast loopback, by a repeater on the mesh, or by a second bridge on
 *       the same segment. The flow tag survives a relay that rewrites UIDs; the prefix survives a
 *       relay that strips unknown detail elements.</li>
 *   <li><strong>Recency.</strong> ATAK retransmits chat messages that go unacknowledged, and a
 *       mesh with overlapping radio coverage delivers the same datagram more than once. Message
 *       UIDs seen recently are suppressed so a room does not fill with duplicates.</li>
 * </ul>
 *
 * <p>The recency cache is bounded in both size and age: unbounded would be a slow memory leak on a
 * busy segment, and entries have to expire or a legitimate ATAK message id reuse would be
 * swallowed hours later.</p>
 */
public class LoopGuard {

    /** Deliberately generous — a retransmit cycle is seconds, so a minute covers it comfortably. */
    private static final long SEEN_TTL_MILLIS = 60_000L;

    /** Caps memory on a busy segment. Well above any plausible per-minute chat volume. */
    private static final int SEEN_MAX_ENTRIES = 4096;

    private final Map<String, Long> seen = new LinkedHashMap<>(256, 0.75f, false) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Long> eldest) {
            return size() > SEEN_MAX_ENTRIES;
        }
    };

    private volatile String uidPrefix;
    private volatile String flowTag;

    public LoopGuard(String uidPrefix, String flowTag) {
        this.uidPrefix = uidPrefix;
        this.flowTag = flowTag;
    }

    public void configure(String uidPrefix, String flowTag) {
        this.uidPrefix = uidPrefix;
        this.flowTag = flowTag;
    }

    /** True if this event originated from this bridge and must not be relayed back inward. */
    public boolean isOwnTraffic(CotEvent event) {
        if (event == null) return false;

        String tag = flowTag;
        if (tag != null && !tag.isEmpty()) {
            Element flowTags = event.detailChild("_flow-tags_");
            if (flowTags != null && flowTags.attribute(tag) != null) return true;
        }

        String prefix = uidPrefix;
        if (prefix != null && !prefix.isEmpty() && event.uid != null) {
            // Matches both a plain SA-style uid ("OPENFIRE.abc123") and the composite GeoChat form
            // ("GeoChat.OPENFIRE.abc123.<room>.<msgId>").
            if (event.uid.startsWith(prefix) || event.uid.startsWith("GeoChat." + prefix)) return true;
        }
        return false;
    }

    /**
     * Records an event UID and reports whether it has already been handled recently.
     *
     * @return true if this is a duplicate that should be dropped
     */
    public synchronized boolean isDuplicate(String eventUid) {
        if (eventUid == null || eventUid.isEmpty()) return false;

        long now = System.currentTimeMillis();
        seen.entrySet().removeIf(e -> now - e.getValue() > SEEN_TTL_MILLIS);

        Long previous = seen.put(eventUid, now);
        return previous != null && now - previous <= SEEN_TTL_MILLIS;
    }

    /** Marks an outbound event's UID as seen, so its own echo is suppressed by recency too. */
    public synchronized void remember(String eventUid) {
        if (eventUid != null && !eventUid.isEmpty()) seen.put(eventUid, System.currentTimeMillis());
    }

    public synchronized int trackedCount() {
        return seen.size();
    }
}
