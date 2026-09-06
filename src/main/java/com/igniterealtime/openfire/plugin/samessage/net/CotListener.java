package com.igniterealtime.openfire.plugin.samessage.net;

import com.igniterealtime.openfire.plugin.samessage.cot.TakFrame;

import java.net.InetAddress;

/** Receives every successfully decoded datagram from {@link MulticastTransport}. */
public interface CotListener {

    /**
     * @param channel which multicast group it arrived on — SA and chat are separate groups, and
     *                the distinction matters: contact tracking feeds off SA, chat off the other
     * @param frame   the decoded event and/or version announcement
     * @param source  sending host, for diagnostics and for spotting our own loopback
     */
    void onCot(MulticastTransport.Channel channel, TakFrame.Decoded frame, InetAddress source);
}
