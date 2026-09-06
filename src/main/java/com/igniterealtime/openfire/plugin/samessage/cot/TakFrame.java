package com.igniterealtime.openfire.plugin.samessage.cot;

/**
 * The framing layer that tells the three TAK wire formats apart and wraps outbound payloads.
 *
 * <table border="1">
 *   <caption>Frame layouts</caption>
 *   <tr><th>Format</th><th>Layout</th><th>Transport</th></tr>
 *   <tr><td>Version 0</td><td>bare CoT XML, no header</td><td>anywhere</td></tr>
 *   <tr><td>Version 1 mesh</td><td>{@code 0xbf <version varint> 0xbf <TakMessage>}</td><td>UDP datagram</td></tr>
 *   <tr><td>Version 1 stream</td><td>{@code 0xbf <length varint> <TakMessage>}</td><td>TCP to a TAK server</td></tr>
 * </table>
 *
 * <p>Detection is by first byte: {@code 0xbf} means a TAK frame, anything else (in practice
 * {@code '<'}) means XML. That single byte is the whole discriminator the protocol gives you, and
 * it works because {@code 0xbf} is not valid UTF-8 as a leading byte, so a well-formed XML
 * document can never start with it.</p>
 *
 * <p>Only the mesh layout is produced here — this plugin sits on a multicast segment, not a TCP
 * server connection — but the stream layout is still recognised so a misconfigured peer produces
 * a clear diagnostic instead of a parse error.</p>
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
}
