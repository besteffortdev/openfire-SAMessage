package com.igniterealtime.openfire.plugin.samessage.cot;

import org.dom4j.DocumentHelper;
import org.dom4j.Element;
import org.dom4j.Node;

import java.util.Iterator;
import java.util.List;

/**
 * Codec for TAK protocol version 1 — the protobuf payload ATAK and WinTAK send in Mesh SA mode,
 * and the format worth using on a bandwidth-limited radio link (a position report costs roughly a
 * third of its XML equivalent).
 *
 * <h2>The detail split</h2>
 * {@code Detail} models only six common children of {@code <detail>} as typed messages; everything
 * else travels as {@code xmlDetail}, an opaque XML fragment. GeoChat's entire payload —
 * {@code __chat}, {@code chatgrp}, {@code remarks}, {@code marti}, {@code link} — lands in that
 * fragment, so a chat bridge has to handle both halves either way.
 *
 * <p>The protocol is strict about how the split is performed, and this class follows it literally:
 * a child element is only converted to its typed message if it appears exactly once, has no
 * children of its own, and carries <em>no attribute the typed message cannot represent</em>. A
 * {@code <contact>} that also has a {@code phone} attribute therefore travels whole in
 * {@code xmlDetail} rather than being silently truncated to endpoint+callsign. Anything not
 * converted stays in the fragment untouched, which is what makes an unknown detail child survive a
 * decode/encode round trip.</p>
 *
 * <p>Decoding applies the mirror-image rule, including the spec's tie-breaker for senders that got
 * it wrong: if {@code xmlDetail} already contains an element that a typed message would also
 * produce, the XML wins and the typed message is dropped.</p>
 */
public final class TakProtobuf {

    // ── TakMessage ──
    private static final int F_TAKMSG_CONTROL = 1;
    private static final int F_TAKMSG_EVENT = 2;

    // ── TakControl ──
    private static final int F_CTRL_MIN = 1;
    private static final int F_CTRL_MAX = 2;
    private static final int F_CTRL_UID = 3;

    // ── CotEvent ──
    private static final int F_EV_TYPE = 1;
    private static final int F_EV_ACCESS = 2;
    private static final int F_EV_QOS = 3;
    private static final int F_EV_OPEX = 4;
    private static final int F_EV_UID = 5;
    private static final int F_EV_SEND_TIME = 6;
    private static final int F_EV_START_TIME = 7;
    private static final int F_EV_STALE_TIME = 8;
    private static final int F_EV_HOW = 9;
    private static final int F_EV_LAT = 10;
    private static final int F_EV_LON = 11;
    private static final int F_EV_HAE = 12;
    private static final int F_EV_CE = 13;
    private static final int F_EV_LE = 14;
    private static final int F_EV_DETAIL = 15;

    // ── Detail ──
    private static final int F_DET_XML = 1;
    private static final int F_DET_CONTACT = 2;
    private static final int F_DET_GROUP = 3;
    private static final int F_DET_PRECISION_LOCATION = 4;
    private static final int F_DET_STATUS = 5;
    private static final int F_DET_TAKV = 6;
    private static final int F_DET_TRACK = 7;

    /**
     * The six {@code <detail>} children protobuf models natively, each paired with the exact set
     * of attributes its typed message can carry. An element bearing anything outside its set is
     * not convertible and must travel whole in {@code xmlDetail}.
     */
    private enum TypedDetail {
        CONTACT("contact", F_DET_CONTACT, "endpoint", "callsign"),
        GROUP("__group", F_DET_GROUP, "name", "role"),
        PRECISION_LOCATION("precisionlocation", F_DET_PRECISION_LOCATION, "geopointsrc", "altsrc"),
        STATUS("status", F_DET_STATUS, "battery"),
        TAKV("takv", F_DET_TAKV, "device", "platform", "os", "version"),
        TRACK("track", F_DET_TRACK, "speed", "course");

        final String element;
        final int field;
        final String[] attributes;

        TypedDetail(String element, int field, String... attributes) {
            this.element = element;
            this.field = field;
            this.attributes = attributes;
        }

        boolean isNumeric() {
            return this == STATUS || this == TRACK;
        }
    }

