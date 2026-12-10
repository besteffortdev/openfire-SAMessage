package com.igniterealtime.openfire.plugin.samessage.cot;

import org.dom4j.DocumentHelper;
import org.dom4j.Element;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * GeoChat receipts. What we write follows WinTAK 5.5's own receipts, captured on the wire; what we
 * accept covers that and the other places clients put the message id.
 */
class GeoChatReceiptTest {

    private static final String ORIGINAL_UID = "GeoChat.ANDROID-1.demo-user.CAFE0001";

    /** An operator's one-to-one message to one of our users, as it arrived. */
    private static GeoChatMessage received() {
        GeoChatMessage m = new GeoChatMessage();
        m.senderUid = "ANDROID-1";
        m.senderCallsign = "BLAZER";
        m.chatroom = "demo-user";
        m.chatroomId = "OPENFIRE.abc";
        m.messageId = "CAFE0001";
        m.text = "moving now";
        CotEvent origin = new CotEvent();
        origin.uid = ORIGINAL_UID;
        m.origin = origin;
        return m;
    }

    private static CotEvent receiptEvent(String type, String uid) {
        CotEvent e = new CotEvent();
        e.type = type;
        e.uid = uid;
        e.detail = DocumentHelper.createElement("detail");
        return e;
    }

    /** The read receipt WinTAK 5.5 sent for one of our messages, as captured on the wire (2026-12-10). */
    private static final String WINTAK_READ_RECEIPT_DETAIL =
        "<detail><__chat id=\"OPENFIRE.068a06398bf7\" chatroom=\"gagnon.s\" senderCallsign=\"BLAZER\" "
        + "groupOwner=\"false\" messageId=\"129B3619\"><chatgrp id=\"OPENFIRE.068a06398bf7\" "
        + "uid0=\"S-1-5-21-3930077077-2944213393-2779434791-500\" uid1=\"OPENFIRE.068a06398bf7\"/></__chat>"
        + "<link uid=\"S-1-5-21-3930077077-2944213393-2779434791-500\" type=\"a-f-G-U-C-I\" relation=\"p-p\"/>"
        + "</detail>";

    private static final String WINTAK_UID = "S-1-5-21-3930077077-2944213393-2779434791-500";

    @Nested
    @DisplayName("what we send")
    class Writing {

        /** WinTAK's message to one of our users, mirroring the captured exchange. */
        private GeoChatMessage fromWinTak() {
            GeoChatMessage m = new GeoChatMessage();
            m.senderUid = WINTAK_UID;
            m.senderCallsign = "BLAZER";
            m.chatroom = "gagnon.s";
            m.chatroomId = "OPENFIRE.068a06398bf7";
            m.messageId = "411a5156-72b0-46d5-80f7-a77e37fb5c16";
            return m;
        }

        @Test
        @DisplayName("it is written as WinTAK writes its own: __chat from the acknowledger's side")
        void matchesWinTaksOwnReceipt() {
            CotEvent e = GeoChatReceipt.forMessage(GeoChatReceipt.Kind.READ, fromWinTak(),
                "OPENFIRE.068a06398bf7", "gagnon.s").toCotEvent("Openfire-SAMessage");

            assertEquals(CotEvent.TYPE_CHAT_READ, e.type);
            assertEquals(GeoChatMessage.HOW_HUMAN, e.how);
            assertEquals("411a5156-72b0-46d5-80f7-a77e37fb5c16", e.uid);

            Element chat = e.detailChild("__chat");
            assertNotNull(chat, "WinTAK ignored a receipt carrying only __chatreceipt");
            assertEquals(WINTAK_UID, chat.attributeValue("id"), "id names the original sender");
            assertEquals("BLAZER", chat.attributeValue("chatroom"), "chatroom names the original sender");
            assertEquals("gagnon.s", chat.attributeValue("senderCallsign"), "the acknowledger");
            assertEquals("false", chat.attributeValue("groupOwner"));
            assertEquals("411a5156-72b0-46d5-80f7-a77e37fb5c16", chat.attributeValue("messageId"));

            Element chatgrp = chat.element("chatgrp");
            assertEquals(WINTAK_UID, chatgrp.attributeValue("id"));
            assertEquals("OPENFIRE.068a06398bf7", chatgrp.attributeValue("uid0"));
            assertEquals(WINTAK_UID, chatgrp.attributeValue("uid1"));

            Element link = e.detailChild("link");
            assertEquals("OPENFIRE.068a06398bf7", link.attributeValue("uid"), "links the acknowledger's contact");
            assertEquals("a-f-G-U-C", link.attributeValue("type"));
            assertEquals("p-p", link.attributeValue("relation"));

            assertNull(e.detailChild("__chatreceipt"));
            assertNull(e.detailChild("contact"));
            assertNull(e.detailChild("marti"));
        }

