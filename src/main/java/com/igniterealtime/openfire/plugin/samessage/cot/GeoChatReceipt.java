package com.igniterealtime.openfire.plugin.samessage.cot;

import com.igniterealtime.openfire.plugin.samessage.LogSafe;
import org.dom4j.DocumentHelper;
import org.dom4j.Element;

/**
 * A GeoChat delivery or read receipt ({@code b-t-f-d} / {@code b-t-f-r}), which names the message it
 * acknowledges. Written as WinTAK writes it; read from {@code __chat}, {@code __chatreceipt}, a link to
 * the message or the event uid, since other clients put the message id elsewhere.
 */
public class GeoChatReceipt {

    /** How long a receipt stays valid; it is acted on at once, so a minute is plenty. */
    private static final long STALE_MILLIS = 60_000L;

    /** Contact type of the acknowledger the link points to: the one our users are announced with. */
    private static final String TYPE_ACKER_CONTACT = "a-f-G-U-C";

    public enum Kind {
        DELIVERED(CotEvent.TYPE_CHAT_DELIVERY),
        READ(CotEvent.TYPE_CHAT_READ);

        public final String cotType;

        Kind(String cotType) {
            this.cotType = cotType;
        }

        static Kind of(String cotType) {
            for (Kind k : values()) {
                if (k.cotType.equals(cotType)) return k;
            }
            return null;
        }
    }

    public Kind kind;

    /** {@code __chat@messageId} of the acknowledged message. */
    public String messageId;
    /** Event uid of the acknowledged message, {@code GeoChat.<sender>.<chatroom>.<messageId>}, when known. */
    public String messageEventUid;

    /** The conversation the acknowledged message belongs to. */
    public String chatroom;
    public String chatroomId;

    /** Who acknowledges: the acknowledged message's recipient. */
    public String senderUid;
    public String senderCallsign;

    /** Who the receipt is for: the acknowledged message's sender. */
    public String recipientUid;
    public String recipientCallsign;

    /** The receipt a recipient sends back for a message it received. */
    public static GeoChatReceipt forMessage(Kind kind, GeoChatMessage message,
                                            String ackerUid, String ackerCallsign) {
        GeoChatReceipt r = new GeoChatReceipt();
        r.kind = kind;
        r.messageId = message.messageId;
        r.messageEventUid = message.origin != null ? message.origin.uid : null;
        r.chatroom = message.chatroom;
        r.chatroomId = message.chatroomId;
        r.senderUid = ackerUid;
        r.senderCallsign = ackerCallsign;
        r.recipientUid = message.senderUid;
        r.recipientCallsign = message.senderCallsign;
        return r;
    }

    /**
     * Reads a receipt event, or returns null if it is not one or names no message. The message is
     * taken from {@code __chatreceipt} or {@code __chat}, else a {@code b-t-f} link, else the event uid.
     */
    public static GeoChatReceipt parse(CotEvent event) {
        if (event == null) return null;
        Kind kind = Kind.of(event.type);
        if (kind == null) return null;

        GeoChatReceipt r = new GeoChatReceipt();
        r.kind = kind;

        Element chat = event.detailChild("__chatreceipt");
        if (chat == null) chat = event.detailChild("__chat");
        if (chat != null) {
            r.messageId = blankToNull(chat.attributeValue("messageId"));
            r.chatroom = chat.attributeValue("chatroom");
            r.chatroomId = chat.attributeValue("id");
            r.senderCallsign = chat.attributeValue("senderCallsign");
            Element chatgrp = chat.element("chatgrp");
            if (chatgrp != null) r.senderUid = chatgrp.attributeValue("uid0");
        }

        Element contact = event.detailChild("contact");
        if (r.senderCallsign == null && contact != null) r.senderCallsign = contact.attributeValue("callsign");

        if (event.detail != null) {
            for (Element link : event.detail.elements("link")) {
                String uid = link.attributeValue("uid");
                if (uid == null || uid.isEmpty()) continue;
                if (CotEvent.TYPE_CHAT.equals(link.attributeValue("type")) || uid.startsWith("GeoChat.")) {
                    r.messageEventUid = uid;
                } else if (r.senderUid == null) {
                    r.senderUid = uid;
                }
            }
        }

        if (r.messageId == null) r.messageId = messageIdFromEventUid(r.messageEventUid);
        if (r.messageId == null) r.messageId = blankToNull(event.uid);
        return r.messageId == null ? null : r;
    }

    /** The message id at the end of {@code GeoChat.<sender>.<chatroom>.<messageId>}, or null. */
    static String messageIdFromEventUid(String eventUid) {
        if (eventUid == null || !eventUid.startsWith("GeoChat.")) return null;
        int lastDot = eventUid.lastIndexOf('.');
        return lastDot < 0 ? null : blankToNull(eventUid.substring(lastDot + 1));
    }

    /**
     * Renders the receipt the way WinTAK 5.5 writes its own, captured on the wire: a {@code __chat}
     * written from the acknowledger's side, so {@code chatroom} and {@code id} name the original
     * sender, {@code senderCallsign} and {@code chatgrp uid0} the acknowledger, and the link points to
     * the acknowledger's contact. The uid is the message id, so a read receipt replaces the delivered
     * one wherever a client keys events by uid. WinTAK ignored the {@code __chatreceipt} form.
     *
     * @param flowTag name of the {@code _flow-tags_} attribute that marks our own traffic; null to omit
     */
    public CotEvent toCotEvent(String flowTag) {
        long now = System.currentTimeMillis();

        CotEvent e = new CotEvent();
        e.type = kind.cotType;
        e.how = GeoChatMessage.HOW_HUMAN;
        e.uid = messageId;
        e.sendTime = now;
        e.startTime = now;
        e.staleTime = now + STALE_MILLIS;
        e.lat = 0d;
        e.lon = 0d;
        e.hae = CotEvent.UNKNOWN;
        e.ce = CotEvent.UNKNOWN;
        e.le = CotEvent.UNKNOWN;

        Element detail = DocumentHelper.createElement("detail");
        Element chat = detail.addElement("__chat");
        if (recipientUid != null) chat.addAttribute("id", recipientUid);
        if (recipientCallsign != null) chat.addAttribute("chatroom", recipientCallsign);
        if (senderCallsign != null) chat.addAttribute("senderCallsign", senderCallsign);
        chat.addAttribute("groupOwner", "false");
        chat.addAttribute("messageId", messageId);

        Element chatgrp = chat.addElement("chatgrp");
        if (recipientUid != null) chatgrp.addAttribute("id", recipientUid);
        if (senderUid != null) chatgrp.addAttribute("uid0", senderUid);
        if (recipientUid != null) chatgrp.addAttribute("uid1", recipientUid);

        if (senderUid != null) {
            Element link = detail.addElement("link");
            link.addAttribute("uid", senderUid);
            link.addAttribute("type", TYPE_ACKER_CONTACT);
            link.addAttribute("relation", "p-p");
        }
        if (flowTag != null && !flowTag.isEmpty()) {
            detail.addElement("_flow-tags_").addAttribute(flowTag, CotXml.formatTime(now));
        }
        e.detail = detail;
        return e;
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s;
    }

    @Override
    public String toString() {
        return "GeoChatReceipt[" + kind + " " + LogSafe.text(messageId) + "]";
    }
}
