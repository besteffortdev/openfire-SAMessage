package com.igniterealtime.openfire.plugin.samessage.cot;

import org.dom4j.Element;

/**
 * One Cursor-on-Target event — the single unit of traffic ATAK puts on the wire, whether that
 * wire carries XML ({@link CotXml}) or TAK Protocol v1 protobuf ({@link TakProtobuf}).
 *
 * <p>Both codecs produce and consume this same shape, so everything above the codec layer is
 * written once. The one deliberate asymmetry is {@link #detail}: it is always kept as a live
 * dom4j {@code <detail>} element, even when the event arrived as protobuf. Protobuf models a
 * handful of common detail children as typed messages and dumps everything else into an opaque
 * XML blob, and GeoChat's payload ({@code __chat}, {@code chatgrp}, {@code remarks}, {@code marti})
 * lands entirely in that blob. Normalising to the XML tree on the way in means the chat logic
 * never has to care which format the sender used, and detail children this plugin has never
 * heard of survive a decode/encode round trip untouched.</p>
 *
 * <p>Times are epoch milliseconds; the XML codec converts to and from the ISO-8601 strings CoT
 * uses on the XML wire.</p>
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
    /** TAK protocol version announcement (carries a TakControl, no useful point data). */
    public static final String TYPE_TAK_PROTOCOL_SUPPORT = "t-x-takp-v";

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

    /**
     * The {@code <detail>} subtree, or null if the event had none. Detached from any document —
     * the codecs adopt it into whichever tree they are building.
     */
    public Element detail;

    public boolean isChat() {
        return TYPE_CHAT.equals(type);
    }

    /** True for delivery/read receipts, which ride the same chat channel as real messages. */
    public boolean isChatReceipt() {
        return TYPE_CHAT_DELIVERY.equals(type) || TYPE_CHAT_READ.equals(type);
    }

    /**
     * True for a position/situational-awareness report. CoT types are dotted hierarchies, so this
     * matches the whole atom-friendly-ground family ({@code a-f-G-U-C}, {@code a-f-G-U-C-I}, ...)
     * rather than one exact string.
     */
    public boolean isSituationalAwareness() {
        return type != null && type.startsWith("a-");
    }

    /** First direct child of {@code <detail>} with this name, or null. */
    public Element detailChild(String name) {
        return detail == null ? null : detail.element(name);
    }

    @Override
    public String toString() {
        return "CotEvent[type=" + type + ", uid=" + uid + ", how=" + how + "]";
    }
}
