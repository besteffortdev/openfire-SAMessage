package com.igniterealtime.openfire.plugin.samessage.bridge;

import com.igniterealtime.openfire.plugin.samessage.RoomBinding;
import com.igniterealtime.openfire.plugin.samessage.RoomBindingStore;
import com.igniterealtime.openfire.plugin.samessage.cot.CotEvent;
import com.igniterealtime.openfire.plugin.samessage.cot.GeoChatMessage;
import com.igniterealtime.openfire.plugin.samessage.cot.TakFrame;
import com.igniterealtime.openfire.plugin.samessage.cot.TakMessage;
import com.igniterealtime.openfire.plugin.samessage.mesh.MeshContact;
import com.igniterealtime.openfire.plugin.samessage.mesh.MeshContactRegistry;
import com.igniterealtime.openfire.plugin.samessage.net.MulticastTransport;
import com.igniterealtime.openfire.plugin.samessage.net.ProtocolNegotiator;
import org.jivesoftware.openfire.XMPPServer;
import org.jivesoftware.openfire.user.User;
import org.jivesoftware.openfire.user.UserManager;
import org.jivesoftware.openfire.user.UserNotFoundException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.xmpp.packet.JID;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * XMPP → mesh: turns a message posted in a bridged MUC room into a GeoChat event on the radio.
 *
 * <h2>How an XMPP user appears to ATAK operators</h2>
 * Under a stable synthetic CoT UID derived from their bare JID, and a callsign that is their MUC
 * nickname in a room and their profile name in a private message — plus a configured suffix, if one
 * is set, so a name on a radio says where it came from. The UID is the identity; the callsign is
 * only what is read, and changing it fragments nothing.
 *
 * <p>Nothing here beacons: a user who only ever posts in a room costs no recurring bandwidth and
 * appears on no map, which is the original bargain and still the common case. Private chat is the
 * exception, and {@link MeshContactBeacon} owns it — ATAK will not open a one-to-one conversation
 * with a UID it has never seen beacon, so users in one are announced for as long as it lasts.
 *
 * <p>The UID is derived deterministically rather than randomly so that it survives plugin reloads
 * and server restarts: ATAK correlates messages, receipts and contacts by UID, and a user whose
 * identity changed every restart would fragment into many contacts in every operator's client.</p>
 */
public class GeoChatEgress {

    private static final Logger Log = LoggerFactory.getLogger(GeoChatEgress.class);

    /** Length of the JID hash in the synthetic UID. 12 hex digits is ample against collisions. */
    private static final int UID_HASH_LENGTH = 12;

    /**
     * Above this many accounts the directory is not walked up front. The opportunistic half of the
     * index still works, so the cost of the cap is that an operator cannot open a conversation with
     * someone who has never spoken — not that anything breaks.
     */
    private static final int MAX_INDEXED_USERS = 5000;

    /** Cap on a callsign built from free-text profile data, suffix included. */
    private static final int MAX_CALLSIGN_LENGTH = 64;

    private final RoomBindingStore bindings;
    private final MeshContactRegistry contacts;
    private final MulticastTransport transport;
    private final ProtocolNegotiator negotiator;
    private final LoopGuard loopGuard;
    private final RateLimiter globalLimiter;

    /** Per-room limiters, created on demand for rooms that set their own cap. */
    private final Map<String, RateLimiter> roomLimiters = new ConcurrentHashMap<>();

    /**
     * Synthetic UID → the XMPP user it stands for: the inverse of {@link #uidFor}, which is a hash
     * and cannot be undone.
     *
     * <p>Needed so a reply typed on a radio can be delivered. It is filled from two directions —
     * eagerly from the account directory, and opportunistically for every user this class mints a
     * UID for — and both use {@link #uidFor} itself, so the two halves cannot disagree about what a
     * user's UID is.</p>
     */
    private final Map<String, JID> byUid = new ConcurrentHashMap<>();

    private volatile String uidPrefix = "OPENFIRE";
    private volatile String flowTag = "Openfire-SAMessage";
    private volatile boolean callsignFromNickname = true;
    private volatile String callsignSuffix = "";
    private volatile java.util.function.Function<JID, String> nicknames = GeoChatEgress::profileNickname;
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

