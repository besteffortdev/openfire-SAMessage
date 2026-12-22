package com.igniterealtime.openfire.plugin.samessage.bridge;

import com.igniterealtime.openfire.plugin.samessage.LogSafe;
import com.igniterealtime.openfire.plugin.samessage.RoomBinding;
import com.igniterealtime.openfire.plugin.samessage.RoomBindingStore;
import com.igniterealtime.openfire.plugin.samessage.Sha256;
import com.igniterealtime.openfire.plugin.samessage.cot.CotEvent;
import com.igniterealtime.openfire.plugin.samessage.cot.GeoChatMessage;
import com.igniterealtime.openfire.plugin.samessage.cot.GeoChatReceipt;
import com.igniterealtime.openfire.plugin.samessage.cot.TakFrame;
import com.igniterealtime.openfire.plugin.samessage.cot.TakMessage;
import com.igniterealtime.openfire.plugin.samessage.mesh.MeshContact;
import com.igniterealtime.openfire.plugin.samessage.mesh.MeshContactRegistry;
import com.igniterealtime.openfire.plugin.samessage.mesh.RelayedIdentities;
import com.igniterealtime.openfire.plugin.samessage.net.MulticastTransport;
import com.igniterealtime.openfire.plugin.samessage.net.ProtocolNegotiator;
import org.jivesoftware.openfire.XMPPServer;
import org.jivesoftware.openfire.pep.PEPService;
import org.jivesoftware.openfire.pubsub.LeafNode;
import org.jivesoftware.openfire.pubsub.Node;
import org.jivesoftware.openfire.pubsub.PublishedItem;
import org.jivesoftware.openfire.user.User;
import org.jivesoftware.openfire.user.UserManager;
import org.jivesoftware.openfire.vcard.VCardManager;
import org.dom4j.Element;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.xmpp.packet.JID;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * XMPP → mesh: turns room messages and one-to-one messages into GeoChat on the radio. Each XMPP
 * user appears to ATAK under a stable synthetic UID derived from their bare JID, and is resolved
 * back from that UID when an operator replies; or, when their nickname matches an operator a TAK
 * Server relays onto the mesh, under that operator's own UID and callsign.
 */
public class GeoChatEgress {

    private static final Logger Log = LoggerFactory.getLogger(GeoChatEgress.class);

    /** Length of the JID hash in the synthetic UID. 12 hex digits is ample against collisions. */
    private static final int UID_HASH_LENGTH = 12;

    /** Above this many accounts the directory is not indexed up front; users are still indexed as they speak. */
    private static final int MAX_INDEXED_USERS = 5000;

    private final RoomBindingStore bindings;
    private final MeshContactRegistry contacts;
    private final MulticastTransport transport;
    private final ProtocolNegotiator negotiator;
    private final LoopGuard loopGuard;
    private final RateLimiter globalLimiter;

    /** Per-room limiters, created on demand for rooms that set their own cap. */
    private final Map<String, RateLimiter> roomLimiters = new ConcurrentHashMap<>();

    /** Synthetic UID → the XMPP user it stands for; the inverse of {@link #uidFor}, which is a hash. */
    private final Map<String, JID> byUid = new ConcurrentHashMap<>();

    /** Where transmitted messages wait for their receipts; null until delivery assurance is wired up. */
    private volatile MeshRetryQueue retries;

    /** Identities relayed onto the mesh by a TAK Server; null while sending as them is switched off. */
    private volatile RelayedIdentities relayed;

    /** A user's nickname, matched against relayed callsigns; replaced in tests. */
    private volatile Function<JID, String> nicknames = GeoChatEgress::nicknameOf;

    /** Bare JID → the relayed UID last used for them, so a change of identity is logged once. */
    private final Map<JID, String> sendingAs = new ConcurrentHashMap<>();

    /** Relayed UID → the user who last sent as that operator, so a reply to it reaches them. */
    private final Map<String, JID> relayedUsers = new ConcurrentHashMap<>();

    /** How long a snapshot of online users' nicknames is trusted before it is read again. */
    static final long ONLINE_NICKNAMES_MILLIS = 30_000;

    /** Who is signed in here now; supplied by the manager, which can see sessions. */
    private volatile Supplier<Collection<JID>> onlineUsers = List::of;

    /** Lower-cased nickname → the online user who has it, as of {@link #onlineNicknamesAt}. */
    private volatile Map<String, JID> onlineNicknames = Map.of();
    private volatile long onlineNicknamesAt = Long.MIN_VALUE;

