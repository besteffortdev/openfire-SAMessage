package com.igniterealtime.openfire.plugin.samessage.net;

import com.igniterealtime.openfire.plugin.samessage.cot.TakFrame;

import java.net.InetAddress;

/** Receives every successfully decoded frame from the multicast and unicast listeners. */
public interface CotListener {

    /**
     * @param channel the group it arrived on: contact tracking reads SA, the chat path reads CHAT
     * @param frame   the decoded event and/or version announcement
     * @param source  the sending host
     */
    void onCot(MulticastTransport.Channel channel, TakFrame.Decoded frame, InetAddress source);
}
