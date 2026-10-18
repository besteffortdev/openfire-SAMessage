package com.igniterealtime.openfire.plugin.samessage.cot;

import com.igniterealtime.openfire.plugin.samessage.LogSafe;
import org.dom4j.DocumentHelper;
import org.dom4j.Element;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

/**
 * A GeoChat message, projected out of the {@code b-t-f} CoT event that carries it. The message lives
 * in four {@code <detail>} children: {@code __chat} (conversation and sender), {@code chatgrp}
 * (participant UIDs), {@code remarks} (the text) and {@code marti/dest} (named recipients).
 */
public class GeoChatMessage {

    /** The chatroom name ATAK uses for an unaddressed broadcast to everyone on the segment. */
    public static final String ALL_CHAT_ROOMS = "All Chat Rooms";

    /** {@code how} value ATAK stamps on human-generated events. */
    public static final String HOW_HUMAN = "h-g-i-g-o";

    /** Default lifetime of a chat event; ATAK uses 24 hours. */
    public static final long DEFAULT_STALE_MILLIS = 24L * 60 * 60 * 1000;

    /** UID of the sending contact (not the event uid, which is a composite). */
    public String senderUid;
    /** Display name of the sender, as shown in ATAK's chat view. */
    public String senderCallsign;

    /** Conversation name: {@link #ALL_CHAT_ROOMS}, a team name ("Cyan"), or a recipient callsign. */
    public String chatroom;
    /** Conversation id — equal to {@link #chatroom} for broadcast and team chat, a UID for direct chat. */
    public String chatroomId;

    /** Correlates delivery/read receipts back to this message. */
    public String messageId;

    /** The message text. */
    public String text;

    /** Explicit recipient callsigns from {@code marti/dest}; empty for an unaddressed broadcast. */
    public final List<String> destinations = new ArrayList<>();

    /** Participant UIDs from {@code chatgrp} beyond the sender. */
    public final List<String> memberUids = new ArrayList<>();

    /** {@code __chat parent}; ATAK writes "RootContactGroup" for top-level conversations. */
    public String parent = "RootContactGroup";

    /** Application identifier written into {@code remarks@source}, e.g. {@code BAO.F.ATAK.<uid>}. */
    public String source;

    /** When the message was sent. Epoch millis. */
    public long time;

    /** The event this was parsed from, or null when built locally. Kept for loop-detection checks. */
    public transient CotEvent origin;

    public boolean isBroadcast() {
        return ALL_CHAT_ROOMS.equals(chatroom);
    }

    /**
     * Projects a chat event into a message, or returns null if it is not a GeoChat message or has no
     * text. A null answer is routine: the chat group carries receipts too.
     */
    public static GeoChatMessage parse(CotEvent event) {
        if (event == null || !event.isChat()) return null;

        Element chat = event.detailChild("__chat");
        Element remarks = event.detailChild("remarks");
        if (chat == null) return null;

        GeoChatMessage m = new GeoChatMessage();
        m.origin = event;
        m.time = event.sendTime;
        m.chatroom = chat.attributeValue("chatroom");
        m.chatroomId = chat.attributeValue("id");
        m.messageId = chat.attributeValue("messageId");
        m.senderCallsign = chat.attributeValue("senderCallsign");
        if (chat.attributeValue("parent") != null) m.parent = chat.attributeValue("parent");

        m.readParticipants(chat.element("chatgrp"));
        if (remarks != null) {
            m.text = remarks.getText();
            m.source = remarks.attributeValue("source");
            long remarkTime = CotXml.parseTime(remarks.attributeValue("time"));
            if (remarkTime > 0) m.time = remarkTime;
        }
        m.readRecipients(event.detailChild("marti"));
        if (m.senderUid == null || m.senderUid.isEmpty()) m.senderUid = fallbackSenderUid(event);

        // A chat with no text is a control artefact, not something to relay into a room.
        if (m.text == null || m.text.isBlank()) return null;
        return m;
    }

    /** Reads {@code chatgrp}: uid0 is the sender; uid1, uid2, ... are numbered until one is missing. */
    private void readParticipants(Element chatgrp) {
        if (chatgrp == null) return;
        senderUid = chatgrp.attributeValue("uid0");
        for (int i = 1; ; i++) {
            String uid = chatgrp.attributeValue("uid" + i);
            if (uid == null) break;
            if (!uid.isEmpty() && !ALL_CHAT_ROOMS.equals(uid)) memberUids.add(uid);
        }
    }

    /** Reads the callsigns {@code marti/dest} addresses the message to. */
    private void readRecipients(Element marti) {
        if (marti == null) return;
        for (Element dest : marti.elements("dest")) {
            String callsign = dest.attributeValue("callsign");
            if (callsign != null && !callsign.isEmpty()) destinations.add(callsign);
        }
    }

