package com.igniterealtime.openfire.plugin.samessage.cot;

import org.dom4j.Element;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The CoT codecs against verbatim captures from ATAK, WinTAK and iTAK, quirks included: two-digit
 * fractional seconds, machine-SID UIDs, nested {@code <hierarchy>} blocks, {@code hae="9999999"}.
 */
class CotCodecTest {

    /** iTAK broadcast to "All Chat Rooms" (meshtastic/TAKPacket-SDK). */
    private static final String BROADCAST_CHAT = """
        <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
        <event version="2.0" uid="GeoChat.23131970-4D02-4092-A30A-8A49EBD04AA0.All Chat Rooms.08C6FA28"\
         type="b-t-f" how="h-g-i-g-o" time="2026-04-10T13:41:23.000Z" start="2026-04-10T13:41:23.000Z"\
         stale="2026-04-11T13:41:23.000Z">
          <point lat="38.8895" lon="-77.0353" hae="9999999" ce="9999999" le="9999999"/>
          <detail>
            <__chat parent="RootContactGroup" groupOwner="false" messageId="08C6FA28"
                    chatroom="All Chat Rooms" id="All Chat Rooms" senderCallsign="iPad">
              <chatgrp uid0="23131970-4D02-4092-A30A-8A49EBD04AA0" uid1="All Chat Rooms"/>
            </__chat>
            <link uid="23131970-4D02-4092-A30A-8A49EBD04AA0" type="a-f-G-E-V-C" relation="p-p"/>
            <remarks source="BAO.F.ATAK.23131970-4D02-4092-A30A-8A49EBD04AA0" to="All Chat Rooms"
                     time="2026-04-10T13:41:23.000Z">Test</remarks>
          </detail>
        </event>
        """;

    /** WinTAK team chat to "Red", with a hierarchy block and a marti destination (FreeTAKServer #336). */
    private static final String TEAM_CHAT = """
        <event version="2.0" uid="GeoChat.S-1-5-21-2151449903-2689254037-3848131860-1001.Red.7043930b-f045-44a4-9ec8-d950ded9dcb7"\
         type="b-t-f" time="2022-05-16T13:24:59.71Z" start="2022-05-16T13:24:59.71Z"\
         stale="2022-05-17T13:24:59.71Z" how="h-g-i-g-o">
          <point lat="0" lon="0" hae="9999999" ce="9999999" le="9999999" />
          <detail>
            <__chat id="Red" chatroom="Red" senderCallsign="Wintak" groupOwner="false">
              <chatgrp id="Red" uid0="S-1-5-21-2151449903-2689254037-3848131860-1001" uid1="user1" uid2="user2" />
              <hierarchy>
                <group uid="TeamGroups" name="Teams">
                  <group uid="Red" name="Red">
                    <contact uid="S-1-5-21-2151449903-2689254037-3848131860-1001" name="Wintak" />
                  </group>
                </group>
              </hierarchy>
            </__chat>
            <link uid="S-1-5-21-2151449903-2689254037-3848131860-1001" type="a-f-G-U-C-I" relation="p-p" />
            <remarks source="BAO.F.WinTAK.S-1-5-21-2151449903-2689254037-3848131860-1001"\
             sourceID="S-1-5-21-2151449903-2689254037-3848131860-1001" to="Red"\
             time="2022-05-16T13:24:59.71Z">Test message from wintak in team </remarks>
            <marti>
              <dest callsign="user2" />
            </marti>
          </detail>
        </event>
        """;

