package com.igniterealtime.openfire.plugin.samessage.cot;

import org.dom4j.Document;
import org.dom4j.DocumentException;
import org.dom4j.DocumentHelper;
import org.dom4j.Element;
import org.dom4j.io.SAXReader;
import org.xml.sax.Attributes;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.AttributesImpl;
import org.xml.sax.helpers.XMLFilterImpl;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.math.MathContext;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Arrays;

/**
 * Codec for TAK protocol version 0: Cursor-on-Target as plain XML, one {@code <event>} per datagram.
 * Its hardened reader also parses protobuf's {@code xmlDetail} fragments.
 */
public final class CotXml {

    /** Output is always milliseconds; input accepts any number of fractional digits, as ATAK varies. */
    private static final DateTimeFormatter COT_TIME =
        DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

    /** Deepest element nesting accepted, counting {@code <event>}; real CoT is a handful of levels. */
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
        } catch (SAXException | DocumentException | RuntimeException e) {
            // RuntimeException too: dom4j may report a malformed document unchecked, and hostile input
            // must leave here as a CotParseException, never reach the receive loop as anything else.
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
            // Detached, because dom4j refuses to adopt a node that still has a parent.
            e.detail = detail.createCopy();
        }
        return e;
    }

    /** Serialises to an {@code <event>} element, attributes in the order ATAK writes them. */
    public static Element toElement(CotEvent e) {
        Element event = DocumentHelper.createElement("event");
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

    /** Serialises to an XML string with the declaration ATAK itself prefixes. */
    public static String toXml(CotEvent e) {
        return "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>" + toElement(e).asXML();
    }

    /** Parses a protobuf {@code xmlDetail} fragment, which arrives without its {@code <detail>} tags. */
    static Element parseDetailFragment(String inner) throws CotParseException {
        String wrapped = "<detail>" + inner + "</detail>";
        try {
            byte[] b = wrapped.getBytes(StandardCharsets.UTF_8);
            return reader().read(new ByteArrayInputStream(b)).getRootElement().createCopy();
        } catch (SAXException | DocumentException | RuntimeException e) {
            throw new CotParseException("malformed xmlDetail fragment: " + e.getMessage(), e);
        }
    }

    /** Parses a CoT ISO-8601 timestamp; returns 0 for null/unparseable input. */
    public static long parseTime(String value) {
        if (value == null || value.isEmpty()) return 0L;
        try {
            return Instant.parse(value).toEpochMilli();
        } catch (DateTimeParseException unparseable) {
            return 0L;
        }
    }

    public static String formatTime(long epochMillis) {
        return COT_TIME.format(Instant.ofEpochMilli(epochMillis));
    }

    /**
     * A SAX reader for unauthenticated input: DTDs and external entities are refused outright (XXE,
     * billion laughs), and nesting is capped, since dom4j's {@code createCopy} recurses per level.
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
     * Fails a parse once an element opens deeper than {@link #MAX_ELEMENT_DEPTH}. A filter rather
     * than a parser property, because it works whichever SAX implementation Openfire supplies. It also
     * replaces the control characters a document declaring XML 1.1 may contain ({@link XmlText}).
     */
    private static final class DepthLimit extends XMLFilterImpl {
        private int depth;

        @Override
        public void startElement(String uri, String localName, String qName, Attributes atts)
            throws SAXException {
            if (++depth > MAX_ELEMENT_DEPTH) {
                throw new SAXException("CoT XML nested deeper than " + MAX_ELEMENT_DEPTH + " elements");
            }
            super.startElement(uri, localName, qName, clean(atts));
        }

        @Override
        public void characters(char[] ch, int start, int length) throws SAXException {
            char[] text = ch;
            int from = start;
            for (int i = 0; i < length; i++) {
                if (XmlText.allowedInRun(text[from + i])) continue;
                if (text == ch) {
                    // The parser's buffer is not ours to change.
                    text = Arrays.copyOfRange(ch, start, start + length);
                    from = 0;
                }
                text[from + i] = '\uFFFD';
            }
            super.characters(text, from, length);
        }

        private static Attributes clean(Attributes atts) {
            AttributesImpl cleaned = null;
            for (int i = 0; i < atts.getLength(); i++) {
                String value = atts.getValue(i);
                String safe = XmlText.clean(value);
                if (safe.equals(value)) continue;
                if (cleaned == null) cleaned = new AttributesImpl(atts);
                cleaned.setValue(i, safe);
            }
            return cleaned == null ? atts : cleaned;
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
        } catch (NumberFormatException notANumber) {
            return fallback;
        }
    }

    /** Renders a double the way CoT does: no trailing ".0" on whole numbers, never scientific notation. */
    static String formatDouble(double d) {
        if (d == Math.rint(d) && !Double.isInfinite(d) && Math.abs(d) < 1e15) {
            return Long.toString((long) d);
        }
        return new BigDecimal(d).round(new MathContext(12)).stripTrailingZeros().toPlainString();
    }
}