    /** The sender UID when {@code chatgrp} names none: from {@code <link>}, else from the event uid. */
    private static String fallbackSenderUid(CotEvent event) {
        Element link = event.detailChild("link");
        String uid = link == null ? null : link.attributeValue("uid");
        return uid == null || uid.isEmpty() ? senderUidFromEventUid(event.uid) : uid;
    }

    /**
     * The sender UID from the composite event uid {@code GeoChat.<senderUid>.<chatroom>.<messageId>}.
     * Split from the ends, because UIDs and chatroom names may contain dots.
     */
    public static String senderUidFromEventUid(String eventUid) {
        if (eventUid == null || !eventUid.startsWith("GeoChat.")) return null;
        String rest = eventUid.substring("GeoChat.".length());
        int lastDot = rest.lastIndexOf('.');
        if (lastDot < 0) return null;
        int roomDot = rest.lastIndexOf('.', lastDot - 1);
        if (roomDot < 0) return null;
        String uid = rest.substring(0, roomDot);
        return uid.isEmpty() ? null : uid;
    }

    /**
     * Renders this message as a CoT event ready to encode and transmit.
     *
     * @param flowTag name of the {@code _flow-tags_} attribute that marks our own traffic; null to omit
     */
    public CotEvent toCotEvent(String flowTag) {
        if (messageId == null || messageId.isEmpty()) messageId = newMessageId();
        if (chatroomId == null || chatroomId.isEmpty()) chatroomId = chatroom;
        if (time == 0) time = System.currentTimeMillis();

        CotEvent e = new CotEvent();
        e.type = CotEvent.TYPE_CHAT;
        e.how = HOW_HUMAN;
        e.uid = "GeoChat." + senderUid + "." + chatroom + "." + messageId;
        e.sendTime = time;
        e.startTime = time;
        e.staleTime = time + DEFAULT_STALE_MILLIS;
        // <point> is required, so a chat carries a zero point with the unknown-value sentinels, as ATAK does.
        e.lat = 0d;
        e.lon = 0d;
        e.hae = CotEvent.UNKNOWN;
        e.ce = CotEvent.UNKNOWN;
        e.le = CotEvent.UNKNOWN;
        e.detail = detail(flowTag);
        return e;
    }

    /** The {@code <detail>} that carries the message, its participants, its text and its recipients. */
    private Element detail(String flowTag) {
        Element detail = DocumentHelper.createElement("detail");

        Element chat = detail.addElement("__chat");
        chat.addAttribute("parent", parent);
        chat.addAttribute("groupOwner", "false");
        chat.addAttribute("messageId", messageId);
        chat.addAttribute("chatroom", chatroom);
        chat.addAttribute("id", chatroomId);
        chat.addAttribute("senderCallsign", senderCallsign);

        Element chatgrp = chat.addElement("chatgrp");
        chatgrp.addAttribute("uid0", senderUid);
        if (memberUids.isEmpty()) {
            // Broadcast form: uid1 is the room name itself rather than a contact.
            chatgrp.addAttribute("uid1", isBroadcast() ? ALL_CHAT_ROOMS : chatroomId);
        } else {
            for (int i = 0; i < memberUids.size(); i++) {
                chatgrp.addAttribute("uid" + (i + 1), memberUids.get(i));
            }
        }
        if (!isBroadcast()) chatgrp.addAttribute("id", chatroomId);

        Element link = detail.addElement("link");
        link.addAttribute("uid", senderUid);
        link.addAttribute("type", "a-f-G-U-C");
        link.addAttribute("relation", "p-p");

        Element remarks = detail.addElement("remarks");
        if (source != null && !source.isEmpty()) remarks.addAttribute("source", source);
        remarks.addAttribute("to", chatroom);
        remarks.addAttribute("time", CotXml.formatTime(time));
        remarks.setText(text == null ? "" : text);

        if (!destinations.isEmpty()) {
            Element marti = detail.addElement("marti");
            for (String callsign : destinations) {
                marti.addElement("dest").addAttribute("callsign", callsign);
            }
        }

        if (flowTag != null && !flowTag.isEmpty()) {
            detail.addElement("_flow-tags_").addAttribute(flowTag, CotXml.formatTime(time));
        }
        return detail;
    }

    /** An 8-hex-digit message id, the width ATAK's own clients emit and cheaper than a UUID on air. */
    public static String newMessageId() {
        return String.format("%08X", ThreadLocalRandom.current().nextInt());
    }

    /** A log-safe rendering that leaves out the message text. */
    @Override
    public String toString() {
        return "GeoChatMessage[" + LogSafe.text(senderCallsign) + " -> " + LogSafe.text(chatroom) + "]";
    }
}
