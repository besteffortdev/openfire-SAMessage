package com.igniterealtime.openfire.plugin.samessage.cot;

import com.igniterealtime.openfire.plugin.samessage.LogSafe;
import org.dom4j.Element;

/**
 * One Cursor-on-Target event, the unit of traffic ATAK puts on the wire, whichever codec carried it.
 * The {@code <detail>} subtree is always kept as dom4j XML, so code above the codecs never cares
 * whether the event arrived as XML or protobuf. Times are epoch milliseconds.
 */
public class CotEvent {

    /** ATAK writes 9999999 in lat/lon-adjacent fields it has no value for. */
    public static final double UNKNOWN = 9999999d;

    /** CoT event type of a GeoChat message. */
    public static final String TYPE_CHAT = "b-t-f";
    /** GeoChat "delivered" receipt. */
    public static final String TYPE_CHAT_DELIVERY = "b-t-f-d";
    /** GeoChat "read" receipt. */
    public static final String TYPE_CHAT_READ = "b-t-f-r";

    /** CoT schema version attribute. Always "2.0" in practice; preserved verbatim if a peer differs. */
    public String version = "2.0";

    public String type;
    public String uid;
    public String how;

    /** Optional CoT attributes; null when absent. */
    public String access;
    public String qos;
    public String opex;

    /** {@code <event time>} — when the event was produced. Epoch millis. */
    public long sendTime;
    /** {@code <event start>} — when the event becomes valid. Epoch millis. */
    public long startTime;
    /** {@code <event stale>} — when the event should be discarded. Epoch millis. */
    public long staleTime;

    public double lat;
    public double lon;
    public double hae = UNKNOWN;
    public double ce = UNKNOWN;
    public double le = UNKNOWN;

    /** The {@code <detail>} subtree, detached from any document, or null if the event had none. */
    public Element detail;

    public boolean isChat() {
        return TYPE_CHAT.equals(type);
    }

    /** True for delivery/read receipts, which ride the same chat channel as real messages. */
    public boolean isChatReceipt() {
        return TYPE_CHAT_DELIVERY.equals(type) || TYPE_CHAT_READ.equals(type);
    }

    /** True for a position report: any type in the {@code a-} (atom) family, such as {@code a-f-G-U-C}. */
    public boolean isSituationalAwareness() {
        return type != null && type.startsWith("a-");
    }

    /** First direct child of {@code <detail>} with this name, or null. */
    public Element detailChild(String name) {
        return detail == null ? null : detail.element(name);
    }

    /** A log-safe rendering: every field in it arrived in an unauthenticated datagram. */
    @Override
    public String toString() {
        return "CotEvent[type=" + LogSafe.text(type) + ", uid=" + LogSafe.text(uid)
            + ", how=" + LogSafe.text(how) + "]";
    }
}