    private TakProtobuf() {
    }

    // ── decode ──────────────────────────────────────────────────────────────────

    /** Decodes a {@code TakMessage} payload (the bytes after the frame header). */
    public static TakMessage decode(byte[] data, int offset, int length) throws CotParseException {
        return readTakMessage(new ProtoWire.Reader(data, offset, length));
    }

    private static TakMessage readTakMessage(ProtoWire.Reader r) throws CotParseException {
        TakMessage msg = new TakMessage();
        while (r.hasMore()) {
            int field = r.readTag();
            if (r.lastWireType() != ProtoWire.WIRE_LENGTH) {
                r.skipField();
                continue;
            }
            switch (field) {
                case F_TAKMSG_CONTROL -> msg.control = readTakControl(r.readMessage());
                case F_TAKMSG_EVENT -> msg.event = readCotEvent(r.readMessage());
                default -> r.skipField();
            }
        }
        return msg;
    }

    private static TakControl readTakControl(ProtoWire.Reader r) throws CotParseException {
        TakControl c = new TakControl();
        while (r.hasMore()) {
            int field = r.readTag();
            switch (field) {
                case F_CTRL_MIN -> c.minProtoVersion = expectVarint(r) ? r.readUInt32() : skipTo(r, 0);
                case F_CTRL_MAX -> c.maxProtoVersion = expectVarint(r) ? r.readUInt32() : skipTo(r, 0);
                case F_CTRL_UID -> {
                    if (r.lastWireType() == ProtoWire.WIRE_LENGTH) c.contactUid = r.readString();
                    else r.skipField();
                }
                default -> r.skipField();
            }
        }
        return c;
    }

    private static CotEvent readCotEvent(ProtoWire.Reader r) throws CotParseException {
        CotEvent e = new CotEvent();
        // Protobuf carries no <event version>; it is a fixed part of the CoT schema, so the
        // model default ("2.0") stands.
        while (r.hasMore()) {
            int field = r.readTag();
            int wire = r.lastWireType();
            switch (field) {
                case F_EV_TYPE -> e.type = readStr(r, wire);
                case F_EV_ACCESS -> e.access = readStr(r, wire);
                case F_EV_QOS -> e.qos = readStr(r, wire);
                case F_EV_OPEX -> e.opex = readStr(r, wire);
                case F_EV_UID -> e.uid = readStr(r, wire);
                case F_EV_HOW -> e.how = readStr(r, wire);
                case F_EV_SEND_TIME -> e.sendTime = readLong(r, wire);
                case F_EV_START_TIME -> e.startTime = readLong(r, wire);
                case F_EV_STALE_TIME -> e.staleTime = readLong(r, wire);
                case F_EV_LAT -> e.lat = readDbl(r, wire);
                case F_EV_LON -> e.lon = readDbl(r, wire);
                case F_EV_HAE -> e.hae = readDbl(r, wire);
                case F_EV_CE -> e.ce = readDbl(r, wire);
                case F_EV_LE -> e.le = readDbl(r, wire);
                case F_EV_DETAIL -> {
                    if (wire == ProtoWire.WIRE_LENGTH) e.detail = readDetail(r.readMessage());
                    else r.skipField();
                }
                default -> r.skipField();
            }
        }
        // Proto3 omits zero-valued doubles, so an event with no altitude reads back as 0.0 rather
        // than the 9999999 sentinel the model defaults to. That is the correct decode — protobuf
        // says the sender wrote 0 — so leave it; do not re-apply the sentinel here.
        return e;
    }

    /** Rebuilds a {@code <detail>} element from the fragment plus whichever typed messages are set. */
    private static Element readDetail(ProtoWire.Reader r) throws CotParseException {
        String xmlDetail = null;
        Element[] typed = new Element[TypedDetail.values().length];

        while (r.hasMore()) {
            int field = r.readTag();
            if (r.lastWireType() != ProtoWire.WIRE_LENGTH) {
                r.skipField();
                continue;
            }
            if (field == F_DET_XML) {
                xmlDetail = r.readString();
                continue;
            }
            TypedDetail kind = byField(field);
            if (kind == null) {
                r.skipField();
                continue;
            }
            typed[kind.ordinal()] = readTypedDetail(kind, r.readMessage());
        }

        Element detail = (xmlDetail == null || xmlDetail.isBlank())
            ? DocumentHelper.createElement("detail")
            : CotXml.parseDetailFragment(xmlDetail);

        for (TypedDetail kind : TypedDetail.values()) {
            Element el = typed[kind.ordinal()];
            // Spec tie-breaker: a sender that failed to strip the element it also encoded typed
            // leaves both on the wire. The XML fragment is authoritative — it is the lossless
            // copy — so the typed message is discarded rather than producing a duplicate child.
            if (el != null && detail.element(kind.element) == null) {
                detail.add(el);
            }
        }
        return detail;
    }

