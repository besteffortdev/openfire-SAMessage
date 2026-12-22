package com.igniterealtime.openfire.plugin.samessage.bridge;

import com.igniterealtime.openfire.plugin.samessage.RoomBinding;
import com.igniterealtime.openfire.plugin.samessage.RoomBindingStore;
import com.igniterealtime.openfire.plugin.samessage.cot.CotEvent;
import com.igniterealtime.openfire.plugin.samessage.cot.CotParseException;
import com.igniterealtime.openfire.plugin.samessage.cot.GeoChatMessage;
import com.igniterealtime.openfire.plugin.samessage.cot.TakFrame;
import com.igniterealtime.openfire.plugin.samessage.mesh.MeshContactRegistry;
import com.igniterealtime.openfire.plugin.samessage.mesh.RelayedIdentities;
import com.igniterealtime.openfire.plugin.samessage.net.MulticastTransport;
import com.igniterealtime.openfire.plugin.samessage.net.ProtocolNegotiator;
import com.igniterealtime.openfire.plugin.samessage.net.UnicastCotServer;
import org.dom4j.DocumentHelper;
import org.dom4j.Element;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.xmpp.packet.JID;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Sending as an operator a TAK Server relays: an XMPP user whose nickname is HUGO reaches WinTAK as
 * the HUGO already on its map, not as a second contact, and WinTAK's replies come back through the
 * bridge, which re-sends HUGO's relayed beacon with itself as the reply address.
 */
class RelayedSenderTest {

    private static final JID HUGO = new JID("h.ugo@demo-xmpp.example.net");
    private static final JID OTHER = new JID("demo-user@demo-xmpp.example.net");
    private static final String HUGO_UID = "ANDROID-cdf9322b8f3a9c31";
    private static final String ROOM = "stride-all@conference.demo-xmpp.example.net";
    private static final String BRIDGE = "192.0.2.10:4242:tcp";

    private final RecordingTransport transport = new RecordingTransport();
    private final ProtocolNegotiator negotiator = new ProtocolNegotiator("OURS");
    private final LoopGuard loopGuard = new LoopGuard("OPENFIRE", "Openfire-SAMessage");
    private final RelayedIdentities relayed = new RelayedIdentities();
    private final GeoChatEgress egress = egress();

    private GeoChatEgress egress() {
        RoomBinding binding = new RoomBinding(ROOM);
        binding.enabled = true;
        RoomBindingStore bindings = new RoomBindingStore() {
            @Override
            public RoomBinding forRoom(String roomJid) {
                return ROOM.equals(roomJid) ? binding : null;
            }
        };
        GeoChatEgress e = new GeoChatEgress(bindings, new MeshContactRegistry(), transport, negotiator, loopGuard, 600);
        Map<JID, String> nicknames = Map.of(HUGO, "hugo", OTHER, "someone");
        e.setNicknameSource(nicknames::get);
        e.setRelayedIdentities(relayed);
        return e;
    }

    private CotEvent takServerRelaysHugo() {
        return takServerRelaysHugo(1_700_000_000_000L);
    }

    private CotEvent takServerRelaysHugo(long time) {
        CotEvent event = new CotEvent();
        event.type = "a-f-G-U-C";
        event.uid = HUGO_UID;
        event.sendTime = time;
        event.startTime = time;
        event.staleTime = time + 75_000;
        event.lat = 45.5;
        event.lon = -73.6;
        Element detail = DocumentHelper.createElement("detail");
        detail.addElement("contact").addAttribute("callsign", "HUGO").addAttribute("endpoint", "*:-1:stcp");
        detail.addElement("__group").addAttribute("name", "Cyan").addAttribute("role", "Team Member");
        event.detail = detail;
        assertTrue(relayed.observe(event, InetAddress.getLoopbackAddress()));
        return event;
    }

    private CotEvent lastBeacon() throws CotParseException {
        return TakFrame.decode(transport.sa.get(transport.sa.size() - 1)).event();
    }

    private GeoChatMessage lastChat() throws CotParseException {
        return GeoChatMessage.parse(TakFrame.decode(transport.chat.get(transport.chat.size() - 1)).event());
    }

    @Test
    @DisplayName("a one-to-one message goes out under the relayed operator's UID and callsign")
    void directMessageAsRelayed() throws Exception {
        takServerRelaysHugo();
        assertTrue(egress.sendDirect(HUGO, "S-1-5-21-500", "BLAZER", "on my way"));

        GeoChatMessage sent = lastChat();
        assertEquals(HUGO_UID, sent.senderUid);
        assertEquals("HUGO", sent.senderCallsign);
        assertEquals("on my way", sent.text);
    }