    /** ATAK position report carrying every typed detail child protobuf models. */
    private static final String POSITION_REPORT = """
        <event version="2.0" uid="ANDROID-0000000000000002" type="a-f-G-U-C" how="h-e"\
         time="2026-03-15T15:30:00.000Z" start="2026-03-15T15:30:00.000Z" stale="2026-03-15T15:30:45.000Z">
          <point lat="12.0" lon="91.0" hae="-29.667" ce="32.2" le="9999999"/>
          <detail>
            <contact endpoint="*:-1:stcp" callsign="TESTNODE-01"/>
            <__group role="Team Member" name="Cyan"/>
            <status battery="88"/>
            <track course="142.75" speed="1.2"/>
            <takv device="Pixel 6" platform="ATAK-CIV" os="33" version="4.10.0"/>
            <precisionlocation geopointsrc="GPS" altsrc="GPS"/>
            <uid Droid="TESTNODE-01"/>
          </detail>
        </event>
        """;

    @Nested
    @DisplayName("XML (protocol version 0)")
    class Xml {

        @Test
        @DisplayName("parses a broadcast GeoChat event")
        void parsesBroadcastChat() throws Exception {
            CotEvent e = CotXml.parse(BROADCAST_CHAT);

            assertEquals("b-t-f", e.type);
            assertTrue(e.isChat());
            assertFalse(e.isChatReceipt());
            assertEquals("h-g-i-g-o", e.how);
            assertEquals(38.8895, e.lat, 1e-9);
            assertEquals(-77.0353, e.lon, 1e-9);
            assertEquals(CotEvent.UNKNOWN, e.hae, 1e-9);
            assertNotNull(e.detail);
            assertEquals("iPad", e.detailChild("__chat").attributeValue("senderCallsign"));
        }

        @Test
        @DisplayName("accepts the two-digit fractional seconds WinTAK writes")
        void parsesShortFractionalSeconds() throws Exception {
            CotEvent e = CotXml.parse(TEAM_CHAT);

            // 2022-05-16T13:24:59.71Z is 710ms, not 71ms — the fraction is a decimal, not a count.
            assertEquals(710, e.sendTime % 1000);
            assertEquals(24 * 60 * 60 * 1000L, e.staleTime - e.sendTime);
        }

        @Test
        @DisplayName("round-trips an event without losing detail")
        void roundTripsThroughXml() throws Exception {
            CotEvent original = CotXml.parse(TEAM_CHAT);
            CotEvent again = CotXml.parse(CotXml.toXml(original));

            assertEquals(original.uid, again.uid);
            assertEquals(original.type, again.type);
            assertEquals(original.sendTime, again.sendTime);
            assertEquals(original.staleTime, again.staleTime);
            // The nested <hierarchy> block is not something this plugin understands; it must
            // still survive verbatim.
            assertNotNull(again.detailChild("__chat").element("hierarchy"));
            assertEquals("user2", again.detailChild("marti").element("dest").attributeValue("callsign"));
        }

        @Test
        @DisplayName("writes whole numbers without a trailing .0, as ATAK does")
        void formatsDoublesLikeAtak() throws Exception {
            String xml = CotXml.toXml(CotXml.parse(TEAM_CHAT));

            assertTrue(xml.contains("hae=\"9999999\""), xml);
            assertTrue(xml.contains("lat=\"0\""), xml);
            assertFalse(xml.contains("E9"), "must never use scientific notation: " + xml);
        }

        @Test
        @DisplayName("rejects a document that is not a CoT event")
        void rejectsNonEvent() {
            assertThrows(CotParseException.class, () -> CotXml.parse("<presence to='x'/>"));
            assertThrows(CotParseException.class, () -> CotXml.parse("not xml at all"));
        }

        @Test
        @DisplayName("refuses to resolve external entities")
        void refusesXxe() {
            String xxe = """
                <?xml version="1.0"?>
                <!DOCTYPE event [<!ENTITY xxe SYSTEM "file:///etc/passwd">]>
                <event uid="&xxe;" type="b-t-f"><point lat="0" lon="0"/></event>
                """;
            // Traffic arrives unauthenticated off a shared radio segment; a DOCTYPE must be a
            // hard parse failure rather than something the reader merely declines to expand.
            assertThrows(CotParseException.class, () -> CotXml.parse(xxe));
        }

