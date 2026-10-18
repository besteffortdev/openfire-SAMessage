package com.igniterealtime.openfire.plugin.samessage.net;

import com.igniterealtime.openfire.plugin.samessage.cot.CotEvent;
import com.igniterealtime.openfire.plugin.samessage.cot.CotXml;
import com.igniterealtime.openfire.plugin.samessage.cot.TakControl;
import com.igniterealtime.openfire.plugin.samessage.cot.TakFrame;
import com.igniterealtime.openfire.plugin.samessage.cot.TakMessage;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The negotiation rule is the one piece of transport logic that decides whether messages are
 * readable by the other side at all, so it is tested independently of any socket.
 */
class ProtocolNegotiatorTest {

    private static final String OUR_UID = "OPENFIRE.deadbeef";

    private ProtocolNegotiator negotiator() {
        ProtocolNegotiator n = new ProtocolNegotiator(OUR_UID);
        n.setAnnounceIntervalSeconds(60);
        return n;
    }

    private static TakFrame.Decoded announcement(String uid, int min, int max) {
        return new TakFrame.Decoded(TakFrame.VERSION_PROTOBUF,
            TakMessage.of(new TakControl(min, max, uid)));
    }

    @Test
    @DisplayName("defaults to protobuf when nothing has been heard yet")
    void defaultsToProtobuf() {
        assertEquals(TakFrame.VERSION_PROTOBUF, negotiator().negotiatedVersion());
    }

    @Test
    @DisplayName("stays on protobuf while every peer supports it")
    void staysOnProtobufWithModernPeers() {
        ProtocolNegotiator n = negotiator();

        n.observe(announcement("ANDROID-1", 1, 1));
        n.observe(announcement("ANDROID-2", 1, 1));

        assertEquals(2, n.peerCount());
        assertEquals(TakFrame.VERSION_PROTOBUF, n.negotiatedVersion());
    }

    @Test
    @DisplayName("drops the whole segment to XML for one legacy peer")
    void oneLegacyPeerForcesXml() throws Exception {
        ProtocolNegotiator n = negotiator();
        n.observe(announcement("ANDROID-1", 1, 1));

        // A peer that only ever sends XML and never announces. Transmitting protobuf at this
        // point would silently lose every message to it, so the whole group must step down.
        n.observe(new TakFrame.Decoded(TakFrame.VERSION_XML, TakMessage.of(saEvent("LEGACY-1"))));

        assertEquals(TakFrame.VERSION_XML, n.negotiatedVersion());
    }

    @Test
    @DisplayName("recovers once the legacy peer times out")
    void recoversAfterLegacyPeerLeaves() throws Exception {
        ProtocolNegotiator n = new ProtocolNegotiator(OUR_UID);
        n.setAnnounceIntervalSeconds(1);        // 3 x 1s timeout

        n.observe(new TakFrame.Decoded(TakFrame.VERSION_XML, TakMessage.of(saEvent("LEGACY-1"))));
        assertEquals(TakFrame.VERSION_XML, n.negotiatedVersion());

        Thread.sleep(3_100);

        assertEquals(0, n.peerCount(), "a departed peer must not pin the segment to XML forever");
        assertEquals(TakFrame.VERSION_PROTOBUF, n.negotiatedVersion());
    }

    @Test
    @DisplayName("ignores our own traffic echoed back")
    void ignoresOwnEcho() {
        ProtocolNegotiator n = negotiator();

        n.observe(announcement(OUR_UID, 1, 1));

        assertEquals(0, n.peerCount());
    }

    @Test
    @DisplayName("counts one peer per sender, not one per chat message")
    void chatMessagesDoNotInflatePeerCount() throws Exception {
        ProtocolNegotiator n = negotiator();

        // Each GeoChat event carries a composite uid that is unique per message. Keying peers on
        // it directly would grow the map without bound and skew the negotiated version.
        for (int i = 0; i < 25; i++) {
            CotEvent chat = CotXml.parse("""
                <event version="2.0" uid="GeoChat.ANDROID-7.All Chat Rooms.%08X" type="b-t-f"
                       how="h-g-i-g-o" time="2026-04-10T13:41:23.000Z" start="2026-04-10T13:41:23.000Z"
                       stale="2026-04-11T13:41:23.000Z">
                  <point lat="0" lon="0" hae="9999999" ce="9999999" le="9999999"/>
                  <detail/>
                </event>
                """.formatted(i));
            n.observe(new TakFrame.Decoded(TakFrame.VERSION_PROTOBUF, TakMessage.of(chat)));
        }

        assertEquals(1, n.peerCount());
        assertTrue(n.peerVersions().containsKey("ANDROID-7"), n.peerVersions().toString());
    }

    @Test
    @DisplayName("honours a pinned version over what peers advertise")
    void forcedVersionWins() {
        ProtocolNegotiator n = negotiator();
        n.observe(announcement("ANDROID-1", 1, 1));

        n.setProtocolVersion("0");
        assertEquals(TakFrame.VERSION_XML, n.negotiatedVersion());

        n.setProtocolVersion("auto");
        assertEquals(TakFrame.VERSION_PROTOBUF, n.negotiatedVersion());

        // Nonsense must fall back to negotiating, not to refusing to send.
        n.setProtocolVersion("banana");
        assertEquals(TakFrame.VERSION_PROTOBUF, n.negotiatedVersion());
    }

    @Test
    @DisplayName("announces the versions we can actually decode")
    void announcesOurCapability() {
        TakControl ours = negotiator().announcement().control;

        assertEquals(OUR_UID, ours.contactUid);
        assertTrue(ours.supports(TakFrame.VERSION_PROTOBUF));
    }

    @Test
    @DisplayName("stops growing its peer table at the cap under a flood of invented UIDs")
    void peerTableIsBounded() throws Exception {
        ProtocolNegotiator n = negotiator();
        n.observe(announcement("ANDROID-1", 1, 1));

        // Every SA beacon with a fresh UID counts as a peer; a flood used to grow the table for
        // the whole timeout window.
        for (int i = 0; i < ProtocolNegotiator.MAX_PEERS + 100; i++) {
            n.observe(announcement("FLOOD-" + i, 1, 1));
        }
        assertEquals(ProtocolNegotiator.MAX_PEERS, n.peerCount());

        // A peer already known is still refreshed when the table is full.
        n.observe(announcement("ANDROID-1", 0, 0));
        assertTrue(n.peerVersions().containsKey("ANDROID-1"));
    }

    private static CotEvent saEvent(String uid) throws Exception {
        return CotXml.parse("""
            <event version="2.0" uid="%s" type="a-f-G-U-C" how="h-e"
                   time="2026-03-15T15:30:00.000Z" start="2026-03-15T15:30:00.000Z"
                   stale="2026-03-15T15:30:45.000Z">
              <point lat="12.0" lon="91.0" hae="0" ce="0" le="0"/>
              <detail><contact callsign="LEGACY"/></detail>
            </event>
            """.formatted(uid));
    }
}