    public void configure(String uidPrefix, String flowTag, String remarksSourcePrefix, int globalRatePerMinute) {
        this.uidPrefix = uidPrefix;
        this.flowTag = flowTag;
        this.remarksSourcePrefix = remarksSourcePrefix;
        this.globalLimiter.setRate(globalRatePerMinute);
    }

    /**
     * Transmits a room message onto the mesh.
     *
     * @param roomJid  the bare room JID the message was posted in
     * @param nickname the sender's MUC nickname, which becomes their ATAK callsign
     * @param senderJid the sender's real bare JID, which seeds their stable CoT UID
     * @param body     the message text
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

        GeoChatMessage message = new GeoChatMessage();
        message.senderUid = uidFor(senderJid, nickname);
        message.senderCallsign = roomCallsignFor(nickname);
        message.chatroom = binding.chatroom;
        message.chatroomId = binding.chatroom;
        message.source = remarksSourcePrefix + "." + message.senderUid;
        message.text = body;
        message.time = System.currentTimeMillis();

        // Team chat is addressed: ATAK expects the recipients it knows about to be named, both as
        // chatgrp members and as marti destinations. Those come from the contacts observed on the
        // segment — a broadcast needs neither, which is also why it is the cheapest thing to send.
        if (!binding.isBroadcast()) {
            for (MeshContact contact : contacts.onTeam(binding.chatroom)) {
                message.memberUids.add(contact.uid);
                message.destinations.add(contact.displayName());
            }
        }

        CotEvent event = message.toCotEvent(flowTag);
        // Remember our own UID before transmitting: on a segment with multicast loopback enabled,
        // or a repeater, the echo can arrive before this method returns.
        loopGuard.remember(event.uid);

        int version = negotiator.negotiatedVersion();
        byte[] payload = TakFrame.encode(version, TakMessage.of(event));
        if (payload.length == 0) {
            droppedTransport.incrementAndGet();
            return false;
        }

        if (!transport.send(MulticastTransport.Channel.CHAT, payload)) {
            droppedTransport.incrementAndGet();
            return false;
        }

        sent.incrementAndGet();
        Log.debug("sent GeoChat to '{}' as {} ({} bytes, protocol v{})",
            binding.chatroom, nickname, payload.length, version);
        return true;
    }

    /**
     * Transmits a one-to-one message to a single operator as a directed GeoChat.
     *
     * <p>ATAK files a private conversation under the <em>other</em> party's callsign, which is why
     * the chatroom is the recipient's name rather than anything of ours: a reply then comes back
     * under our callsign, correlated by the pair of UIDs in {@code chatgrp}, and lands as a reply
     * to this conversation instead of opening a second one.</p>
     *
     * <p>Only the server-wide limit applies. The per-room caps exist to stop one busy room
     * saturating the link; a direct message belongs to no room, and the global limit is what keeps
     * the total bounded either way.</p>
     */
    public boolean sendDirect(JID senderJid, String recipientUid, String recipientCallsign, String body) {
        if (body == null || body.isBlank()) return false;
        if (recipientCallsign == null || recipientCallsign.isBlank()) return false;

        if (!globalLimiter.tryAcquire()) {
            droppedRate.incrementAndGet();
            Log.warn("rate limit reached; dropping direct message from {} to {}",
                senderJid, recipientCallsign);
            return false;
        }

        String callsign = callsignFor(senderJid);
        GeoChatMessage message = directMessage(uidFor(senderJid, callsign), callsign,
            recipientUid, recipientCallsign, body, remarksSourcePrefix);

        CotEvent event = message.toCotEvent(flowTag);
        loopGuard.remember(event.uid);

        int version = negotiator.negotiatedVersion();
        byte[] payload = TakFrame.encode(version, TakMessage.of(event));
        if (payload.length == 0 || !transport.send(MulticastTransport.Channel.CHAT, payload)) {
            droppedTransport.incrementAndGet();
            return false;
        }

        sent.incrementAndGet();
        Log.debug("sent a direct GeoChat from {} to {} ({} bytes)",
            callsign, recipientCallsign, payload.length);
        return true;
    }