        @Test
        @DisplayName("refuses deep nesting as a parse failure, not a stack overflow")
        void refusesDeepNesting() {
            // The 0.3.2 attack: one 63 KB datagram of nested elements overflowed dom4j's recursive
            // copy and killed the receive thread. It must now be an ordinary decode failure.
            assertThrows(CotParseException.class, () -> TakFrame.decode(nested(9_000)));
            assertThrows(CotParseException.class, () -> TakFrame.decode(nested(CotXml.MAX_ELEMENT_DEPTH)));
        }

        @Test
        @DisplayName("still accepts nesting up to the limit")
        void acceptsNestingAtTheLimit() throws Exception {
            // event and detail are two of the levels, so this is exactly MAX_ELEMENT_DEPTH deep.
            CotEvent e = TakFrame.decode(nested(CotXml.MAX_ELEMENT_DEPTH - 2)).event();
            assertNotNull(e.detail.element("a"));
        }

        /** A chat event with {@code levels} nested elements inside {@code <detail>}. */
        private static byte[] nested(int levels) {
            StringBuilder sb = new StringBuilder("<event version='2.0' uid='x' type='b-t-f'><detail>");
            sb.append("<a>".repeat(levels)).append("</a>".repeat(levels));
            return sb.append("</detail></event>").toString().getBytes(StandardCharsets.UTF_8);
        }
    }

    @Nested
    @DisplayName("Characters XML 1.0 cannot carry")
    class IllegalCharacters {

        @Test
        @DisplayName("are replaced in protobuf strings, so what we pass on still parses")
        void replacedInProtobuf() throws Exception {
            CotEvent original = CotXml.parse(BROADCAST_CHAT);
            original.uid = "a\u0001b";
            CotEvent decoded = TakFrame.decode(TakFrame.encodeMesh(TakMessage.of(original))).event();
            assertEquals("a\uFFFDb", decoded.uid);
            assertEquals("a\uFFFDb", CotXml.parse(CotXml.toXml(decoded)).uid);
        }

        @Test
        @DisplayName("are replaced in a document that declares XML 1.1 to smuggle them in")
        void replacedInXml11() throws Exception {
            CotEvent e = CotXml.parse("<?xml version='1.1'?><event version='2.0' uid='a&#1;b' type='b-t-f'>"
                + "<detail><remarks>hi&#2; there \uD83D\uDE00</remarks></detail></event>");
            assertEquals("a\uFFFDb", e.uid);
            assertEquals("hi\uFFFD there \uD83D\uDE00", e.detailChild("remarks").getText());
        }

        @Test
        @DisplayName("leave ordinary text, tabs, newlines and emoji alone")
        void ordinaryTextIsKept() {
            String text = "A\tB\r\n\u00e9 \uD83D\uDE00";
            assertEquals(text, XmlText.clean(text));
            assertEquals("\uFFFD!", XmlText.clean("\uD83D!"), "half a surrogate pair is not a character");
            assertNull(XmlText.clean(null));
        }
    }

    @Nested
    @DisplayName("Protobuf (protocol version 1)")
    class Protobuf {

        @Test
        @DisplayName("round-trips a chat event through the mesh frame")
        void roundTripsChat() throws Exception {
            CotEvent original = CotXml.parse(BROADCAST_CHAT);

            byte[] frame = TakFrame.encodeMesh(TakMessage.of(original));
            TakFrame.Decoded decoded = TakFrame.decode(frame);

            assertEquals(TakFrame.VERSION_PROTOBUF, decoded.version());
            CotEvent e = decoded.event();
            assertNotNull(e);
            assertEquals(original.uid, e.uid);
            assertEquals(original.type, e.type);
            assertEquals(original.how, e.how);
            assertEquals(original.sendTime, e.sendTime);
            assertEquals(original.startTime, e.startTime);
            assertEquals(original.staleTime, e.staleTime);
            assertEquals(original.lat, e.lat, 1e-9);
            assertEquals(original.lon, e.lon, 1e-9);
            assertEquals(original.hae, e.hae, 1e-9);

            // GeoChat's payload has no typed protobuf equivalent, so it must have travelled whole
            // in xmlDetail and come back structurally identical.
            assertEquals("Test", e.detailChild("remarks").getText());
            assertEquals("All Chat Rooms", e.detailChild("__chat").attributeValue("chatroom"));
            assertEquals("23131970-4D02-4092-A30A-8A49EBD04AA0",
                e.detailChild("__chat").element("chatgrp").attributeValue("uid0"));
        }