    private volatile String uidPrefix = "OPENFIRE";
    private volatile String flowTag = "Openfire-SAMessage";
    private volatile String remarksSourcePrefix = "BAO.F.ATAK";

    private final AtomicLong sent = new AtomicLong();
    private final AtomicLong droppedRate = new AtomicLong();
    private final AtomicLong droppedTransport = new AtomicLong();

    public GeoChatEgress(RoomBindingStore bindings, MeshContactRegistry contacts,
                         MulticastTransport transport, ProtocolNegotiator negotiator,
                         LoopGuard loopGuard, int globalRatePerMinute) {
        this.bindings = bindings;
        this.contacts = contacts;
        this.transport = transport;
        this.negotiator = negotiator;
        this.loopGuard = loopGuard;
        this.globalLimiter = new RateLimiter(globalRatePerMinute);
    }

    public void setRetryQueue(MeshRetryQueue retries) {
        this.retries = retries;
    }

    /** Sends users whose nickname matches a relayed callsign under that identity; null switches it off. */
    public void setRelayedIdentities(RelayedIdentities relayed) {
        this.relayed = relayed;
        if (relayed == null) {
            sendingAs.clear();
            relayedUsers.clear();
        }
    }

    /**
     * Drops the link between a relayed operator and the user who sends as them, when the operator is
     * deleted from the admin console. Nicknames are read afresh when the operator is next heard.
     */
    public void forgetRelayed(String uid) {
        if (uid == null) return;
        relayedUsers.remove(uid);
        sendingAs.values().removeIf(uid::equals);
        onlineNicknamesAt = Long.MIN_VALUE;
    }

    /** Whether users may send as relayed operators at the moment. */
    boolean relayedEnabled() {
        return relayed != null;
    }

    /** Who is signed in now, so an operator can write to a user before that user has written. */
    public void setOnlineUsers(Supplier<Collection<JID>> onlineUsers) {
        this.onlineUsers = onlineUsers == null ? List::of : onlineUsers;
        onlineNicknamesAt = Long.MIN_VALUE;
    }

    void setNicknameSource(Function<JID, String> nicknames) {
        this.nicknames = nicknames;
        onlineNicknamesAt = Long.MIN_VALUE;
    }

    public void configure(String uidPrefix, String flowTag, String remarksSourcePrefix, int globalRatePerMinute) {
        this.uidPrefix = uidPrefix;
        this.flowTag = flowTag;
        this.remarksSourcePrefix = remarksSourcePrefix;
        this.globalLimiter.setRate(globalRatePerMinute);
    }

    /**
     * Transmits a room message onto the mesh.
     *
     * @param nickname  the sender's MUC nickname, which becomes their ATAK callsign
     * @param senderJid the sender's real JID, which seeds their stable CoT UID
     * @return true if a datagram was transmitted
     */
    public boolean send(String roomJid, String nickname, JID senderJid, String body) {
        if (body == null || body.isBlank()) return false;

        RoomBinding binding = bindings.forRoom(roomJid);
        if (binding == null || !binding.egressActive()) return false;

        if (!permitted(binding)) {
            droppedRate.incrementAndGet();
            Log.warn("rate limit reached for {}; dropping outbound message from {}", roomJid, nickname);
            return false;
        }

        Sender sender = senderFor(senderJid, nickname);
        GeoChatMessage message = new GeoChatMessage();
        message.senderUid = sender.uid();
        message.senderCallsign = sender.callsign();
        message.chatroom = binding.chatroom;
        message.chatroomId = binding.chatroom;
        message.source = remarksSourcePrefix + "." + message.senderUid;
        message.text = body;
        message.time = System.currentTimeMillis();

        // Team chat names its recipients, as chatgrp members and marti destinations; a broadcast names none.
        if (!binding.isBroadcast()) {
            for (MeshContact contact : contacts.onTeam(binding.chatroom)) {
                message.memberUids.add(contact.uid);
                message.destinations.add(contact.displayName());
            }
        }
        if (!transmit(message)) return false;
        MeshRetryQueue queue = retries;
        if (queue != null) queue.trackRoom(message);
        return true;
    }

    /**
     * Transmits a one-to-one message to a single operator as a directed GeoChat. Only the
     * server-wide rate limit applies, since the message belongs to no room.
     */
    public boolean sendDirect(JID senderJid, String recipientUid, String recipientCallsign, String body) {
        return sendDirectMessage(senderJid, recipientUid, recipientCallsign, body) != null;
    }

