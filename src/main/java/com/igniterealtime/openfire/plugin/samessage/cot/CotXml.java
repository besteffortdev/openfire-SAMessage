package com.igniterealtime.openfire.plugin.samessage.cot;

import org.dom4j.Document;
import org.dom4j.DocumentHelper;
import org.dom4j.Element;
import org.dom4j.io.SAXReader;
import org.xml.sax.Attributes;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.XMLFilterImpl;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;

/**
 * Codec for TAK protocol version 0 — Cursor-on-Target as plain XML, one {@code <event>} document
 * per datagram.
 *
 * <p>This is the fallback wire format (and the only one older clients speak), but it is also the
 * canonical in-memory shape for the {@code <detail>} subtree regardless of how an event actually
 * arrived; see {@link CotEvent#detail}.</p>
 */
public final class CotXml {

    /**
     * CoT timestamps on the XML wire are ISO-8601 with a "Z" zone. ATAK emits a variable number of
     * fractional-second digits (".71Z" as often as ".710Z"), which {@link DateTimeFormatter#ISO_INSTANT}
     * accepts on input; output is always normalised to milliseconds.
     */
    private static final DateTimeFormatter COT_TIME =
        DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

    /**
     * Deepest element nesting accepted, counting {@code <event>} itself. Real CoT is shallow —
     * {@code event/detail/__chat/chatgrp} is four, and the deepest drawing shapes ATAK produces are
     * a few more — so this is generous for traffic and tiny for the stack.
     */
    static final int MAX_ELEMENT_DEPTH = 64;

    private CotXml() {
    }

    /**
     * Parses one CoT XML datagram.
     *
     * @throws CotParseException if the payload is not a well-formed {@code <event>} document
     */
    public static CotEvent parse(byte[] data, int offset, int length) throws CotParseException {
        try {
            Document doc = reader().read(new ByteArrayInputStream(data, offset, length));
            return fromElement(doc.getRootElement());
        } catch (CotParseException e) {
            throw e;
        } catch (Exception e) {
            // Deliberately broad, and the one place in this class where that is right: the input
            // is an unauthenticated datagram, and dom4j is free to surface a malformed document as
            // an unchecked exception. Every failure has to leave here as a CotParseException, or a
            // hostile packet reaches the receive loop as a RuntimeException instead of a dropped
            // datagram. (CERT ERR07-J is about not *throwing* these; the signature above no longer
            // does.)
            throw new CotParseException("malformed CoT XML: " + e.getMessage(), e);
        }
    }

    public static CotEvent parse(String xml) throws CotParseException {
        byte[] b = xml.getBytes(StandardCharsets.UTF_8);
        return parse(b, 0, b.length);
    }

    /** Builds a {@link CotEvent} from an already-parsed {@code <event>} element. */
    public static CotEvent fromElement(Element event) throws CotParseException {
        if (event == null || !"event".equals(event.getName())) {
            throw new CotParseException("root element is not <event>");
        }

        CotEvent e = new CotEvent();
        e.version = attr(event, "version", "2.0");
        e.type = event.attributeValue("type");
        e.uid = event.attributeValue("uid");
        e.how = event.attributeValue("how");
        e.access = event.attributeValue("access");
        e.qos = event.attributeValue("qos");
        e.opex = event.attributeValue("opex");

        e.sendTime = parseTime(event.attributeValue("time"));
        e.startTime = parseTime(event.attributeValue("start"));
        e.staleTime = parseTime(event.attributeValue("stale"));

        Element point = event.element("point");
        if (point != null) {
            e.lat = parseDouble(point.attributeValue("lat"), 0d);
            e.lon = parseDouble(point.attributeValue("lon"), 0d);
            e.hae = parseDouble(point.attributeValue("hae"), CotEvent.UNKNOWN);
            e.ce = parseDouble(point.attributeValue("ce"), CotEvent.UNKNOWN);
            e.le = parseDouble(point.attributeValue("le"), CotEvent.UNKNOWN);
        }

        Element detail = event.element("detail");
        if (detail != null) {
            // Detach so the event owns a free-standing subtree: callers re-parent it into
            // whatever document they build next, and dom4j refuses to adopt an attached node.
            e.detail = detail.createCopy();
        }
        return e;
    }

    /** Serialises to a {@code <event>} element (no XML declaration). */
    public static Element toElement(CotEvent e) {
        Element event = DocumentHelper.createElement("event");
        // Attribute order is insertion order in dom4j; this matches the order ATAK itself writes,
        // which keeps side-by-side diffs against a packet capture readable.
        event.addAttribute("version", e.version == null ? "2.0" : e.version);
        addIfSet(event, "uid", e.uid);
        addIfSet(event, "type", e.type);
        addIfSet(event, "how", e.how);
        addIfSet(event, "access", e.access);
        addIfSet(event, "qos", e.qos);
        addIfSet(event, "opex", e.opex);
        event.addAttribute("time", formatTime(e.sendTime));
        event.addAttribute("start", formatTime(e.startTime));
        event.addAttribute("stale", formatTime(e.staleTime));

        Element point = event.addElement("point");
        point.addAttribute("lat", formatDouble(e.lat));
        point.addAttribute("lon", formatDouble(e.lon));
        point.addAttribute("hae", formatDouble(e.hae));
        point.addAttribute("ce", formatDouble(e.ce));
        point.addAttribute("le", formatDouble(e.le));

        if (e.detail != null) {
            event.add(e.detail.createCopy());
        }
        return event;
    }