        @Test
        @DisplayName("converts the six typed detail children and restores them on decode")
        void convertsTypedDetail() throws Exception {
            CotEvent original = CotXml.parse(POSITION_REPORT);

            TakFrame.Decoded decoded = TakFrame.decode(TakFrame.encodeMesh(TakMessage.of(original)));
            Element detail = decoded.event().detail;

            assertEquals("TESTNODE-01", detail.element("contact").attributeValue("callsign"));
            assertEquals("*:-1:stcp", detail.element("contact").attributeValue("endpoint"));
            assertEquals("Cyan", detail.element("__group").attributeValue("name"));
            assertEquals("Team Member", detail.element("__group").attributeValue("role"));
            assertEquals("88", detail.element("status").attributeValue("battery"));
            assertEquals("142.75", detail.element("track").attributeValue("course"));
            assertEquals("1.2", detail.element("track").attributeValue("speed"));
            assertEquals("ATAK-CIV", detail.element("takv").attributeValue("platform"));
            assertEquals("GPS", detail.element("precisionlocation").attributeValue("geopointsrc"));
            // <uid Droid=...> has no typed equivalent and must have ridden along in xmlDetail.
            assertEquals("TESTNODE-01", detail.element("uid").attributeValue("Droid"));

            // Each typed child must appear exactly once — the classic failure mode is a decoder
            // that merges the typed message in on top of an xmlDetail copy of the same element.
            assertEquals(1, detail.elements("contact").size());
            assertEquals(1, detail.elements("__group").size());
        }

        @Test
        @DisplayName("sends an element whole in xmlDetail when a typed message cannot hold it")
        void doesNotTruncateUnrepresentableElements() throws Exception {
            // <contact> here also carries a phone attribute, which the Contact message has no
            // field for. The spec's rule is all-or-nothing: convert the whole element or none of
            // it. Truncating would silently drop the phone number.
            CotEvent original = CotXml.parse("""
                <event version="2.0" uid="X" type="a-f-G-U-C" how="h-e"
                       time="2026-03-15T15:30:00.000Z" start="2026-03-15T15:30:00.000Z"
                       stale="2026-03-15T15:30:45.000Z">
                  <point lat="1" lon="2" hae="3" ce="4" le="5"/>
                  <detail><contact endpoint="e" callsign="c" phone="+15550000001"/></detail>
                </event>
                """);

            Element detail = TakFrame.decode(TakFrame.encodeMesh(TakMessage.of(original))).event().detail;

            assertEquals(1, detail.elements("contact").size());
            assertEquals("+15550000001", detail.element("contact").attributeValue("phone"));
            assertEquals("e", detail.element("contact").attributeValue("endpoint"));
            assertEquals("c", detail.element("contact").attributeValue("callsign"));
        }

        @Test
        @DisplayName("encodes deterministically, so a re-encode is byte-identical")
        void encodesDeterministically() throws Exception {
            CotEvent original = CotXml.parse(POSITION_REPORT);

            byte[] first = TakFrame.encodeMesh(TakMessage.of(original));
            byte[] second = TakFrame.encodeMesh(TakMessage.of(TakFrame.decode(first).event()));

            assertArrayEquals(first, second);
        }