    /** As {@link #sendDirect}, returning the message transmitted, or null if it did not leave. */
    public GeoChatMessage sendDirectMessage(JID senderJid, String recipientUid, String recipientCallsign,
                                            String body) {
        if (body == null || body.isBlank()) return null;
        if (recipientCallsign == null || recipientCallsign.isBlank()) return null;

        if (!globalLimiter.tryAcquire()) {
            droppedRate.incrementAndGet();
            Log.warn("rate limit reached; dropping direct message from {} to {}",
                senderJid, LogSafe.text(recipientCallsign));
            return null;
        }

        Sender sender = senderFor(senderJid, callsignFor(senderJid));
        GeoChatMessage message = directMessage(sender.uid(), sender.callsign(),
            recipientUid, recipientCallsign, body, remarksSourcePrefix);
        return transmit(message) ? message : null;
    }

    /**
     * Moves a one-to-one message from its writer's synthetic identity to their relayed operator, if a
     * TAK Server has relayed one since it was first sent. The message id is kept, so the recipient's
     * receipts still match it. Never the other way, nor to a second operator: the recipient may have
     * the message from the first one already, and would see it again from somebody else.
     *
     * @return true if the message changed sender
     */
    public boolean refreshSender(GeoChatMessage message, JID writer) {
        if (message == null || writer == null) return false;
        String callsign = callsignFor(writer);
        if (!uidFor(writer, callsign).equals(message.senderUid)) return false;
        Sender now = senderFor(writer, callsign);
        if (!now.relayed()) return false;
        Log.info("message {} to {} goes again as {}, the identity {} has on the mesh now",
            LogSafe.text(message.messageId), LogSafe.text(message.chatroom), LogSafe.text(now.callsign()),
            writer.asBareJID());
        message.senderUid = now.uid();
        message.senderCallsign = now.callsign();
        message.source = remarksSourcePrefix + "." + now.uid();
        return true;
    }

    /**
     * Sends a message again exactly as first sent, so a client that already has it sees the same
     * event. Retransmits yield to the rate limit rather than displace new messages.
     */
    public boolean retransmit(GeoChatMessage message) {
        if (!globalLimiter.tryAcquire()) return false;
        return transmit(message);
    }

    /** Transmits a delivery or read receipt for an operator's message; receipts are not rate limited. */
    public boolean transmitReceipt(GeoChatReceipt receipt) {
        CotEvent event = receipt.toCotEvent(flowTag);
        return transmitEvent(event, "receipt " + receipt.kind + " to " + LogSafe.text(receipt.recipientCallsign));
    }

    /** Encodes a message at the negotiated version and sends it on the GeoChat group; true if it left. */
    private boolean transmit(GeoChatMessage message) {
        boolean sentOk = transmitEvent(message.toCotEvent(flowTag),
            "GeoChat from " + message.senderCallsign + " to '" + LogSafe.text(message.chatroom) + "'");
        if (sentOk) sent.incrementAndGet();
        return sentOk;
    }

    private boolean transmitEvent(CotEvent event, String what) {
        // Before transmitting: with loopback or a repeater, the echo can arrive before send returns.
        loopGuard.remember(event.uid);

        int version = negotiator.negotiatedVersion();
        byte[] payload = TakFrame.encode(version, TakMessage.of(event));
        if (payload.length == 0 || !transport.send(MulticastTransport.Channel.CHAT, payload)) {
            droppedTransport.incrementAndGet();
            return false;
        }
        Log.debug("sent {} ({} bytes, protocol v{})", what, payload.length, version);
        return true;
    }

    /**
     * Builds the GeoChat that carries a private message to one operator. It is private because the
     * chatroom is the recipient's callsign, {@code chatgrp} names both parties and {@code marti/dest}
     * addresses it; ATAK needs all three.
     */
    static GeoChatMessage directMessage(String senderUid, String senderCallsign,
                                        String recipientUid, String recipientCallsign,
                                        String body, String remarksSourcePrefix) {
        GeoChatMessage message = new GeoChatMessage();
        message.senderUid = senderUid;
        message.senderCallsign = senderCallsign;
        message.chatroom = recipientCallsign;
        // Keyed by the recipient's UID where known; a callsign-only contact stays addressable.
        message.chatroomId = recipientUid == null || recipientUid.isBlank()
            ? recipientCallsign : recipientUid;
        message.source = remarksSourcePrefix + "." + senderUid;
        message.text = body;
        message.time = System.currentTimeMillis();
        if (recipientUid != null && !recipientUid.isBlank()) message.memberUids.add(recipientUid);
        message.destinations.add(recipientCallsign);
        return message;
    }