    /** Serialises to the exact bytes to put in a datagram, XML declaration included. */
    public static byte[] toBytes(CotEvent e) {
        return toXml(e).getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Serialises to an XML string with the declaration ATAK itself prefixes. The ~55 byte cost
     * only applies on the version-0 fallback path; anything bandwidth-sensitive goes out as
     * protobuf.
     */
    public static String toXml(CotEvent e) {
        return "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>" + toElement(e).asXML();
    }

    /**
     * Parses a bare {@code <detail>} fragment — the contents of protobuf's {@code xmlDetail}
     * field, which arrives without its enclosing tags — back into a {@code <detail>} element.
     * Uses the same hardened reader as full-datagram parsing: the fragment is unauthenticated
     * network input too.
     */
    static Element parseDetailFragment(String inner) throws CotParseException {
        String wrapped = "<detail>" + inner + "</detail>";
        try {
            byte[] b = wrapped.getBytes(StandardCharsets.UTF_8);
            return reader().read(new ByteArrayInputStream(b)).getRootElement().createCopy();
        } catch (Exception e) {
            throw new CotParseException("malformed xmlDetail fragment: " + e.getMessage(), e);
        }
    }

    // ── time ────────────────────────────────────────────────────────────────────

    /** Parses a CoT ISO-8601 timestamp; returns 0 for null/unparseable input. */
    public static long parseTime(String value) {
        if (value == null || value.isEmpty()) return 0L;
        try {
            return Instant.parse(value).toEpochMilli();
        } catch (DateTimeParseException e) {
            return 0L;
        }
    }

    public static String formatTime(long epochMillis) {
        return COT_TIME.format(Instant.ofEpochMilli(epochMillis));
    }

    // ── helpers ─────────────────────────────────────────────────────────────────

    /**
     * A SAX reader hardened against hostile input. Everything this class parses arrives unsigned
     * and unauthenticated from a shared radio segment, so DTD processing and external entity
     * resolution — the whole XXE and billion-laughs family — are switched off outright rather
     * than merely restricted.
     *
     * <p>Nesting depth is capped too ({@link DepthLimit}), and that one is not optional hygiene.
     * The SAX parse itself copes with any depth, but dom4j's {@code createCopy} — which
     * {@link #fromElement} calls on {@code <detail>} — recurses once per level. About 9,000 levels
     * fit in one 63 KB datagram and overflow a default thread stack; {@code StackOverflowError} is
     * not an {@code Exception}, so it went straight past every catch and permanently killed the
     * multicast receive thread in 0.3.2.</p>
     */
    private static SAXReader reader() throws SAXException {
        SAXReader reader = new SAXReader();
        reader.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        reader.setFeature("http://xml.org/sax/features/external-general-entities", false);
        reader.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        reader.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
        reader.setIncludeExternalDTDDeclarations(false);
        reader.setIncludeInternalDTDDeclarations(false);
        reader.setXMLFilter(new DepthLimit());
        return reader;
    }

    /**
     * Fails a parse as soon as an element opens deeper than {@link #MAX_ELEMENT_DEPTH}, before
     * dom4j has built anything deep enough to recurse on.
     *
     * <p>A SAX filter rather than the JDK's {@code jdk.xml.maxElementDepth} property, because that
     * property only exists on the JDK's built-in parser: whichever SAX implementation JAXP finds on
     * Openfire's classpath is the one that runs, and an unrecognised property is an error there,
     * not a no-op. A filter sits above the parser and holds for all of them. One instance per
     * reader, since it carries the depth of the document being read.</p>
     */
    private static final class DepthLimit extends XMLFilterImpl {
        private int depth;

        @Override
        public void startElement(String uri, String localName, String qName, Attributes atts)
            throws SAXException {
            if (++depth > MAX_ELEMENT_DEPTH) {
                throw new SAXException("CoT XML nested deeper than " + MAX_ELEMENT_DEPTH + " elements");
            }
            super.startElement(uri, localName, qName, atts);
        }

        @Override
        public void endElement(String uri, String localName, String qName) throws SAXException {
            depth--;
            super.endElement(uri, localName, qName);
        }
    }

    private static String attr(Element el, String name, String fallback) {
        String v = el.attributeValue(name);
        return v == null || v.isEmpty() ? fallback : v;
    }

    private static void addIfSet(Element el, String name, String value) {
        if (value != null && !value.isEmpty()) el.addAttribute(name, value);
    }

    private static double parseDouble(String value, double fallback) {
        if (value == null || value.isEmpty()) return fallback;
        try {
            return Double.parseDouble(value);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    /**
     * Renders a double the way CoT does: whole numbers without a trailing ".0" (ATAK writes
     * {@code hae="9999999"}, not {@code "9999999.0"}), everything else in plain decimal notation
     * — never scientific, which some CoT parsers reject.
     */
    static String formatDouble(double d) {
        if (d == Math.rint(d) && !Double.isInfinite(d) && Math.abs(d) < 1e15) {
            return Long.toString((long) d);
        }
        return new java.math.BigDecimal(d).round(new java.math.MathContext(12)).stripTrailingZeros().toPlainString();
    }
}
