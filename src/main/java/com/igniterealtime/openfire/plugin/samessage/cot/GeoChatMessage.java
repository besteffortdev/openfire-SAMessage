package com.igniterealtime.openfire.plugin.samessage.cot;

import org.dom4j.Element;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

/**
 * A GeoChat message — the ATAK feature this plugin bridges — projected out of the generic
 * {@link CotEvent} envelope it travels in.
 *
 * <p>GeoChat rides a normal CoT event of type {@code b-t-f} whose {@code <detail>} carries four
 * cooperating elements:</p>
 * <ul>
 *   <li>{@code __chat} — which conversation this belongs to ({@code chatroom}) and who sent it
 *       ({@code senderCallsign}), plus a {@code messageId} used for receipt correlation.</li>
 *   <li>{@code chatgrp} — the participant UIDs. For a broadcast, {@code uid1} is literally the
 *       string {@code "All Chat Rooms"}; for a team or a direct chat it is a real contact UID.</li>
 *   <li>{@code remarks} — the message text, plus a {@code source} identifying the sending app.</li>
 *   <li>{@code marti/dest} — explicit recipient callsigns, present on directed and team chat.</li>
 * </ul>
 *
 * <p>None of these are modelled by the TAK protobuf schema, so they arrive as XML either way (see
 * {@link TakProtobuf}); this class works off the {@code <detail>} tree and is therefore identical
 * for both wire formats.</p>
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

    // ── parse ───────────────────────────────────────────────────────────────────

    /**
     * Projects a chat event into this shape, or returns null if it is not a GeoChat message or is
     * missing the parts that make it one. A null answer is routine — the multicast group carries
     * position reports and receipts too — so callers drop and move on.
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

        Element chatgrp = chat.element("chatgrp");
        if (chatgrp != null) {
            // uid0 is the originator by convention; the rest are the other participants. The
            // attributes are numbered rather than repeated, so walk until one is missing.
            m.senderUid = chatgrp.attributeValue("uid0");
            for (int i = 1; ; i++) {
                String uid = chatgrp.attributeValue("uid" + i);
                if (uid == null) break;
                if (!uid.isEmpty() && !ALL_CHAT_ROOMS.equals(uid)) m.memberUids.add(uid);
            }
        }

        if (remarks != null) {
            m.text = remarks.getText();
            m.source = remarks.attributeValue("source");
            long remarkTime = CotXml.parseTime(remarks.attributeValue("time"));
            if (remarkTime > 0) m.time = remarkTime;
        }

        Element marti = event.detailChild("marti");
        if (marti != null) {
            for (Element dest : marti.elements("dest")) {
                String callsign = dest.attributeValue("callsign");
                if (callsign != null && !callsign.isEmpty()) m.destinations.add(callsign);
            }
        }

        // Fall back to the link element, then to the composite event uid, when chatgrp had no
        // uid0 — some senders populate only one of the three.
        if (m.senderUid == null || m.senderUid.isEmpty()) {
            Element link = event.detailChild("link");
            if (link != null) m.senderUid = link.attributeValue("uid");
        }
        if (m.senderUid == null || m.senderUid.isEmpty()) {
            m.senderUid = senderUidFromEventUid(event.uid);
        }

        // A chat with no text is a control artefact, not something to relay into a room.
        if (m.text == null || m.text.isBlank()) return null;
        return m;
    }

    /**
     * Recovers the sender UID from the composite event uid
     * {@code GeoChat.<senderUid>.<chatroom>.<messageId>}.
     *
     * <p>Splitting is done from the ends, not by naive tokenising: ATAK contact UIDs legitimately
     * contain dots (a WinTAK machine SID like {@code S-1-5-21-…} does not, but an iTAK UUID
     * segment or a chatroom name such as {@code "All Chat Rooms"} can), so the sender UID is
     * whatever lies between the first and the second-to-last separator.</p>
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

    // ── build ───────────────────────────────────────────────────────────────────

    /**
     * Renders this message as a CoT event ready to encode and transmit.
     *
     * @param flowTag name of a {@code _flow-tags_} attribute stamped on the event so the plugin
     *                recognises its own traffic echoed back off the segment; null to omit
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
        // A chat message carries no position of its own. ATAK writes a zero point with the
        // unknown-value sentinels rather than omitting <point>, which is a required CoT element.
        e.lat = 0d;
        e.lon = 0d;
        e.hae = CotEvent.UNKNOWN;
        e.ce = CotEvent.UNKNOWN;
        e.le = CotEvent.UNKNOWN;

        Element detail = org.dom4j.DocumentHelper.createElement("detail");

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

        e.detail = detail;
        return e;
    }

    /**
     * An 8-hex-digit message id, matching the width ATAK's own clients emit. Wide enough that a
     * collision inside the receipt-correlation window is not a practical concern, and 28 bytes
     * cheaper per message than a full UUID — which is worth having on a radio link.
     */
    public static String newMessageId() {
        return String.format("%08X", ThreadLocalRandom.current().nextInt());
    }

    @Override
    public String toString() {
        return "GeoChatMessage[" + senderCallsign + " -> " + chatroom + ": " + text + "]";
    }
}