        @Test
        @DisplayName("is materially smaller than XML — the reason to prefer it on a radio link")
        void isSmallerThanXml() throws Exception {
            CotEvent original = CotXml.parse(POSITION_REPORT);

            int xml = TakFrame.encodeXml(original).length;
            int protobuf = TakFrame.encodeMesh(TakMessage.of(original)).length;

            assertTrue(protobuf < xml * 0.7,
                "expected protobuf to be well under 70% of XML, got " + protobuf + " vs " + xml);
        }

        @Test
        @DisplayName("carries a standalone TakControl announcement")
        void roundTripsTakControl() throws Exception {
            TakMessage msg = TakMessage.of(new TakControl(1, 1, "ANDROID-123"));

            TakFrame.Decoded decoded = TakFrame.decode(TakFrame.encodeMesh(msg));

            assertNull(decoded.event());
            assertNotNull(decoded.control());
            assertEquals("ANDROID-123", decoded.control().contactUid);
            assertTrue(decoded.control().supports(1));
            assertFalse(decoded.control().supports(2));
        }

        @Test
        @DisplayName("treats an unset TakControl version as 1, per the spec")
        void unsetVersionMeansOne() throws Exception {
            // Proto3 omits zeros, so a peer announcing exactly version 1 sends an empty message.
            TakControl control = TakFrame.decode(
                TakFrame.encodeMesh(TakMessage.of(new TakControl(0, 0, "PEER")))).control();

            assertEquals(1, control.minVersion());
            assertEquals(1, control.maxVersion());
        }

        @Test
        @DisplayName("skips fields it does not know rather than failing")
        void toleratesUnknownFields() throws Exception {
            // Forward compatibility: a newer ATAK adding a field must not break this decoder.
            ProtoWire.Writer event = new ProtoWire.Writer();
            event.writeString(1, "b-t-f");
            event.writeString(5, "UID-1");
            event.writeString(99, "a field from the future");
            event.writeUInt64(98, 1234567L);
            ProtoWire.Writer takMessage = new ProtoWire.Writer();
            takMessage.writeMessage(2, event);

            CotEvent e = TakProtobuf.decode(takMessage.toByteArray(), 0, takMessage.toByteArray().length).event;

            assertEquals("b-t-f", e.type);
            assertEquals("UID-1", e.uid);
        }

        @Test
        @DisplayName("applies the nesting limit to the xmlDetail fragment too")
        void refusesDeepXmlDetail() {
            // Protobuf carries GeoChat's whole payload as an XML fragment, parsed by the same
            // reader — so the same attack arrives this way just as easily.
            Element detail = org.dom4j.DocumentHelper.createElement("detail");
            Element cursor = detail;
            for (int i = 0; i < CotXml.MAX_ELEMENT_DEPTH + 10; i++) cursor = cursor.addElement("a");
            CotEvent e = new CotEvent();
            e.type = CotEvent.TYPE_CHAT;
            e.uid = "UID-1";
            e.detail = detail;

            byte[] frame = TakFrame.encodeMesh(TakMessage.of(e));
            assertThrows(CotParseException.class, () -> TakFrame.decode(frame));
        }
    }

    @Nested
    @DisplayName("Framing")
    class Framing {

        @Test
        @DisplayName("detects XML by its first byte")
        void detectsXml() throws Exception {
            TakFrame.Decoded decoded = TakFrame.decode(BROADCAST_CHAT.getBytes(StandardCharsets.UTF_8));

            assertEquals(TakFrame.VERSION_XML, decoded.version());
            assertNotNull(decoded.event());
            assertNull(decoded.control());
        }

        @Test
        @DisplayName("writes the mesh header as 0xbf 0x01 0xbf")
        void writesMeshHeader() {
            byte[] frame = TakFrame.encodeMesh(TakMessage.of(new TakControl(1, 1, "X")));

            assertEquals((byte) 0xbf, frame[0]);
            assertEquals((byte) 0x01, frame[1]);
            assertEquals((byte) 0xbf, frame[2]);
        }