    /** Decodes one typed detail message back into the XML element it stands for. */
    private static Element readTypedDetail(TypedDetail kind, ProtoWire.Reader r) throws CotParseException {
        Element el = DocumentHelper.createElement(kind.element);
        while (r.hasMore()) {
            int field = r.readTag();
            int wire = r.lastWireType();
            // Typed-message field numbers are 1-based positions in the same order as
            // TypedDetail.attributes, which is how the two stay in step.
            if (field < 1 || field > kind.attributes.length) {
                r.skipField();
                continue;
            }
            String name = kind.attributes[field - 1];
            String value;
            if (kind == TypedDetail.STATUS) {
                value = wire == ProtoWire.WIRE_VARINT ? Integer.toString(r.readUInt32()) : null;
            } else if (kind == TypedDetail.TRACK) {
                value = wire == ProtoWire.WIRE_FIXED64 ? CotXml.formatDouble(r.readDouble()) : null;
            } else {
                value = wire == ProtoWire.WIRE_LENGTH ? r.readString() : null;
            }
            if (value == null) {
                r.skipField();
            } else if (!value.isEmpty()) {
                el.addAttribute(name, value);
            }
        }
        // Proto3 default values are indistinguishable from absent, so a message whose every field
        // was defaulted yields an attribute-less element. Emitting <status/> for that would add a
        // child the sender never wrote.
        return el.attributeCount() == 0 ? null : el;
    }

    // ── encode ──────────────────────────────────────────────────────────────────

    /** Encodes a {@code TakMessage} payload (frame header not included — see {@link TakFrame}). */
    public static byte[] encode(TakMessage msg) {
        ProtoWire.Writer w = new ProtoWire.Writer();
        if (msg.control != null) w.writeMessage(F_TAKMSG_CONTROL, writeTakControl(msg.control));
        if (msg.event != null) w.writeMessage(F_TAKMSG_EVENT, writeCotEvent(msg.event));
        return w.toByteArray();
    }

    private static ProtoWire.Writer writeTakControl(TakControl c) {
        ProtoWire.Writer w = new ProtoWire.Writer();
        w.writeUInt32(F_CTRL_MIN, c.minProtoVersion);
        w.writeUInt32(F_CTRL_MAX, c.maxProtoVersion);
        w.writeString(F_CTRL_UID, c.contactUid);
        return w;
    }

    private static ProtoWire.Writer writeCotEvent(CotEvent e) {
        ProtoWire.Writer w = new ProtoWire.Writer();
        w.writeString(F_EV_TYPE, e.type);
        w.writeString(F_EV_ACCESS, e.access);
        w.writeString(F_EV_QOS, e.qos);
        w.writeString(F_EV_OPEX, e.opex);
        w.writeString(F_EV_UID, e.uid);
        w.writeUInt64(F_EV_SEND_TIME, e.sendTime);
        w.writeUInt64(F_EV_START_TIME, e.startTime);
        w.writeUInt64(F_EV_STALE_TIME, e.staleTime);
        w.writeString(F_EV_HOW, e.how);
        w.writeDouble(F_EV_LAT, e.lat);
        w.writeDouble(F_EV_LON, e.lon);
        w.writeDouble(F_EV_HAE, e.hae);
        w.writeDouble(F_EV_CE, e.ce);
        w.writeDouble(F_EV_LE, e.le);
        if (e.detail != null) {
            ProtoWire.Writer detail = writeDetail(e.detail);
            if (!detail.isEmpty()) w.writeMessage(F_EV_DETAIL, detail);
        }
        return w;
    }