    @Test
    @DisplayName("a message written before HUGO was relayed goes again as HUGO, under the same message id")
    void retransmitFollowsTheRelayedIdentity() throws Exception {
        GeoChatMessage first = egress.sendDirectMessage(HUGO, "S-1-5-21-500", "BLAZER", "on my way");
        assertNotEquals(HUGO_UID, first.senderUid, "nobody relayed HUGO yet: their own synthetic UID");
        String id = first.messageId;

        takServerRelaysHugo();
        egress.refreshSender(first, HUGO);
        assertTrue(egress.retransmit(first));

        GeoChatMessage again = lastChat();
        assertEquals(HUGO_UID, again.senderUid);
        assertEquals("HUGO", again.senderCallsign);
        assertEquals(id, again.messageId, "so WinTAK's receipts still match");
        assertEquals(HUGO, egress.relayedUserFor(HUGO_UID), "and WinTAK's reply reaches the user");

        assertFalse(egress.refreshSender(first, HUGO), "nothing changes when the identity is current");
    }

    @Test
    @DisplayName("a message already sent as HUGO never goes again as somebody else")
    void retransmitNeverLeavesTheRelayedIdentity() throws Exception {
        takServerRelaysHugo();
        GeoChatMessage sent = egress.sendDirectMessage(HUGO, "S-1-5-21-500", "BLAZER", "on my way");
        assertEquals(HUGO_UID, sent.senderUid);

        relayed.forget(HUGO_UID);
        assertFalse(egress.refreshSender(sent, HUGO));
        assertEquals(HUGO_UID, sent.senderUid);
        assertEquals("HUGO", sent.senderCallsign);
    }

    @Test
    @DisplayName("a retransmit that becomes HUGO's claims his beacon first, though he is signed out, so the reply comes here")
    void refreshedRetransmitClaimsTheBeacon() throws Exception {
        SwitchedOnBeacon beacon = new SwitchedOnBeacon(false);
        DirectMessageBridge bridge = new DirectMessageBridge(new MeshContactRegistry(), egress, null, null, beacon);
        bridge.setFirstMessageDelay(null, 2000);
        GeoChatMessage first = egress.sendDirectMessage(HUGO, "S-1-5-21-500", "BLAZER", "on my way");
        assertFalse(bridge.refreshSender(first, HUGO), "nobody relayed him yet");
        assertTrue(transport.sa.isEmpty());

        takServerRelaysHugo();
        assertTrue(bridge.refreshSender(first, HUGO), "the message waits for the beacon to settle");
        assertEquals(HUGO_UID, lastBeacon().uid);
        assertEquals(BRIDGE, lastBeacon().detailChild("contact").attributeValue("endpoint"));
        assertFalse(bridge.refreshSender(first, HUGO), "and goes the next time");
        assertEquals(1, transport.sa.size());
    }

    @Test
    @DisplayName("deleting a relayed operator also unlinks the user who sent as them")
    void deletionUnlinksTheUser() {
        egress.setOnlineUsers(() -> List.of(HUGO));
        takServerRelaysHugo();
        assertEquals(HUGO, egress.onlineUserFor(HUGO_UID));

        // He signs out, so nothing claims the operator when a TAK Server relays them again.
        egress.setOnlineUsers(List::of);
        relayed.forget(HUGO_UID);
        egress.forgetRelayed(HUGO_UID);
        assertNull(egress.relayedUserFor(HUGO_UID));

        takServerRelaysHugo();
        assertNull(egress.onlineUserFor(HUGO_UID));
        assertNull(egress.relayedUserFor(HUGO_UID));
    }

    @Test
    @DisplayName("a room message goes out as the relayed operator too, not under the room nickname")
    void roomMessageAsRelayed() throws Exception {
        takServerRelaysHugo();
        assertTrue(egress.send(ROOM, "Hugo (phone)", HUGO, "checking in"));

        GeoChatMessage sent = lastChat();
        assertEquals(HUGO_UID, sent.senderUid);
        assertEquals("HUGO", sent.senderCallsign);
    }

