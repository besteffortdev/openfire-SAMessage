package com.igniterealtime.openfire.plugin.samessage.bridge;

import org.dom4j.Element;
import org.xmpp.packet.JID;
import org.xmpp.packet.Message;

import java.util.ArrayList;
import java.util.List;

/**
 * The XMPP side of a receipt: XEP-0184 delivery receipts and XEP-0333 chat markers, read from what a
 * user's client sends and written for what the mesh acknowledges.
 */
final class XmppReceipts {

    static final String NS_RECEIPTS = "urn:xmpp:receipts";
    static final String NS_MARKERS = "urn:xmpp:chat-markers:0";
    static final String NS_HINTS = "urn:xmpp:hints";

    /** One acknowledgement a client sent: what it says happened, and to which message id. */
    record Ack(boolean read, String id) {
    }

    private XmppReceipts() {
    }

    static boolean requestsReceipt(Message message) {
        return message.getChildElement("request", NS_RECEIPTS) != null;
    }

    static boolean isMarkable(Message message) {
        return message.getChildElement("markable", NS_MARKERS) != null;
    }

    /** Asks the recipient's client for both kinds of acknowledgement. */
    static void request(Message message) {
        message.addChildElement("request", NS_RECEIPTS);
        message.addChildElement("markable", NS_MARKERS);
    }

    /** Every acknowledgement a message carries; empty for anything else. */
    static List<Ack> acksIn(Message message) {
        List<Ack> acks = new ArrayList<>();
        for (Element child : message.getElement().elements()) {
            String ns = child.getNamespaceURI();
            String id = child.attributeValue("id");
            if (id == null || id.isBlank()) continue;
            String name = child.getName();
            if (NS_RECEIPTS.equals(ns) && "received".equals(name)) {
                acks.add(new Ack(false, id));
            } else if (NS_MARKERS.equals(ns) && "received".equals(name)) {
                acks.add(new Ack(false, id));
            } else if (NS_MARKERS.equals(ns) && ("displayed".equals(name) || "acknowledged".equals(name))) {
                acks.add(new Ack(true, id));
            }
        }
        return acks;
    }

    /**
     * The acknowledgement to send a user, in whichever form their client asked for; null if it asked
     * for none that fits.
     */
    static Message ackFor(JID from, JID to, String id, boolean read, boolean wantsReceipt, boolean markable) {
        if (id == null || id.isBlank()) return null;
        Message ack = new Message();
        ack.setType(Message.Type.chat);
        ack.setFrom(from);
        ack.setTo(to);
        if (read) {
            if (!markable) return null;
            ack.addChildElement("displayed", NS_MARKERS).addAttribute("id", id);
        } else if (wantsReceipt) {
            ack.addChildElement("received", NS_RECEIPTS).addAttribute("id", id);
        } else if (markable) {
            ack.addChildElement("received", NS_MARKERS).addAttribute("id", id);
        } else {
            return null;
        }
        // Without a body Openfire would drop it for an offline user; the hint asks it to keep it.
        ack.addChildElement("store", NS_HINTS);
        return ack;
    }
}
