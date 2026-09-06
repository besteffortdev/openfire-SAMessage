package com.igniterealtime.openfire.plugin.samessage.cot;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Minimal protobuf wire-format reader and writer — just the four wire types the TAK messages
 * actually use.
 *
 * <p>The alternative was pulling in protobuf-java, which Openfire deliberately keeps off its
 * classpath (its POM excludes {@code com.google.protobuf:protobuf-java} from the MySQL connector),
 * so it would have to be bundled in the plugin's {@code lib/} along with a protoc binary in the
 * build. The whole TAK schema is ten flat proto3 messages of strings, doubles and varints with no
 * repeated fields, no maps, no oneofs and no groups, so hand-decoding it costs less than carrying
 * that dependency — and keeps offline builds working.</p>
 *
 * <p>The reader is written defensively: every length and every field it reads comes from an
 * unauthenticated datagram off a shared radio segment, so a malformed or hostile packet must fail
 * as a {@link CotParseException} rather than an unchecked exception or a huge allocation.</p>
 */
final class ProtoWire {

    /** Wire type 0: varint — used for uint32/uint64/bool. */
    static final int WIRE_VARINT = 0;
    /** Wire type 1: fixed 64-bit little-endian — used for double. */
    static final int WIRE_FIXED64 = 1;
    /** Wire type 2: length-delimited — used for string and embedded messages. */
    static final int WIRE_LENGTH = 2;
    /** Wire type 5: fixed 32-bit little-endian. Not used by TAK, but must be skippable. */
    static final int WIRE_FIXED32 = 5;

    private ProtoWire() {
    }

    // ── reading ─────────────────────────────────────────────────────────────────

    /** A cursor over one length-delimited region of a buffer. */
    static final class Reader {
        private final byte[] buf;
        private int pos;
        private final int end;

        Reader(byte[] buf, int offset, int length) {
            this.buf = buf;
            this.pos = offset;
            this.end = offset + length;
        }

        boolean hasMore() {
            return pos < end;
        }

        int position() {
            return pos;
        }

        /**
         * Reads the next tag. Returns the field number; the wire type is left in
         * {@link #lastWireType()}. Callers loop on {@link #hasMore()}.
         */
        int readTag() throws CotParseException {
            long tag = readVarint();
            lastWireType = (int) (tag & 0x07);
            int field = (int) (tag >>> 3);
            if (field == 0) throw new CotParseException("protobuf: field number 0");
            return field;
        }

        private int lastWireType;

        int lastWireType() {
            return lastWireType;
        }

        long readVarint() throws CotParseException {
            long result = 0;
            for (int shift = 0; shift < 64; shift += 7) {
                if (pos >= end) throw new CotParseException("protobuf: truncated varint");
                byte b = buf[pos++];
                result |= (long) (b & 0x7F) << shift;
                if ((b & 0x80) == 0) return result;
            }
            throw new CotParseException("protobuf: varint longer than 10 bytes");
        }

        int readUInt32() throws CotParseException {
            return (int) readVarint();
        }

        double readDouble() throws CotParseException {
            if (end - pos < 8) throw new CotParseException("protobuf: truncated fixed64");
            long bits = 0;
            for (int i = 0; i < 8; i++) {
                bits |= ((long) (buf[pos + i] & 0xFF)) << (8 * i);
            }
            pos += 8;
            return Double.longBitsToDouble(bits);
        }

        /** Length prefix of a length-delimited field, validated against the remaining bytes. */
        int readLength() throws CotParseException {
            long len = readVarint();
            if (len < 0 || len > end - pos) {
                throw new CotParseException("protobuf: length " + len + " exceeds " + (end - pos) + " remaining");
            }
            return (int) len;
        }

        String readString() throws CotParseException {
            int len = readLength();
            String s = new String(buf, pos, len, StandardCharsets.UTF_8);
            pos += len;
            return s;
        }

        /** Returns a reader scoped to the next embedded message and advances past it. */
        Reader readMessage() throws CotParseException {
            int len = readLength();
            Reader sub = new Reader(buf, pos, len);
            pos += len;
            return sub;
        }

        /** Skips a field of the wire type just read, so unknown fields never break a decode. */
        void skipField() throws CotParseException {
            switch (lastWireType) {
                case WIRE_VARINT -> readVarint();
                case WIRE_FIXED64 -> {
                    if (end - pos < 8) throw new CotParseException("protobuf: truncated fixed64");
                    pos += 8;
                }
                // Read the length into a local first. "pos += readLength()" would be wrong:
                // Java evaluates the left operand of a compound assignment before the call, so
                // the length varint's own bytes get counted a second time and the cursor lands
                // mid-field. That misalignment then decodes garbage as plausible-looking tags
                // rather than failing outright.
                case WIRE_LENGTH -> {
                    int len = readLength();
                    pos += len;
                }
                case WIRE_FIXED32 -> {
                    if (end - pos < 4) throw new CotParseException("protobuf: truncated fixed32");
                    pos += 4;
                }
                // Wire types 3 and 4 are the deprecated proto2 group markers; TAK never emits
                // them and there is no way to know a group's length, so a decode cannot continue.
                default -> throw new CotParseException("protobuf: unsupported wire type " + lastWireType);
            }
        }
    }

    // ── writing ─────────────────────────────────────────────────────────────────

    /**
     * An append-only buffer. Proto3 omits fields holding their default value, and every
     * {@code write*} here enforces that — so an empty callsign or a zero battery level costs no
     * bytes on the wire, which is the whole point on a radio link.
     */
    static final class Writer {
        private final ByteArrayOutputStream out = new ByteArrayOutputStream(256);

        void writeString(int field, String value) {
            if (value == null || value.isEmpty()) return;
            byte[] utf8 = value.getBytes(StandardCharsets.UTF_8);
            writeTag(field, WIRE_LENGTH);
            writeVarint(utf8.length);
            out.write(utf8, 0, utf8.length);
        }

        void writeUInt32(int field, int value) {
            if (value == 0) return;
            writeTag(field, WIRE_VARINT);
            writeVarint(Integer.toUnsignedLong(value));
        }

        void writeUInt64(int field, long value) {
            if (value == 0) return;
            writeTag(field, WIRE_VARINT);
            writeVarint(value);
        }

        void writeDouble(int field, double value) {
            if (value == 0d) return;
            writeTag(field, WIRE_FIXED64);
            long bits = Double.doubleToRawLongBits(value);
            for (int i = 0; i < 8; i++) {
                out.write((int) ((bits >>> (8 * i)) & 0xFF));
            }
        }

        /** Writes an embedded message, omitting it entirely when it encoded to nothing. */
        void writeMessage(int field, Writer message) {
            byte[] body = message.toByteArray();
            if (body.length == 0) return;
            writeTag(field, WIRE_LENGTH);
            writeVarint(body.length);
            out.write(body, 0, body.length);
        }

        boolean isEmpty() {
            return out.size() == 0;
        }

        byte[] toByteArray() {
            return out.toByteArray();
        }

        private void writeTag(int field, int wireType) {
            writeVarint(((long) field << 3) | wireType);
        }

        private void writeVarint(long value) {
            while ((value & ~0x7FL) != 0) {
                out.write((int) ((value & 0x7F) | 0x80));
                value >>>= 7;
            }
            out.write((int) value);
        }
    }

    /** Encodes an unsigned value as a standalone varint — used by the frame header. */
    static byte[] varint(long value) {
        Writer w = new Writer();
        w.writeVarint(value);
        return w.toByteArray();
    }
}