    @Test
    @DisplayName("without a matching relayed operator, users keep their own synthetic identity")
    void othersUnchanged() throws Exception {
        takServerRelaysHugo();
        assertTrue(egress.sendDirect(OTHER, "S-1-5-21-500", "BLAZER", "hello"));

        GeoChatMessage sent = lastChat();
        assertEquals(egress.uidFor(OTHER, GeoChatEgress.callsignFor(OTHER)), sent.senderUid);
        assertEquals(GeoChatEgress.callsignFor(OTHER), sent.senderCallsign);
    }

    @Test
    @DisplayName("switched off, even a matching user sends under their own identity")
    void switchedOff() throws Exception {
        takServerRelaysHugo();
        egress.setRelayedIdentities(null);
        assertFalse(egress.sendsAsRelayed(HUGO));
        assertTrue(egress.sendDirect(HUGO, "S-1-5-21-500", "BLAZER", "hello"));
        assertTrue(lastChat().senderUid.startsWith("OPENFIRE."));
    }

    @Test
    @DisplayName("a reply in a private conversation with the relayed operator reaches the user")
    void repliesReachTheUser() {
        takServerRelaysHugo();
        assertNull(egress.relayedUserFor(HUGO_UID), "nobody has sent as HUGO yet");
        egress.sendDirect(HUGO, "S-1-5-21-500", "BLAZER", "on my way");

        assertEquals(HUGO, egress.relayedUserFor(HUGO_UID));
        assertNull(egress.userFor(HUGO_UID), "not a synthetic UID, so team chat listing HUGO is not a private message");

        egress.setRelayedIdentities(null);
        assertNull(egress.relayedUserFor(HUGO_UID), "switched off, the bridge no longer answers for HUGO");
    }

    @Test
    @DisplayName("a team message listing HUGO as a member is not taken for a private message")
    void teamChatIsNotPrivate() {
        takServerRelaysHugo();
        egress.sendDirect(HUGO, "S-1-5-21-500", "BLAZER", "on my way");
        DirectMessageBridge bridge = new DirectMessageBridge(new MeshContactRegistry(), egress, null, null, null);

        GeoChatMessage team = new GeoChatMessage();
        team.chatroom = "Cyan";
        team.chatroomId = "Cyan";
        team.memberUids.add("S-1-5-21-500");
        team.memberUids.add(HUGO_UID);
        assertNull(bridge.addressee(team));

        GeoChatMessage reply = new GeoChatMessage();
        reply.chatroom = "HUGO";
        reply.chatroomId = HUGO_UID;
        reply.memberUids.add("S-1-5-21-500");
        reply.memberUids.add(HUGO_UID);
        assertEquals(HUGO, bridge.addressee(reply));
    }

    @Test
    @DisplayName("a user who sends as a relayed operator is not announced as a contact of their own")
    void notAnnounced() throws Exception {
        takServerRelaysHugo();
        SwitchedOnBeacon beacon = new SwitchedOnBeacon();
        beacon.markActive(HUGO);
        for (byte[] payload : transport.sa) {
            assertEquals(HUGO_UID, TakFrame.decode(payload).event().uid,
                "a second HUGO on the map is what this setting exists to avoid");
        }

        int before = transport.sa.size();
        assertTrue(beacon.markActive(OTHER), "other users are announced as before");
        assertEquals(before + 1, transport.sa.size());
    }

    @Test
    @DisplayName("starting a conversation re-sends HUGO's relayed beacon at once, with the bridge as reply address")
    void conversationCopiesTheBeacon() throws Exception {
        takServerRelaysHugo();
        SwitchedOnBeacon beacon = new SwitchedOnBeacon();

        assertTrue(beacon.markActive(HUGO), "so the first message waits for the beacon, as it does for any contact");
        CotEvent copy = lastBeacon();
        assertEquals(HUGO_UID, copy.uid);
        assertEquals(BRIDGE, copy.detailChild("contact").attributeValue("endpoint"));
        assertEquals("HUGO", copy.detailChild("contact").attributeValue("callsign"));
        assertEquals(45.5, copy.lat, 1e-6, "the position is HUGO's, so he does not jump on the map");
        assertEquals(-73.6, copy.lon, 1e-6);
        assertEquals("Cyan", copy.detailChild("__group").attributeValue("name"));
        assertTrue(loopGuard.carriesOurFlowTag(copy), "marked, so the TAK Server relaying it back is not copied again");

        assertFalse(beacon.markActive(HUGO), "once per conversation; the relayed beacons keep it current");
        assertEquals(1, transport.sa.size());
    }