        @Test
        @DisplayName("it has the same shape as the captured WinTAK receipt, attribute for attribute")
        void sameShapeAsTheCapture() throws Exception {
            Element captured = DocumentHelper.parseText(WINTAK_READ_RECEIPT_DETAIL).getRootElement();
            // The captured receipt is WinTAK acknowledging our message; build ours for the mirror case.
            GeoChatMessage ours = new GeoChatMessage();
            ours.senderUid = "OPENFIRE.068a06398bf7";
            ours.senderCallsign = "gagnon.s";
            ours.chatroom = "BLAZER";
            ours.chatroomId = WINTAK_UID;
            ours.messageId = "129B3619";
            CotEvent e = GeoChatReceipt.forMessage(GeoChatReceipt.Kind.READ, ours, WINTAK_UID, "BLAZER")
                .toCotEvent(null);

            Element chat = e.detailChild("__chat");
            Element want = captured.element("__chat");
            for (String attr : new String[] {"id", "chatroom", "senderCallsign", "groupOwner", "messageId"}) {
                assertEquals(want.attributeValue(attr), chat.attributeValue(attr), "__chat@" + attr);
            }
            for (String attr : new String[] {"id", "uid0", "uid1"}) {
                assertEquals(want.element("chatgrp").attributeValue(attr), chat.element("chatgrp").attributeValue(attr),
                    "chatgrp@" + attr);
            }
            assertEquals(captured.element("link").attributeValue("uid"), e.detailChild("link").attributeValue("uid"));
            assertNull(e.detailChild("_flow-tags_"), "no flow tag was asked for");
        }

        @Test
        @DisplayName("it is marked as ours, so its echo is not taken for an operator's")
        void tagged() {
            CotEvent e = GeoChatReceipt.forMessage(GeoChatReceipt.Kind.DELIVERED, received(), "OPENFIRE.abc", "demo-user")
                .toCotEvent("Openfire-SAMessage");
            assertEquals(CotEvent.TYPE_CHAT_DELIVERY, e.type);
            assertNotNull(e.detailChild("_flow-tags_"));
        }

        @Test
        @DisplayName("it survives the protobuf path, which is how it will travel on a v1 mesh")
        void survivesProtobuf() throws Exception {
            CotEvent e = GeoChatReceipt.forMessage(GeoChatReceipt.Kind.READ, received(), "OPENFIRE.abc", "demo-user")
                .toCotEvent("Openfire-SAMessage");
            byte[] wire = TakFrame.encode(TakFrame.VERSION_PROTOBUF, TakMessage.of(e));

            GeoChatReceipt back = GeoChatReceipt.parse(TakFrame.decode(wire).event());
            assertNotNull(back);
            assertEquals(GeoChatReceipt.Kind.READ, back.kind);
            assertEquals("CAFE0001", back.messageId);
            assertEquals("OPENFIRE.abc", back.senderUid);
        }
    }

    @Nested
    @DisplayName("what we accept")
    class Reading {

        @Test
        @DisplayName("WinTAK's own read receipt, as captured")
        void fromWinTak() throws Exception {
            CotEvent e = receiptEvent(CotEvent.TYPE_CHAT_READ, "129B3619");
            e.detail = DocumentHelper.parseText(WINTAK_READ_RECEIPT_DETAIL).getRootElement();

            GeoChatReceipt r = GeoChatReceipt.parse(e);
            assertEquals(GeoChatReceipt.Kind.READ, r.kind);
            assertEquals("129B3619", r.messageId);
            assertEquals(WINTAK_UID, r.senderUid);
            assertEquals("BLAZER", r.senderCallsign);
        }

        @Test
        @DisplayName("a __chatreceipt messageId")
        void fromChatReceipt() {
            CotEvent e = receiptEvent(CotEvent.TYPE_CHAT_DELIVERY, "whatever");
            e.detail.addElement("__chatreceipt").addAttribute("messageId", "CAFE0002");
            assertEquals("CAFE0002", GeoChatReceipt.parse(e).messageId);
        }

        @Test
        @DisplayName("only a link to the message, as some clients send")
        void fromLinkOnly() {
            CotEvent e = receiptEvent(CotEvent.TYPE_CHAT_READ, "receipt-r-01");
            e.detail.addElement("contact").addAttribute("callsign", "BLAZER");
            Element link = e.detail.addElement("link");
            link.addAttribute("uid", "GeoChat.OPENFIRE.abc.BLAZER.CAFE0003");
            link.addAttribute("relation", "p-p");
            link.addAttribute("type", "b-t-f");

            GeoChatReceipt r = GeoChatReceipt.parse(e);
            assertEquals("CAFE0003", r.messageId);
            assertEquals(GeoChatReceipt.Kind.READ, r.kind);
            assertEquals("BLAZER", r.senderCallsign);
        }

        @Test
        @DisplayName("only the event uid, when that is all a receipt carries")
        void fromEventUidOnly() {
            assertEquals("CAFE0004", GeoChatReceipt.parse(receiptEvent(CotEvent.TYPE_CHAT_DELIVERY, "CAFE0004")).messageId);
        }

        @Test
        @DisplayName("anything that is not a receipt is not one")
        void notAReceipt() {
            assertNull(GeoChatReceipt.parse(receiptEvent(CotEvent.TYPE_CHAT, "x")));
            assertNull(GeoChatReceipt.parse(receiptEvent(CotEvent.TYPE_CHAT_READ, "")));
        }
    }
}
