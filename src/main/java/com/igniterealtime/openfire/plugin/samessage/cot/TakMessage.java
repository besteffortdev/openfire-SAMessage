package com.igniterealtime.openfire.plugin.samessage.cot;

/**
 * The top-level message of TAK protocol version 1: a version announcement, an event, or both, so
 * either field may be null. An XML (version 0) datagram is just an event, with no control.
 */
public class TakMessage {

    public TakControl control;
    public CotEvent event;

    public TakMessage() {
    }

    public TakMessage(TakControl control, CotEvent event) {
        this.control = control;
        this.event = event;
    }

    public static TakMessage of(CotEvent event) {
        return new TakMessage(null, event);
    }

    public static TakMessage of(TakControl control) {
        return new TakMessage(control, null);
    }

    @Override
    public String toString() {
        return "TakMessage[control=" + control + ", event=" + event + "]";
    }
}