    /** Performs the sender-side detail split described in the class javadoc. */
    private static ProtoWire.Writer writeDetail(Element detail) {
        ProtoWire.Writer w = new ProtoWire.Writer();
        Element remainder = detail.createCopy();

        for (TypedDetail kind : TypedDetail.values()) {
            List<Element> matches = remainder.elements(kind.element);
            if (matches.size() != 1) continue;      // absent, or repeated beyond what the field models
            Element el = matches.get(0);
            ProtoWire.Writer typed = writeTypedDetail(kind, el);
            if (typed == null || typed.isEmpty()) continue;
            w.writeMessage(kind.field, typed);
            remainder.remove(el);                   // converted, so it must not also appear in xmlDetail
        }

        String fragment = innerXml(remainder);
        if (!fragment.isEmpty()) w.writeString(F_DET_XML, fragment);
        return w;
    }

    /**
     * Encodes one detail child as its typed message, or returns null when the element is not
     * losslessly convertible — an unrepresentable attribute, a nested child, or a value that will
     * not parse as the field's type. A null answer sends the whole element to {@code xmlDetail}
     * instead, which is what keeps the conversion lossless.
     */
    private static ProtoWire.Writer writeTypedDetail(TypedDetail kind, Element el) {
        if (!el.elements().isEmpty()) return null;
        if (el.getTextTrim() != null && !el.getTextTrim().isEmpty()) return null;

        for (Object o : el.attributes()) {
            String name = ((org.dom4j.Attribute) o).getName();
            boolean known = false;
            for (String a : kind.attributes) {
                if (a.equals(name)) {
                    known = true;
                    break;
                }
            }
            if (!known) return null;
        }

        ProtoWire.Writer w = new ProtoWire.Writer();
        for (int i = 0; i < kind.attributes.length; i++) {
            String raw = el.attributeValue(kind.attributes[i]);
            if (raw == null || raw.isEmpty()) continue;
            int field = i + 1;
            if (kind == TypedDetail.STATUS) {
                try {
                    long battery = Long.parseLong(raw.trim());
                    if (battery < 0 || battery > 0xFFFFFFFFL) return null;
                    w.writeUInt32(field, (int) battery);
                } catch (NumberFormatException nfe) {
                    return null;
                }
            } else if (kind == TypedDetail.TRACK) {
                try {
                    w.writeDouble(field, Double.parseDouble(raw.trim()));
                } catch (NumberFormatException nfe) {
                    return null;
                }
            } else {
                w.writeString(field, raw);
            }
        }
        return w;
    }

    /**
     * Serialises everything inside {@code <detail>} without the enclosing tags or an XML header,
     * which is exactly the shape {@code xmlDetail} is defined to hold.
     */
    private static String innerXml(Element detail) {
        StringBuilder sb = new StringBuilder();
        for (Iterator<Node> it = detail.nodeIterator(); it.hasNext(); ) {
            sb.append(it.next().asXML());
        }
        return sb.toString().trim();
    }

    // ── small readers ───────────────────────────────────────────────────────────

    private static TypedDetail byField(int field) {
        for (TypedDetail k : TypedDetail.values()) {
            if (k.field == field) return k;
        }
        return null;
    }

    private static boolean expectVarint(ProtoWire.Reader r) {
        return r.lastWireType() == ProtoWire.WIRE_VARINT;
    }

    private static int skipTo(ProtoWire.Reader r, int fallback) throws CotParseException {
        r.skipField();
        return fallback;
    }

    private static String readStr(ProtoWire.Reader r, int wire) throws CotParseException {
        if (wire != ProtoWire.WIRE_LENGTH) {
            r.skipField();
            return null;
        }
        return r.readString();
    }

    private static long readLong(ProtoWire.Reader r, int wire) throws CotParseException {
        if (wire != ProtoWire.WIRE_VARINT) {
            r.skipField();
            return 0L;
        }
        return r.readVarint();
    }

    private static double readDbl(ProtoWire.Reader r, int wire) throws CotParseException {
        if (wire != ProtoWire.WIRE_FIXED64) {
            r.skipField();
            return 0d;
        }
        return r.readDouble();
    }
}