        @Test
        @DisplayName("names the problem when a stream-framed packet arrives")
        void rejectsStreamFraming() {
            // Stream framing is 0xbf <length> with no second magic byte. It means someone pointed
            // a TAK-server-mode client at the multicast group; the error should say that.
            byte[] streamFramed = new byte[] {(byte) 0xbf, 0x05, 0x08, 0x01, 0x10, 0x01, 0x1a};

            CotParseException e = assertThrows(CotParseException.class, () -> TakFrame.decode(streamFramed));
            assertTrue(e.getMessage().contains("stream frame"), e.getMessage());
        }

        @Test
        @DisplayName("rejects truncated and empty datagrams instead of throwing unchecked")
        void rejectsMalformed() {
            assertThrows(CotParseException.class, () -> TakFrame.decode(new byte[0]));
            assertThrows(CotParseException.class, () -> TakFrame.decode(new byte[] {(byte) 0xbf}));
            assertThrows(CotParseException.class, () -> TakFrame.decode(new byte[] {(byte) 0xbf, 0x01, (byte) 0xbf}));
            // A varint that never terminates must not run off the end of the buffer.
            assertThrows(CotParseException.class, () -> TakFrame.decode(
                new byte[] {(byte) 0xbf, (byte) 0x80, (byte) 0x80, (byte) 0x80}));
        }

        @Test
        @DisplayName("rejects a length prefix that overruns the buffer")
        void rejectsOverlongLength() {
            // field 1, wire type 2, length 200 — but only a few bytes follow.
            byte[] payload = new byte[] {(byte) 0xbf, 0x01, (byte) 0xbf, 0x0a, (byte) 200, 0x01, 0x02};

            assertThrows(CotParseException.class, () -> TakFrame.decode(payload));
        }
    }

    @Nested
    @DisplayName("GeoChat")
    class Chat {

        @Test
        @DisplayName("projects a broadcast message")
        void parsesBroadcast() throws Exception {
            GeoChatMessage m = GeoChatMessage.parse(CotXml.parse(BROADCAST_CHAT));

            assertNotNull(m);
            assertTrue(m.isBroadcast());
            assertEquals("All Chat Rooms", m.chatroom);
            assertEquals("iPad", m.senderCallsign);
            assertEquals("23131970-4D02-4092-A30A-8A49EBD04AA0", m.senderUid);
            assertEquals("08C6FA28", m.messageId);
            assertEquals("Test", m.text);
            assertTrue(m.destinations.isEmpty());
            assertTrue(m.memberUids.isEmpty(), "the literal room name must not count as a member");
        }

        @Test
        @DisplayName("projects a team message with members and destinations")
        void parsesTeamChat() throws Exception {
            GeoChatMessage m = GeoChatMessage.parse(CotXml.parse(TEAM_CHAT));

            assertNotNull(m);
            assertFalse(m.isBroadcast());
            assertEquals("Red", m.chatroom);
            assertEquals("Red", m.chatroomId);
            assertEquals("Wintak", m.senderCallsign);
            assertEquals("S-1-5-21-2151449903-2689254037-3848131860-1001", m.senderUid);
            assertEquals(java.util.List.of("user1", "user2"), m.memberUids);
            assertEquals(java.util.List.of("user2"), m.destinations);
            assertEquals("Test message from wintak in team ", m.text);
        }

        @Test
        @DisplayName("ignores position reports and receipts")
        void ignoresNonChat() throws Exception {
            assertNull(GeoChatMessage.parse(CotXml.parse(POSITION_REPORT)));

            CotEvent receipt = CotXml.parse(BROADCAST_CHAT);
            receipt.type = CotEvent.TYPE_CHAT_DELIVERY;
            assertTrue(receipt.isChatReceipt());
            assertNull(GeoChatMessage.parse(receipt));
        }

