package com.igniterealtime.openfire.plugin.samessage.cot;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Framing of CoT arriving over a TCP connection — the transport an ATAK client uses to answer a
 * one-to-one message.
 *
 * <p>Everything here parses bytes written by someone else on a shared segment, and the failure modes
 * are not exceptions. A frame boundary read one byte short desynchronises the stream so every
 * subsequent message is garbage; a length varint taken at face value is an allocation of whatever
 * size a peer asks for; an XML document terminated on the wrong tag silently truncates a message.
 * So each case below is written to fail if the boundary moves, not merely if parsing throws.</p>
 */
class TakStreamFrameTest {

    private static byte[] xmlChat(String text) {
        GeoChatMessage message = new GeoChatMessage();
        message.senderUid = "OPENFIRE.a1b2c3d4e5f6";
        message.senderCallsign = "someone";
        message.chatroom = "BLAZER";
        message.chatroomId = "S-1-5-21-500";
        message.text = text;
        message.time = System.currentTimeMillis();
        return TakFrame.encodeXml(message.toCotEvent(null));
    }

    /** The stream layout: 0xbf, a length varint, then exactly that many bytes of TakMessage. */
    private static byte[] streamFramed(String text) {
        GeoChatMessage message = new GeoChatMessage();
        message.senderUid = "OPENFIRE.a1b2c3d4e5f6";
        message.senderCallsign = "someone";
        message.chatroom = "BLAZER";
        message.chatroomId = "S-1-5-21-500";
        message.text = text;
        message.time = System.currentTimeMillis();

        byte[] payload = TakProtobuf.encode(TakMessage.of(message.toCotEvent(null)));
        byte[] length = ProtoWire.varint(payload.length);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(TakFrame.MAGIC);
        out.writeBytes(length);
        out.writeBytes(payload);
        return out.toByteArray();
    }

    /** The mesh layout — what an ATAK client actually sends when it answers a private message. */
    private static byte[] meshFramed(String text) {
        GeoChatMessage message = new GeoChatMessage();
        message.senderUid = "ANDROID-cafebabe";
        message.senderCallsign = "BLAZER";
        message.chatroom = "demo-user";
        message.chatroomId = "S-1-5-21-500";
        message.text = text;
        message.time = System.currentTimeMillis();
        return TakFrame.encodeMesh(TakMessage.of(message.toCotEvent(null)));
    }