    /**
     * The callsign an XMPP user has in a direct message: their account name, since there is no room
     * nickname to borrow. Shared with {@link MeshContactBeacon} so the beacon and the message match.
     */
    static String callsignFor(JID senderJid) {
        if (senderJid == null || senderJid.getNode() == null || senderJid.getNode().isBlank()) {
            return "openfire";
        }
        return senderJid.getNode();
    }

    /**
     * Learns the accounts on this server, so an operator can start a conversation with someone who
     * has not spoken on the mesh yet. Skipped on a large directory, where enumerating is slow.
     */
    public void indexUsers() {
        try {
            UserManager users = UserManager.getInstance();
            int count = users.getUserCount();
            if (count > MAX_INDEXED_USERS) {
                Log.info("{} accounts is too many to index up front; mesh operators will be able "
                    + "to reply to XMPP users, but not to open a conversation first", count);
                return;
            }
            for (User user : users.getUsers()) {
                JID jid = XMPPServer.getInstance().createJID(user.getUsername(), null);
                byUid.put(uidFor(jid, user.getUsername()), jid.asBareJID());
            }
            Log.debug("indexed {} account(s) for direct messages from the mesh", byUid.size());
        } catch (RuntimeException e) {
            // Users are still indexed as they speak, so this only delays who can be messaged first.
            Log.warn("could not index accounts for direct messages from the mesh", e);
        }
    }

    /** The XMPP user a synthetic UID stands for, or null if it is not one of ours. */
    public JID userFor(String syntheticUid) {
        if (syntheticUid == null) return null;
        return byUid.get(syntheticUid);
    }

    /**
     * The XMPP user who sends as this relayed operator, whose replies the bridge's copy of the
     * operator's beacon brings here; null if none, or while sending as relayed operators is off.
     */
    public JID relayedUserFor(String uid) {
        if (uid == null || relayed == null) return null;
        return relayedUsers.get(uid);
    }

    private boolean permitted(RoomBinding binding) {
        if (!globalLimiter.tryAcquire()) return false;
        if (binding.egressMaxPerMinute <= 0) return true;

        RateLimiter roomLimiter = roomLimiters.compute(binding.roomJid, (jid, existing) -> {
            if (existing == null) return new RateLimiter(binding.egressMaxPerMinute);
            // Pick up an admin's edit without having to restart the bridge.
            if (existing.rate() != binding.egressMaxPerMinute) existing.setRate(binding.egressMaxPerMinute);
            return existing;
        });
        return roomLimiter.tryAcquire();
    }

    /**
     * The online user whose nickname is this relayed operator's callsign, recorded so the operator's
     * messages reach them even before they have written; null if no such user is online, or while
     * sending as relayed operators is off.
     */
    public JID onlineUserFor(String uid) {
        RelayedIdentities table = relayed;
        RelayedIdentities.Identity identity = table == null || uid == null ? null : table.byUid(uid);
        if (identity == null) return null;
        JID user = onlineNicknames().get(identity.callsign().toLowerCase(Locale.ROOT));
        if (user == null) return null;
        // The rule for sending applies: of two devices with one callsign, the one heard last is theirs.
        RelayedIdentities.Identity current = table.find(identity.callsign());
        if (current == null || !uid.equals(current.uid())) return null;
        if (!user.equals(relayedUsers.put(uid, user))) {
            Log.info("{} is online with the nickname of the relayed operator {}: the operator's messages reach them",
                user, identity);
        }
        return user;
    }

    /** Online users by lower-cased nickname, read again once the last snapshot is too old. */
    private Map<String, JID> onlineNicknames() {
        long now = System.currentTimeMillis();
        if (onlineNicknamesAt != Long.MIN_VALUE && now - onlineNicknamesAt < ONLINE_NICKNAMES_MILLIS) {
            return onlineNicknames;
        }
        Map<String, JID> byNickname = new HashMap<>();
        for (JID user : onlineUsers.get()) {
            if (user == null || user.getNode() == null) continue;
            JID bare = user.asBareJID();
            String nickname = nicknames.apply(bare);
            if (nickname != null && !nickname.isBlank()) {
                byNickname.putIfAbsent(nickname.strip().toLowerCase(Locale.ROOT), bare);
            }
        }
        onlineNicknames = byNickname;
        onlineNicknamesAt = now;
        return byNickname;
    }

