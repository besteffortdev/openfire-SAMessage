package com.igniterealtime.openfire.plugin.samessage.bridge;

import com.igniterealtime.openfire.plugin.samessage.cot.CotEvent;
import org.dom4j.Element;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Stops the bridge from relaying its own traffic back in, and from relaying a message twice. Our
 * events are recognised by UID prefix or flow tag; duplicates by a bounded cache of recent UIDs.
 */
public class LoopGuard {

    /** A retransmit cycle is seconds, so a minute covers it comfortably. */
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

        if (carriesOurFlowTag(event)) return true;

        String prefix = uidPrefix;
        if (prefix != null && !prefix.isEmpty() && event.uid != null) {
            // Both a plain SA uid ("OPENFIRE.abc123") and a GeoChat one ("GeoChat.OPENFIRE.abc123.<room>.<id>").
            if (event.uid.startsWith(prefix) || event.uid.startsWith("GeoChat." + prefix)) return true;
        }
        return false;
    }

    /** True if the event carries our {@code _flow-tags_} marker, which only this bridge writes. */
    public boolean carriesOurFlowTag(CotEvent event) {
        String tag = flowTag;
        if (event == null || tag == null || tag.isEmpty()) return false;
        Element flowTags = event.detailChild("_flow-tags_");
        return flowTags != null && flowTags.attribute(tag) != null;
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