        @Test
        @DisplayName("recovers the sender UID from a composite event uid")
        void recoversSenderUidFromEventUid() {
            assertEquals("ANDROID-123",
                GeoChatMessage.senderUidFromEventUid("GeoChat.ANDROID-123.All Chat Rooms.08C6FA28"));
            // A UID containing dots must survive: only the room and message id are stripped.
            assertEquals("S-1-5-21-2151449903.1001",
                GeoChatMessage.senderUidFromEventUid("GeoChat.S-1-5-21-2151449903.1001.Red.7043930b"));
            assertNull(GeoChatMessage.senderUidFromEventUid("not-a-geochat-uid"));
            assertNull(GeoChatMessage.senderUidFromEventUid(null));
        }

        @Test
        @DisplayName("builds a broadcast that parses back to the same message")
        void buildsBroadcast() throws Exception {
            GeoChatMessage sent = new GeoChatMessage();
            sent.senderUid = "OPENFIRE.abc123";
            sent.senderCallsign = "alice";
            sent.chatroom = GeoChatMessage.ALL_CHAT_ROOMS;
            sent.source = "BAO.F.ATAK.OPENFIRE.abc123";
            sent.text = "reply from the VPN side";

            CotEvent event = sent.toCotEvent("Openfire-SAMessage");
            GeoChatMessage back = GeoChatMessage.parse(CotXml.parse(CotXml.toXml(event)));

            assertNotNull(back);
            assertEquals("alice", back.senderCallsign);
            assertEquals("OPENFIRE.abc123", back.senderUid);
            assertEquals(GeoChatMessage.ALL_CHAT_ROOMS, back.chatroom);
            assertEquals("reply from the VPN side", back.text);
            assertTrue(event.uid.startsWith("GeoChat.OPENFIRE.abc123.All Chat Rooms."));
            assertNotNull(event.detail.element("_flow-tags_").attribute("Openfire-SAMessage"),
                "the flow tag is how the bridge recognises its own echo");
        }

        @Test
        @DisplayName("builds a team message addressed to named recipients")
        void buildsTeamChat() throws Exception {
            GeoChatMessage sent = new GeoChatMessage();
            sent.senderUid = "OPENFIRE.abc123";
            sent.senderCallsign = "alice";
            sent.chatroom = "Cyan";
            sent.text = "on my way";
            sent.memberUids.add("ANDROID-1");
            sent.destinations.add("BRAVO-2");

            CotEvent event = sent.toCotEvent(null);

            Element chatgrp = event.detailChild("__chat").element("chatgrp");
            assertEquals("OPENFIRE.abc123", chatgrp.attributeValue("uid0"));
            assertEquals("ANDROID-1", chatgrp.attributeValue("uid1"));
            assertEquals("Cyan", chatgrp.attributeValue("id"));
            assertEquals("Cyan", event.detailChild("remarks").attributeValue("to"));
            assertEquals("BRAVO-2", event.detailChild("marti").element("dest").attributeValue("callsign"));
            assertNull(event.detail.element("_flow-tags_"));
        }

        @Test
        @DisplayName("survives the protobuf path, which is how it will actually travel")
        void survivesProtobufRoundTrip() throws Exception {
            GeoChatMessage sent = new GeoChatMessage();
            sent.senderUid = "OPENFIRE.abc123";
            sent.senderCallsign = "alice";
            sent.chatroom = "Cyan";
            sent.text = "unicode: café ✈ <&> \"quoted\"";

            byte[] frame = TakFrame.encodeMesh(TakMessage.of(sent.toCotEvent("Openfire-SAMessage")));
            GeoChatMessage back = GeoChatMessage.parse(TakFrame.decode(frame).event());

            assertNotNull(back);
            assertEquals("unicode: café ✈ <&> \"quoted\"", back.text);
            assertEquals("Cyan", back.chatroom);
        }
    }
}
