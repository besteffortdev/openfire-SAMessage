package com.igniterealtime.openfire.plugin.samessage.cot;

/**
 * The framing layer that tells the three TAK wire formats apart and wraps outbound payloads.
 *
 * <table border="1">
 *   <caption>Frame layouts</caption>
 *   <tr><th>Format</th><th>Layout</th><th>Transport</th></tr>
 *   <tr><td>Version 0</td><td>bare CoT XML, no header</td><td>anywhere</td></tr>
 *   <tr><td>Version 1 mesh</td><td>{@code 0xbf <version varint> 0xbf <TakMessage>}</td><td>UDP datagram, and TCP peer-to-peer</td></tr>
 *   <tr><td>Version 1 stream</td><td>{@code 0xbf <length varint> <TakMessage>}</td><td>TCP to a TAK server</td></tr>
 * </table>
 *
 * <p>Detection is by first byte: {@code 0xbf} means a TAK frame, anything else (in practice
 * {@code '<'}) means XML. That single byte is the whole discriminator the protocol gives you, and
 * it works because {@code 0xbf} is not valid UTF-8 as a leading byte, so a well-formed XML
 * document can never start with it. Mesh and stream then differ only in what follows the varint,
 * so telling them apart means reading it and looking one byte further.</p>
 *
 * <p>Transport does not decide layout. Mesh framing is what this plugin produces, and it is also
 * what an ATAK client sends when it opens a TCP connection to answer a private message — the same
 * bytes it would have broadcast, down a socket. Assuming TCP implied the stream layout is what
 * made every such reply undecodable in 0.2.2.</p>
 */
public final class TakFrame {

    /** Sentinel byte at both ends of a mesh frame header. */
    public static final int MAGIC = 0xbf;

    /** Plain XML CoT. */
    public static final int VERSION_XML = 0;
    /** Protobuf {@code TakMessage}. */
    public static final int VERSION_PROTOBUF = 1;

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

        // 0xbf <varint> ... — the varint is a protocol version if another 0xbf follows it (mesh),
        // otherwise a payload length (stream). Reading the varint first is what disambiguates.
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

        // Stream framing on a datagram transport means someone pointed a TCP-mode client at the
        // multicast group. Say so explicitly rather than letting it fail as a protobuf error.
        throw new CotParseException(
            "TAK stream frame (length " + value + ") received on a datagram transport; expected mesh framing");
    }

    public static Decoded decode(byte[] data) throws CotParseException {
        return decode(data, 0, data.length);
    }

    /**
     * Wraps a {@code TakMessage} in a version-1 mesh frame — the compact format, and what ATAK
     * sends by default in Mesh SA mode.
     */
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

    /**
     * Serialises an event in the version-0 format: bare XML with no frame header. Used when a peer
     * on the segment cannot decode protobuf, which forces the whole group down to XML.
     */
    public static byte[] encodeXml(CotEvent event) {
        return CotXml.toBytes(event);
    }

    /** Encodes at the given protocol version, choosing the framing that goes with it. */
    public static byte[] encode(int version, TakMessage message) {
        if (version == VERSION_XML) {
            if (message.event == null) {
                // A standalone TakControl has no XML representation worth sending: version 0 peers
                // by definition cannot use it, and the t-x-takp-v event form is a TAK *server*
                // handshake, not something a mesh participant broadcasts.
                return new byte[0];
            }
            return encodeXml(message.event);
        }
        return encodeMesh(message);
    }

    // ── stream framing ──────────────────────────────────────────────────────────

    /**
     * Largest single frame accepted off a stream. A length varint is attacker-controlled on a
     * shared segment, so it is bounded before a byte is allocated; the same cap ends an XML
     * document that never closes.
     */
    private static final int MAX_STREAM_FRAME = 1 << 20;

    /** The tag that ends a CoT XML document, so a stream can be split without a parser. */
    private static final byte[] XML_TERMINATOR = "</event>".getBytes(java.nio.charset.StandardCharsets.US_ASCII);

    /**
     * Reads one frame from a connected stream, in whichever of the three formats a peer uses.
     *
     * <p>Separate from {@link #decode} because a stream has no message boundaries, and because all
     * three layouts genuinely turn up on one. A TAK <em>server</em> connection carries the stream
     * layout, where the length varint is the boundary. An ATAK client answering a one-to-one
     * message carries the <em>mesh</em> layout instead — the same bytes it would have broadcast,
     * sent down a socket — which has no length at all. XML has no length either, so the document is
     * read up to its closing tag; sound for CoT specifically, since {@code <event>} is the root
     * element and cannot nest.</p>
     *
     * <p>Mesh and stream are told apart exactly as {@link #decode} does it: read the varint, then
     * look at the next byte. A second {@code 0xbf} means the varint was a protocol version and the
     * payload follows; anything else means it was a length. That peek is why this needs a stream
     * supporting {@code mark}.</p>
     *
     * @param in a stream whose {@code markSupported()} is true
     * @return the decoded frame, or null at a clean end of stream
     * @throws CotParseException if the frame is malformed or exceeds {@link #MAX_STREAM_FRAME}
     */
    public static Decoded readStream(java.io.InputStream in) throws java.io.IOException, CotParseException {
        if (!in.markSupported()) {
            // Wrapping here instead would silently strip buffered bytes off the caller's stream
            // between calls, losing whole messages. Better to refuse than to lose mail.
            throw new IllegalArgumentException("readStream needs a mark-supporting stream; wrap it in a BufferedInputStream");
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
     * Reads the payload of a mesh frame that arrived on a stream, which runs to end of stream.
     *
     * <p>Mesh framing carries no length — on its own transport the datagram boundary supplies one.
     * Over TCP the close is the only boundary there is, and an ATAK client delivering a reply does
     * exactly that: it opens a connection, writes one event, and closes. So a peer that instead
     * held the connection open would not be read until it hung up.</p>
     */
    private static byte[] readMeshPayload(java.io.InputStream in)
        throws java.io.IOException, CotParseException {

        java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream(1024);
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
    private static CotEvent readXmlDocument(java.io.InputStream in, int firstByte)
        throws java.io.IOException, CotParseException {

        java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream(1024);
        buffer.write(firstByte);

        int matched = 0;
        while (matched < XML_TERMINATOR.length) {
            int b = in.read();
            if (b < 0) throw new CotParseException("stream ended inside a CoT XML document");
            buffer.write(b);
            if (buffer.size() > MAX_STREAM_FRAME) {
                throw new CotParseException("CoT XML document exceeded " + MAX_STREAM_FRAME + " bytes");
            }
            // Restart on mismatch rather than tracking partial overlaps: the terminator has no
            // repeated prefix, so a naive reset cannot miss an occurrence.
            matched = b == XML_TERMINATOR[matched] ? matched + 1 : (b == XML_TERMINATOR[0] ? 1 : 0);
        }

        byte[] document = buffer.toByteArray();
        return CotXml.parse(document, 0, document.length);
    }

    /** Reads a base-128 varint a byte at a time, which is all a stream permits. */
    private static long readVarint(java.io.InputStream in) throws java.io.IOException, CotParseException {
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