    private static InputStream stream(byte[]... chunks) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] chunk : chunks) out.writeBytes(chunk);
        return new ByteArrayInputStream(out.toByteArray());
    }

    private static String textOf(TakFrame.Decoded frame) {
        return GeoChatMessage.parse(frame.event()).text;
    }

    @Nested
    @DisplayName("reading one frame")
    class SingleFrame {

        @Test
        @DisplayName("a protobuf frame is decoded")
        void protobuf() throws Exception {
            TakFrame.Decoded frame = TakFrame.readStream(stream(streamFramed("on my way")));
            assertNotNull(frame);
            assertEquals(TakFrame.VERSION_PROTOBUF, frame.version());
            assertEquals("on my way", textOf(frame));
        }

        @Test
        @DisplayName("a bare XML document is decoded")
        void xml() throws Exception {
            TakFrame.Decoded frame = TakFrame.readStream(stream(xmlChat("on my way")));
            assertNotNull(frame);
            assertEquals(TakFrame.VERSION_XML, frame.version());
            assertEquals("on my way", textOf(frame));
        }

        @Test
        @DisplayName("a mesh frame sent down a socket is decoded")
        void meshOverTcp() throws Exception {
            // The case that broke one-to-one replies in 0.2.2. WinTAK answers a private message by
            // opening a TCP connection and writing the same bytes it would have broadcast — mesh
            // framing, 0xbf <version> 0xbf <payload> — not the stream layout a TAK server uses.
            // Read as a stream frame, the version byte 0x01 is taken for a length of one, and the
            // decoder is handed a single 0xbf: "protobuf: truncated varint", which is exactly what
            // the live server logged for every reply an operator sent.
            TakFrame.Decoded frame = TakFrame.readStream(stream(meshFramed("reply from the field")));
            assertNotNull(frame);
            assertEquals(TakFrame.VERSION_PROTOBUF, frame.version());
            assertEquals("reply from the field", textOf(frame));
        }

        @Test
        @DisplayName("a mesh frame is told from a stream frame by the byte after the varint")
        void meshAndStreamAreNotConfused() throws Exception {
            // Both layouts open with 0xbf and a varint, so the discriminator is the *next* byte.
            // Getting this backwards silently swaps a version for a length, which is the whole bug.
            assertEquals("m", textOf(TakFrame.readStream(stream(meshFramed("m")))));
            assertEquals("s", textOf(TakFrame.readStream(stream(streamFramed("s")))));
        }

        @Test
        @DisplayName("a closed connection reads as end of stream, not as an error")
        void cleanEof() throws Exception {
            // The ordinary way a conversation ends. Treating it as a fault would log a warning
            // every time an operator's client disconnects.
            assertNull(TakFrame.readStream(new ByteArrayInputStream(new byte[0])));
        }
    }

    @Nested
    @DisplayName("frame boundaries")
    class Boundaries {

        @Test
        @DisplayName("two protobuf frames back to back read as two messages")
        void twoProtobufFrames() throws Exception {
            // The negative half: if the length varint were ignored and the reader consumed to the
            // end, the second message would never be seen. ATAK sends several messages down one
            // connection, so this is the ordinary case rather than an edge one.
            InputStream in = stream(streamFramed("first"), streamFramed("second"));

            assertEquals("first", textOf(TakFrame.readStream(in)));
            assertEquals("second", textOf(TakFrame.readStream(in)));
            assertNull(TakFrame.readStream(in));
        }

        @Test
        @DisplayName("two XML documents back to back read as two messages")
        void twoXmlDocuments() throws Exception {
            // XML has no length, so the closing tag is the only boundary there is. Reading one byte
            // too far here would corrupt every following message on the connection.
            InputStream in = stream(xmlChat("first"), xmlChat("second"));

            assertEquals("first", textOf(TakFrame.readStream(in)));
            assertEquals("second", textOf(TakFrame.readStream(in)));
            assertNull(TakFrame.readStream(in));
        }

        @Test
        @DisplayName("a protobuf frame followed by an XML one still reads correctly")
        void mixedFormats() throws Exception {
            // Format is decided per frame by its first byte, not once per connection.
            InputStream in = stream(streamFramed("binary"), xmlChat("text"));

            assertEquals("binary", textOf(TakFrame.readStream(in)));
            assertEquals("text", textOf(TakFrame.readStream(in)));
        }
    }

    @Nested
    @DisplayName("refusing malformed input")
    class Malformed {

        @Test
        @DisplayName("a frame cut short is an error, not a partial message")
        void truncatedPayload() {
            byte[] whole = streamFramed("on my way");
            byte[] cut = new byte[whole.length - 5];
            System.arraycopy(whole, 0, cut, 0, cut.length);

            assertThrows(CotParseException.class, () -> TakFrame.readStream(stream(cut)));
        }

        @Test
        @DisplayName("an absurd declared length is refused before anything is allocated")
        void oversizeLength() {
            // A length varint is entirely attacker-controlled. Without a bound this is a
            // request to allocate two gigabytes on behalf of anyone on the segment.
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            out.write(TakFrame.MAGIC);
            out.writeBytes(ProtoWire.varint(Integer.MAX_VALUE));
            out.writeBytes(new byte[] {1, 2, 3});

            assertThrows(CotParseException.class,
                () -> TakFrame.readStream(new ByteArrayInputStream(out.toByteArray())));
        }

        @Test
        @DisplayName("a zero length is refused rather than looping")
        void zeroLength() {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            out.write(TakFrame.MAGIC);
            out.writeBytes(ProtoWire.varint(0));

            assertThrows(CotParseException.class,
                () -> TakFrame.readStream(new ByteArrayInputStream(out.toByteArray())));
        }

        @Test
        @DisplayName("an XML document that never closes ends rather than being read forever")
        void unterminatedXml() {
            byte[] partial = "<event version=\"2.0\" uid=\"x\" type=\"b-t-f\"><detail>".getBytes();
            assertThrows(CotParseException.class, () -> TakFrame.readStream(stream(partial)));
        }

        @Test
        @DisplayName("a mesh frame in a protocol version we do not speak is refused")
        void unsupportedMeshVersion() {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            out.write(TakFrame.MAGIC);
            out.writeBytes(ProtoWire.varint(7));
            out.write(TakFrame.MAGIC);
            out.writeBytes(new byte[] {1, 2, 3});

            assertThrows(CotParseException.class,
                () -> TakFrame.readStream(new ByteArrayInputStream(out.toByteArray())));
        }

        @Test
        @DisplayName("a mesh header with nothing after it is refused")
        void emptyMeshPayload() {
            // Distinct from a clean EOF: the peer announced a frame and then hung up mid-header.
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            out.write(TakFrame.MAGIC);
            out.writeBytes(ProtoWire.varint(1));
            out.write(TakFrame.MAGIC);

            assertThrows(CotParseException.class,
                () -> TakFrame.readStream(new ByteArrayInputStream(out.toByteArray())));
        }

        @Test
        @DisplayName("a length varint that never terminates is refused")
        void runawayVarint() {
            byte[] runaway = new byte[16];
            runaway[0] = (byte) TakFrame.MAGIC;
            for (int i = 1; i < runaway.length; i++) runaway[i] = (byte) 0xFF;   // continuation bit set

            assertThrows(CotParseException.class, () -> TakFrame.readStream(stream(runaway)));
        }
    }
}