    @Test
    @DisplayName("each relayed beacon during a conversation is re-sent straight after; an echo of the copy is not")
    void followsTheTakServer() throws Exception {
        takServerRelaysHugo();
        SwitchedOnBeacon beacon = new SwitchedOnBeacon();
        beacon.markActive(HUGO);

        CotEvent next = takServerRelaysHugo(1_700_000_060_000L);
        beacon.onRelayedBeacon(next);
        assertEquals(2, transport.sa.size());
        assertEquals(1_700_000_060_000L, lastBeacon().sendTime, "the copy keeps the original's times");

        beacon.onRelayedBeacon(next);
        assertEquals(2, transport.sa.size(), "the same beacon again is our copy coming back");
    }

    @Test
    @DisplayName("deleting the operator stops the copies, and no gone beacon takes HUGO off the map")
    void stopCopying() throws Exception {
        takServerRelaysHugo();
        SwitchedOnBeacon beacon = new SwitchedOnBeacon();
        beacon.markActive(HUGO);
        assertTrue(beacon.isCopying(HUGO_UID));

        assertTrue(beacon.stopCopying(HUGO_UID));
        assertFalse(beacon.isCopying(HUGO_UID));
        assertEquals(1, transport.sa.size(), "nothing is sent on deletion");
        assertFalse(beacon.stopCopying(HUGO_UID), "already stopped");
        assertFalse(beacon.stopCopying(null));
    }

    @Test
    @DisplayName("without a conversation or the user online, relayed beacons are left alone")
    void noConversationNoCopy() {
        CotEvent event = takServerRelaysHugo();
        new SwitchedOnBeacon().onRelayedBeacon(event);
        assertTrue(transport.sa.isEmpty());
    }

    @Test
    @DisplayName("while the user is online, WinTAK can write to HUGO before HUGO has written")
    void onlineUserClaimsTheOperator() throws Exception {
        egress.setOnlineUsers(() -> List.of(new JID("h.ugo@demo-xmpp.example.net/takconvo")));
        CotEvent event = takServerRelaysHugo();
        new SwitchedOnBeacon().onRelayedBeacon(event);

        assertEquals(1, transport.sa.size(), "the relayed beacon is copied though nobody has sent yet");
        assertEquals(BRIDGE, lastBeacon().detailChild("contact").attributeValue("endpoint"));
        assertTrue(transport.chat.isEmpty(), "nothing is sent on the user's behalf");

        GeoChatMessage first = new GeoChatMessage();
        first.chatroom = "HUGO";
        first.chatroomId = HUGO_UID;
        DirectMessageBridge bridge = new DirectMessageBridge(new MeshContactRegistry(), egress, null, null, null);
        assertEquals(HUGO, bridge.addressee(first), "WinTAK's first message reaches the user");
    }

    @Test
    @DisplayName("only a user whose nickname is the operator's callsign claims the operator")
    void otherOnlineUsersDoNotClaim() {
        egress.setOnlineUsers(() -> List.of(OTHER));
        CotEvent event = takServerRelaysHugo();
        new SwitchedOnBeacon().onRelayedBeacon(event);

        assertTrue(transport.sa.isEmpty());
        assertNull(egress.relayedUserFor(HUGO_UID));
    }

    @Test
    @DisplayName("switched off, an online user with the operator's nickname claims nothing")
    void onlineClaimSwitchedOff() {
        egress.setOnlineUsers(() -> List.of(HUGO));
        CotEvent event = takServerRelaysHugo();
        egress.setRelayedIdentities(null);
        new SwitchedOnBeacon().onRelayedBeacon(event);

        assertTrue(transport.sa.isEmpty());
        assertNull(egress.onlineUserFor(HUGO_UID));
    }

    @Test
    @DisplayName("withdrawing everything never sends a stale beacon under the relayed UID")
    void neverWithdrawsTheOperator() throws Exception {
        takServerRelaysHugo();
        SwitchedOnBeacon beacon = new SwitchedOnBeacon();
        beacon.markActive(HUGO);
        transport.sa.clear();

        beacon.withdrawAll();
        assertTrue(transport.sa.isEmpty(), "that would take the real HUGO off WinTAK's map");
    }

