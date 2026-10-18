package com.igniterealtime.openfire.plugin.samessage.cot;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * Tells the TAK wire formats apart and frames outbound payloads: bare XML (version 0), mesh framing
 * {@code 0xbf <version> 0xbf <TakMessage>} and stream framing {@code 0xbf <length> <TakMessage>}. XML
 * can never start with {@code 0xbf}; the byte after the varint tells mesh from stream.
 */
public final class TakFrame {

    /** Sentinel byte at both ends of a mesh frame header. */
    public static final int MAGIC = 0xbf;

    /** Plain XML CoT. */
    public static final int VERSION_XML = 0;
    /** Protobuf {@code TakMessage}. */
    public static final int VERSION_PROTOBUF = 1;

    /** Largest frame accepted off a stream, checked before allocating; it also ends an unclosed XML document. */
    private static final int MAX_STREAM_FRAME = 1 << 20;

    /** The tag that ends a CoT XML document, so a stream can be split without a parser. */
    private static final byte[] XML_TERMINATOR = "</event>".getBytes(StandardCharsets.US_ASCII);

    private TakFrame() {
    }

    /** What a received datagram turned out to be. */
    public record Decoded(int version, TakMessage message) {

        public CotEvent event() {
            return message == null ? null : message.event;
        }

        public TakControl control() {
            return message == null ? null : message.control;
        }
    }

    /**
     * Decodes one received datagram, detecting its format automatically.
     *
     * @throws CotParseException if the payload is not decodable in any known format
     */
    public static Decoded decode(byte[] data, int offset, int length) throws CotParseException {
        if (length <= 0) throw new CotParseException("empty datagram");

        if ((data[offset] & 0xFF) != MAGIC) {
            return new Decoded(VERSION_XML, TakMessage.of(CotXml.parse(data, offset, length)));
        }

        // The varint is a version if another 0xbf follows it (mesh framing), otherwise a length (stream).
        ProtoWire.Reader header = new ProtoWire.Reader(data, offset + 1, length - 1);
        long value = header.readVarint();
        int afterVarint = header.position();

        boolean mesh = afterVarint < offset + length && (data[afterVarint] & 0xFF) == MAGIC;
        if (mesh) {
            int payloadStart = afterVarint + 1;
            int payloadLength = offset + length - payloadStart;
            if (value != VERSION_PROTOBUF) {
                throw new CotParseException("unsupported TAK mesh protocol version " + value);
            }
            if (payloadLength <= 0) throw new CotParseException("TAK mesh frame has no payload");
            return new Decoded(VERSION_PROTOBUF, TakProtobuf.decode(data, payloadStart, payloadLength));
        }

        // Stream framing on a datagram means a client in TCP mode was pointed at the group; say so plainly.
        throw new CotParseException(
            "TAK stream frame (length " + value + ") received on a datagram transport; expected mesh framing");
    }

    public static Decoded decode(byte[] data) throws CotParseException {
        return decode(data, 0, data.length);
    }

    /** Wraps a {@code TakMessage} in a version-1 mesh frame, the compact format ATAK sends by default. */
    public static byte[] encodeMesh(TakMessage message) {
        byte[] payload = TakProtobuf.encode(message);
        byte[] version = ProtoWire.varint(VERSION_PROTOBUF);
        byte[] out = new byte[2 + version.length + payload.length];
        int i = 0;
        out[i++] = (byte) MAGIC;
        System.arraycopy(version, 0, out, i, version.length);
        i += version.length;
        out[i++] = (byte) MAGIC;
        System.arraycopy(payload, 0, out, i, payload.length);
        return out;
    }

    /** Serialises an event as bare XML (version 0), for a segment with a peer that cannot decode protobuf. */
    public static byte[] encodeXml(CotEvent event) {
        return CotXml.toBytes(event);
    }

    /** Encodes at the given protocol version, choosing the framing that goes with it. */
    public static byte[] encode(int version, TakMessage message) {
        if (version == VERSION_XML) {
            if (message.event == null) {
                // A standalone TakControl has no XML form worth sending: version-0 peers cannot use it.
                return new byte[0];
            }
            return encodeXml(message.event);
        }
        return encodeMesh(message);
    }