    /**
     * Builds the GeoChat that carries a private message to one operator.
     *
     * <p>Three things make it private rather than a broadcast that happens to name someone, and all
     * three are needed: {@code chatroom} is the recipient's callsign, so ATAK files it as a
     * conversation with that person rather than in a room; {@code chatgrp} names both parties by
     * UID, which is what correlates a reply with this thread; and {@code marti/dest} addresses it,
     * which is what stops every other client on the segment displaying it.</p>
     */
    static GeoChatMessage directMessage(String senderUid, String senderCallsign,
                                        String recipientUid, String recipientCallsign,
                                        String body, String remarksSourcePrefix) {
        GeoChatMessage message = new GeoChatMessage();
        message.senderUid = senderUid;
        message.senderCallsign = senderCallsign;
        message.chatroom = recipientCallsign;
        // The conversation is identified by the other party's UID where there is one. Falling back
        // to the callsign keeps a contact we have only ever heard by name addressable, at the cost
        // of a thread that will not merge with the UID-keyed one if the UID turns up later.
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
     * The callsign an XMPP user appears under when they message an operator directly.
     *
     * <p>Their profile name where they have one, so an operator reads "Simon Gagnon" rather than
     * "demo-user", falling back to the account name where they do not. A configured suffix is
     * appended to whichever was used — {@code -mesh} being the point of it, marking at a glance
     * which entries in a contact list are people at a keyboard rather than radios in the field.</p>
     *
     * <p>Display only. ATAK correlates contacts by UID and {@link #uidFor} hashes the bare JID, so
     * renaming a profile changes what operators see and nothing else: conversations in progress
     * survive it, and two users who happen to share a profile name stay two distinct contacts.</p>
     */
    // Instance rather than static, and package-private rather than private: MeshContactBeacon must
    // announce a contact under exactly the callsign a private message will carry, and the only way
    // to guarantee that is for both to come from this one method on this one object.
    String callsignFor(JID senderJid) {
        return decorate(baseCallsignFor(senderJid));
    }

    /**
     * A room message's callsign: the nickname the sender chose in that room, carrying the same
     * suffix as everything else.
     *
     * <p>The nickname is kept rather than replaced by the profile name — it is already a name the
     * person picked, and it is what the room shows. Only the suffix applies, because the suffix
     * marks where a message came from, and marking direct messages alone would leave one person
     * appearing under two different names on the same radio.</p>
     */
    String roomCallsignFor(String nickname) {
        String cleaned = clean(nickname);
        return decorate(cleaned == null ? "openfire" : cleaned);
    }

    /** The undecorated name: profile first, account name second, and a constant as a last resort. */
    private String baseCallsignFor(JID senderJid) {
        if (senderJid == null || senderJid.getNode() == null || senderJid.getNode().isBlank()) {
            return "openfire";
        }
        if (callsignFromNickname) {
            String nickname = clean(lookUpNickname(senderJid));
            if (nickname != null) return nickname;
        }
        return senderJid.getNode();
    }

    /**
     * Appends the configured suffix, if there is one.
     *
     * <p>Whitespace is flattened but a <em>leading</em> space is kept, because " (mesh)" is as
     * reasonable a thing to want as "-mesh" and stripping it would silently produce
     * "Simon Gagnon(mesh)". The cap is applied after joining, so a long name plus a suffix cannot
     * add up to more than a callsign is allowed to be.</p>
     */
    private String decorate(String callsign) {
        String suffix = callsignSuffix == null ? ""
            : callsignSuffix.replaceAll("[\\p{Cntrl}]", " ").replaceAll("\\s+", " ");
        if (suffix.isBlank()) return callsign;

        String combined = (callsign + suffix).stripTrailing();
        return combined.length() > MAX_CALLSIGN_LENGTH
            ? combined.substring(0, MAX_CALLSIGN_LENGTH).stripTrailing()
            : combined;
    }

    /**
     * Chooses the callsign style. Injected rather than read from
     * {@link com.igniterealtime.openfire.plugin.samessage.SAMessageProperties} at the point of use,
     * because a {@code SystemProperty} read needs a running server and that would put the one method
     * the beacon and the message path must agree on beyond the reach of a unit test.
     */
    public void configureCallsigns(boolean fromNickname, String suffix) {
        this.callsignFromNickname = fromNickname;
        this.callsignSuffix = suffix;
    }

    /** Swapped in tests; {@link UserManager} needs a live server, and callsigns must stay testable. */
    void setNicknameSource(java.util.function.Function<JID, String> nicknames) {
        this.nicknames = nicknames;
    }

    /**
     * The profile name behind a JID, or null if there is none to be had.
     *
     * <p>Guarded here rather than inside the lookup so the guarantee holds for any source, the
     * injected ones included: this decides a display name, the caller has a correct fallback, and a
     * directory that is slow, unreachable or simply has no such user must not be able to stop a
     * message reaching the radio.</p>
     */
    private String lookUpNickname(JID user) {
        try {
            return nicknames.apply(user);
        } catch (Exception directoryTrouble) {
            Log.debug("no profile name for {}, using the account name: {}", user, directoryTrouble.toString());
            return null;
        }
    }

    /**
     * The default source: the account's display name as Openfire holds it.
     *
     * <p>A JID with no account behind it is ordinary rather than exceptional — a component address,
     * or a user removed since they last spoke — so it reads as "no profile name" and the account
     * name is used.</p>
     */
    private static String profileNickname(JID user) {
        try {
            User account = UserManager.getInstance().getUser(user.getNode());
            return account == null ? null : account.getName();
        } catch (UserNotFoundException noSuchAccount) {
            return null;
        }
    }

    /**
     * Trims a name to something a callsign can be, or null if nothing is left.
     *
     * <p>Profile names are free text and go onto a shared radio segment inside an XML attribute, so
     * control characters and runs of whitespace are flattened and the result is capped. The cap is
     * generous: it exists to stop a pathological name, not to enforce a house style.</p>
     */
    private static String clean(String raw) {
        if (raw == null) return null;
        String cleaned = raw.replaceAll("[\\p{Cntrl}]", " ").replaceAll("\\s+", " ").strip();
        if (cleaned.isEmpty()) return null;
        return cleaned.length() > MAX_CALLSIGN_LENGTH ? cleaned.substring(0, MAX_CALLSIGN_LENGTH).strip() : cleaned;
    }

    // ── finding the XMPP user behind a synthetic UID ────────────────────────────

    /**
     * Learns the accounts on this server, so an operator can start a conversation with someone who
     * has not spoken on the mesh yet.
     *
     * <p>Skipped on a large directory. An LDAP-backed server can enumerate slowly enough to matter
     * during plugin start-up, and the cost of skipping is small and self-correcting: the index
     * still fills in for anyone who sends a message.</p>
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
        } catch (Exception e) {
            Log.warn("could not index accounts for direct messages from the mesh: {}", e.getMessage());
        }
    }

    /** The XMPP user a synthetic UID stands for, or null if it is not one of ours. */
    public JID userFor(String syntheticUid) {
        if (syntheticUid == null) return null;
        return byUid.get(syntheticUid);
    }

    /** Whether a UID was minted by this bridge — true even for a user we cannot resolve. */
    public boolean isOurUid(String uid) {
        return uid != null && uid.startsWith(uidPrefix + ".");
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
     * The stable CoT UID for an XMPP user: {@code <prefix>.<12 hex of sha-256(bare JID)>}.
     *
     * <p>Derived from the JID rather than the nickname because the nickname is per-room and can
     * change, while ATAK expects a contact UID to be durable. Hashed rather than embedded so that
     * account names are not broadcast in clear over a shared radio segment — the callsign is the
     * part meant to be human-readable.</p>
     */
    String uidFor(JID senderJid, String nickname) {
        String seed = senderJid != null ? senderJid.toBareJID() : "nick:" + nickname;
        String uid;
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(seed.getBytes(StandardCharsets.UTF_8));
            String hex = HexFormat.of().formatHex(digest).substring(0, UID_HASH_LENGTH);
            uid = uidPrefix + "." + hex;
        } catch (NoSuchAlgorithmException e) {
            // SHA-256 is mandated by the Java platform; if it is genuinely missing, a readable
            // fallback beats failing to deliver the message.
            uid = uidPrefix + "." + Integer.toHexString(seed.hashCode());
        }
        // Recorded here rather than at the call sites so that every UID this bridge puts on the
        // air is one a reply can be routed back through — there is no path that mints one without
        // passing through this method.
        if (senderJid != null) byUid.put(uid, senderJid.asBareJID());
        return uid;
    }

    public Stats stats() {
        return new Stats(sent.get(), droppedRate.get(), droppedTransport.get(), globalLimiter.rate());
    }

    public record Stats(long sent, long droppedRateLimited, long droppedTransport, int ratePerMinute) {
    }
}
