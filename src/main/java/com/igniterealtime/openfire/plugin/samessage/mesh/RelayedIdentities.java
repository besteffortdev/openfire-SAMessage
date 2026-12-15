package com.igniterealtime.openfire.plugin.samessage.mesh;

import com.igniterealtime.openfire.plugin.samessage.LogSafe;
import com.igniterealtime.openfire.plugin.samessage.cot.CotEvent;
import org.dom4j.Element;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import java.util.function.Predicate;

/**
 * The callsigns and UIDs of operators whom a TAK Server relays onto the mesh, learned from the
 * beacons of ignored senders. An XMPP user whose nickname matches one sends under that identity,
 * so the mesh sees one operator rather than two. Held in memory only.
 */
public class RelayedIdentities {

    private static final Logger Log = LoggerFactory.getLogger(RelayedIdentities.class);

    /** Most identities held; past that, newcomers are not learned. */
    static final int MAX_IDENTITIES = 1000;

    /** How long an identity stays usable after its last beacon: ATAK keeps a stale contact for a day. */
    static final long RETAIN_MILLIS = 24 * 60 * 60 * 1000L;

    /**
     * One relayed operator: the identity their own client beacons, the server that relayed it, and
     * that beacon, which the bridge re-sends with itself as the reply address.
     */
    public record Identity(String uid, String callsign, InetAddress source, long lastHeard, CotEvent beacon) {

        @Override
        public String toString() {
            return LogSafe.text(callsign) + " (" + LogSafe.text(uid) + ")";
        }
    }

    private final Map<String, Identity> byUid = new ConcurrentHashMap<>();
    private final LongSupplier clock;

    public RelayedIdentities() {
        this(System::currentTimeMillis);
    }

    RelayedIdentities(LongSupplier clock) {
        this.clock = clock;
    }

    /**
     * Learns the identity in a relayed beacon. Anything without a UID and a callsign is skipped.
     *
     * @param source the server that relayed it
     * @return true if the beacon was learned
     */
    public boolean observe(CotEvent event, InetAddress source) {
        if (event == null || !event.isSituationalAwareness()) return false;
        if (event.uid == null || event.uid.isBlank()) return false;
        Element contact = event.detailChild("contact");
        String callsign = contact == null ? null : contact.attributeValue("callsign");
        if (callsign == null || callsign.isBlank()) return false;

        long now = clock.getAsLong();
        Identity fresh = new Identity(event.uid, callsign.strip(), source, now, event);
        Identity previous = byUid.get(event.uid);
        if (previous == null) {
            expire(now);
            if (byUid.size() >= MAX_IDENTITIES) return false;
            Log.info("learned the relayed identity {} from {}", fresh, source == null ? "?" : source.getHostAddress());
        } else if (!previous.callsign().equals(fresh.callsign())) {
            Log.info("the relayed identity {} is now called {}", previous, LogSafe.text(fresh.callsign()));
        }
        byUid.put(event.uid, fresh);
        return true;
    }

    /**
     * The identity whose callsign is this nickname, ignoring case, or null. If two UIDs share the
     * callsign, the one heard most recently wins, as it would on an ATAK map.
     */
    public Identity find(String nickname) {
        if (nickname == null || nickname.isBlank()) return null;
        String wanted = nickname.strip().toLowerCase(Locale.ROOT);
        long oldest = clock.getAsLong() - RETAIN_MILLIS;
        Identity best = null;
        for (Identity identity : byUid.values()) {
            if (identity.lastHeard() < oldest) continue;
            if (!identity.callsign().toLowerCase(Locale.ROOT).equals(wanted)) continue;
            if (best == null || identity.lastHeard() > best.lastHeard()) best = identity;
        }
        return best;
    }

    /** The identity with this UID, or null; for an operator's latest beacon. */
    public Identity byUid(String uid) {
        if (uid == null) return null;
        Identity identity = byUid.get(uid);
        return identity == null || identity.lastHeard() < clock.getAsLong() - RETAIN_MILLIS ? null : identity;
    }

    /** Forgets identities relayed by servers that no longer qualify, e.g. after the ignore list changed. */
    public int retainFrom(Predicate<InetAddress> stillRelayed) {
        int before = byUid.size();
        byUid.values().removeIf(i -> i.source() == null || !stillRelayed.test(i.source()));
        return before - byUid.size();
    }

    public void clear() {
        byUid.clear();
    }

    /**
     * Forgets one identity, from the admin console. It is learned again the next time a TAK Server
     * relays its beacon.
     *
     * @return the identity forgotten, or null if none had this UID
     */
    public Identity forget(String uid) {
        if (uid == null) return null;
        Identity gone = byUid.remove(uid);
        if (gone != null) Log.info("forgot the relayed identity {}", gone);
        return gone;
    }

    /** Every identity still usable, most recently heard first, for the admin console. */
    public List<Identity> all() {
        expire(clock.getAsLong());
        List<Identity> all = new ArrayList<>(byUid.values());
        all.sort(Comparator.comparingLong(Identity::lastHeard).reversed());
        return all;
    }

    private void expire(long now) {
        long oldest = now - RETAIN_MILLIS;
        byUid.values().removeIf(i -> i.lastHeard() < oldest);
    }
}