    /**
     * Reads one frame from a stream, in any of the three formats. A TAK server sends stream framing;
     * an ATAK client replying to a private message sends mesh framing, which runs to end of stream.
     *
     * @param in a stream whose {@code markSupported()} is true
     * @return the decoded frame, or null at a clean end of stream
     * @throws CotParseException if the frame is malformed or exceeds {@link #MAX_STREAM_FRAME}
     */
    public static Decoded readStream(InputStream in) throws IOException, CotParseException {
        if (!in.markSupported()) {
            // Wrapping it here would lose whatever the wrapper buffered between calls.
            throw new IllegalArgumentException(
                "readStream needs a mark-supporting stream; wrap it in a BufferedInputStream");
        }

        int first = in.read();
        if (first < 0) return null;

        if (first != MAGIC) {
            return new Decoded(VERSION_XML, TakMessage.of(readXmlDocument(in, first)));
        }

        long value = readVarint(in);

        in.mark(1);
        int next = in.read();
        if (next == MAGIC) {
            if (value != VERSION_PROTOBUF) {
                throw new CotParseException("unsupported TAK mesh protocol version " + value);
            }
            byte[] payload = readMeshPayload(in);
            return new Decoded(VERSION_PROTOBUF, TakProtobuf.decode(payload, 0, payload.length));
        }
        if (next >= 0) in.reset();      // not mesh after all: that byte is payload

        long length = value;
        if (length <= 0 || length > MAX_STREAM_FRAME) {
            throw new CotParseException("TAK stream frame declares an unusable length of " + length);
        }
        byte[] payload = in.readNBytes((int) length);
        if (payload.length != length) {
            throw new CotParseException("TAK stream frame truncated: wanted " + length
                + " bytes, got " + payload.length);
        }
        return new Decoded(VERSION_PROTOBUF, TakProtobuf.decode(payload, 0, payload.length));
    }

    /**
     * Reads a mesh frame's payload off a stream. Mesh framing has no length, so it runs to end of
     * stream: an ATAK client opens a connection, writes one event and closes it.
     */
    private static byte[] readMeshPayload(InputStream in) throws IOException, CotParseException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(1024);
        byte[] chunk = new byte[4096];
        int read;
        while ((read = in.read(chunk)) > 0) {
            buffer.write(chunk, 0, read);
            if (buffer.size() > MAX_STREAM_FRAME) {
                throw new CotParseException("TAK mesh frame on a stream exceeded "
                    + MAX_STREAM_FRAME + " bytes");
            }
        }
        if (buffer.size() == 0) throw new CotParseException("TAK mesh frame on a stream has no payload");
        return buffer.toByteArray();
    }

    /** Accumulates bytes up to and including the closing {@code </event>} tag, then parses. */
    private static CotEvent readXmlDocument(InputStream in, int firstByte) throws IOException, CotParseException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(1024);
        buffer.write(firstByte);

        int matched = 0;
        while (matched < XML_TERMINATOR.length) {
            int b = in.read();
            if (b < 0) throw new CotParseException("stream ended inside a CoT XML document");
            buffer.write(b);
            if (buffer.size() > MAX_STREAM_FRAME) {
                throw new CotParseException("CoT XML document exceeded " + MAX_STREAM_FRAME + " bytes");
            }
            // A plain restart cannot miss a match, because "</event>" has no repeated prefix.
            matched = b == XML_TERMINATOR[matched] ? matched + 1 : (b == XML_TERMINATOR[0] ? 1 : 0);
        }

        byte[] document = buffer.toByteArray();
        return CotXml.parse(document, 0, document.length);
    }

    /** Reads a base-128 varint a byte at a time, which is all a stream permits. */
    private static long readVarint(InputStream in) throws IOException, CotParseException {
        long value = 0;
        for (int shift = 0; shift < 64; shift += 7) {
            int b = in.read();
            if (b < 0) throw new CotParseException("stream ended inside a length varint");
            value |= (long) (b & 0x7F) << shift;
            if ((b & 0x80) == 0) return value;
        }
        throw new CotParseException("length varint is longer than 64 bits");
    }
}