    /** The identity a message goes out under; relayed when it is a TAK Server's operator's own. */
    record Sender(String uid, String callsign, boolean relayed) {
    }

    /**
     * Who a user's message comes from on the mesh. Their own operator identity when a TAK Server
     * relays an operator whose callsign is the user's nickname; otherwise their synthetic UID, under
     * the callsign given.
     */
    Sender senderFor(JID senderJid, String callsign) {
        RelayedIdentities.Identity identity = relayedIdentityOf(senderJid);
        if (identity != null) return new Sender(identity.uid(), identity.callsign(), true);
        return new Sender(uidFor(senderJid, callsign), callsign, false);
    }

    /** Whether this user's messages go out under a relayed operator's identity right now. */
    public boolean sendsAsRelayed(JID user) {
        return relayedIdentityOf(user) != null;
    }

    /** The relayed operator this user sends as right now, or null. */
    RelayedIdentities.Identity relayedIdentityOf(JID user) {
        RelayedIdentities table = relayed;
        if (table == null || user == null) return null;
        JID bare = user.asBareJID();
        RelayedIdentities.Identity identity = table.find(nicknames.apply(bare));
        String uid = identity == null ? null : identity.uid();
        if (uid != null) relayedUsers.put(uid, bare);
        String previous = uid == null ? sendingAs.remove(bare) : sendingAs.put(bare, uid);
        if (uid != null && !uid.equals(previous)) {
            Log.info("{} sends to the mesh as the relayed operator {}", bare, identity);
        } else if (uid == null && previous != null) {
            Log.info("{} sends to the mesh under their own identity again: no relayed operator matches", bare);
        }
        return identity;
    }

    /** The PEP node a client publishes its user's chosen nickname to (XEP-0172). */
    private static final String NICK_NODE = "http://jabber.org/protocol/nick";

    /**
     * A local user's nickname: the one their client published (XEP-0172), which Conversations and
     * TAKconvo set, else their vCard NICKNAME; null if neither.
     */
    static String nicknameOf(JID user) {
        if (user == null || user.getNode() == null) return null;
        try {
            if (!XMPPServer.getInstance().isLocal(user)) return null;
        } catch (RuntimeException e) {
            return null;
        }
        String published = publishedNickname(user);
        return published != null ? published : vcardNickname(user);
    }

    /** The nickname in the user's own PEP {@value #NICK_NODE} node, or null. */
    static String publishedNickname(JID user) {
        try {
            PEPService pep = XMPPServer.getInstance().getIQPEPHandler().getServiceManager()
                .getPEPService(user.asBareJID(), false);
            Node node = pep == null ? null : pep.getNode(NICK_NODE);
            if (!(node instanceof LeafNode leaf)) return null;
            PublishedItem item = leaf.getLastPublishedItem();
            Element nick = item == null ? null : item.getPayload();
            String text = nick == null ? null : nick.getTextTrim();
            return text == null || text.isEmpty() ? null : text;
        } catch (RuntimeException e) {
            Log.debug("could not read the published nickname of {}", user, e);
            return null;
        }
    }

    /** A local user's vCard NICKNAME; null if none. */
    static String vcardNickname(JID user) {
        try {
            String nickname = VCardManager.getInstance().getVCardProperty(JID.unescapeNode(user.getNode()), "NICKNAME");
            return nickname == null || nickname.isBlank() ? null : nickname.strip();
        } catch (RuntimeException e) {
            // The vCard provider may be LDAP; a lookup failure only means the synthetic identity is used.
            Log.debug("could not read the vCard nickname of {}", user, e);
            return null;
        }
    }

    /**
     * The stable CoT UID for an XMPP user, {@code <prefix>.<12 hex of sha-256(bare JID)>}, recorded so
     * a reply can be routed back. Hashed so account names are not broadcast in clear.
     */
    String uidFor(JID senderJid, String nickname) {
        String seed = senderJid != null ? senderJid.toBareJID() : "nick:" + nickname;
        String uid = uidPrefix + "." + Sha256.hexPrefix(seed, UID_HASH_LENGTH);
        if (senderJid != null) byUid.put(uid, senderJid.asBareJID());
        return uid;
    }

    public Stats stats() {
        return new Stats(sent.get(), droppedRate.get(), droppedTransport.get(), globalLimiter.rate());
    }

    public record Stats(long sent, long droppedRateLimited, long droppedTransport, int ratePerMinute) {
    }
}
