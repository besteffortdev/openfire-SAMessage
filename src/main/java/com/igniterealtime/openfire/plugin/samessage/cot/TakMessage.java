package com.igniterealtime.openfire.plugin.samessage.cot;

/**
 * The top-level protobuf message of TAK Protocol version 1: an optional {@link TakControl}
 * version announcement, an optional {@link CotEvent}, or both in one datagram.
 *
 * <p>Both halves being optional is deliberate in the protocol — devices are expected to piggyback
 * their periodic version announcement onto traffic they were sending anyway, and only fall back to
 * a standalone announcement when they have nothing else to say. Either field may be null here.</p>
 *
 * <p>Version 0 (plain XML) has no equivalent container: an XML datagram is just a CotEvent, so
 * {@link #control} is always null for those.</p>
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