    @Test
    @DisplayName("a user announced before the TAK Server relayed them is withdrawn at the next sweep")
    void withdrawnOnceRelayed() throws Exception {
        SwitchedOnBeacon beacon = new SwitchedOnBeacon();
        assertTrue(beacon.markActive(HUGO));
        String ownUid = beacon.contactEvent(HUGO, 180).uid;

        takServerRelaysHugo();
        beacon.beacon();

        CotEvent withdrawal = TakFrame.decode(transport.sa.get(transport.sa.size() - 1)).event();
        assertEquals(ownUid, withdrawal.uid, "the withdrawal names the synthetic contact, not the operator");
        assertEquals(withdrawal.startTime, withdrawal.staleTime);
        assertEquals(0, beacon.stats().announced());
    }

    @Test
    @DisplayName("in TAK protocol 1 the copy still carries the bridge's endpoint and our marker")
    void copySurvivesProtobuf() throws Exception {
        CotEvent copy = MeshContactBeacon.withEndpoint(takServerRelaysHugo(), BRIDGE, "Openfire-SAMessage");
        CotEvent decoded = TakFrame.decode(TakFrame.encode(1, com.igniterealtime.openfire.plugin.samessage.cot.TakMessage.of(copy))).event();

        assertEquals(HUGO_UID, decoded.uid);
        assertEquals(BRIDGE, decoded.detailChild("contact").attributeValue("endpoint"));
        assertEquals("HUGO", decoded.detailChild("contact").attributeValue("callsign"));
        assertEquals(45.5, decoded.lat, 1e-6);
        assertTrue(loopGuard.carriesOurFlowTag(decoded), "the TAK Server's echo of the copy must still be recognised");
    }

    @Test
    @DisplayName("replies work without announcing chatting users: the copy is the TAK Server's beacon, not an announcement")
    void copiesWithAnnouncementsOff() throws Exception {
        takServerRelaysHugo();
        SwitchedOnBeacon beacon = new SwitchedOnBeacon(false);

        assertTrue(beacon.markActive(HUGO));
        assertEquals(BRIDGE, lastBeacon().detailChild("contact").attributeValue("endpoint"));

        beacon.onRelayedBeacon(takServerRelaysHugo(1_700_000_060_000L));
        assertEquals(2, transport.sa.size());

        assertFalse(beacon.markActive(OTHER), "ordinary users are still not announced while it is off");
        assertEquals(2, transport.sa.size());
    }

    @Test
    @DisplayName("a settings save, which withdraws announced users, does not end the conversation as HUGO")
    void survivesASave() {
        takServerRelaysHugo();
        SwitchedOnBeacon beacon = new SwitchedOnBeacon();
        beacon.markActive(HUGO);
        beacon.withdrawAll();

        beacon.onRelayedBeacon(takServerRelaysHugo(1_700_000_060_000L));
        assertEquals(2, transport.sa.size(), "WinTAK's reply must still find the bridge after the save");
    }

    @Test
    @DisplayName("switching sending as relayed operators off stops the copies at the next sweep")
    void stopsWhenSwitchedOff() {
        takServerRelaysHugo();
        SwitchedOnBeacon beacon = new SwitchedOnBeacon();
        beacon.markActive(HUGO);

        egress.setRelayedIdentities(null);
        beacon.beacon();
        int before = transport.sa.size();
        beacon.onRelayedBeacon(takServerRelaysHugo(1_700_000_060_000L));
        assertEquals(before, transport.sa.size());
    }

    /** Records what would go out on each group, and counts as running. */
    private static final class RecordingTransport extends MulticastTransport {
        final List<byte[]> sa = new ArrayList<>();
        final List<byte[]> chat = new ArrayList<>();

        RecordingTransport() {
            super(null);
        }

        @Override
        public boolean send(Channel channel, byte[] payload) {
            (channel == Channel.SA ? sa : chat).add(payload);
            return true;
        }

        @Override
        public boolean isRunning() {
            return true;
        }
    }

    /** The beacon with its switch fixed, so nothing here reads Openfire's properties. */
    private final class SwitchedOnBeacon extends MeshContactBeacon {
        private final boolean announcing;

        SwitchedOnBeacon() {
            this(true);
        }

        SwitchedOnBeacon(boolean announcing) {
            super(transport, negotiator, egress, loopGuard);
            this.announcing = announcing;
            configure("White", "Team Member", 180, 900, "Openfire-SAMessage");
            setUnicastServer(new UnicastCotServer(null) {
                @Override
                public String advertisedEndpoint() {
                    return BRIDGE;
                }
            });
        }

        @Override
        public boolean isEnabled() {
            return announcing;
        }

        @Override
        public boolean roomsEnabled() {
            return false;
        }
    }
}
