package com.igniterealtime.openfire.plugin.samessage.bridge;

import com.igniterealtime.openfire.plugin.samessage.cot.CotEvent;
import com.igniterealtime.openfire.plugin.samessage.mesh.KnownContacts;
import com.igniterealtime.openfire.plugin.samessage.mesh.MeshContact;
import com.igniterealtime.openfire.plugin.samessage.mesh.MeshContactRegistry;
import org.dom4j.DocumentHelper;
import org.dom4j.Element;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.xmpp.packet.IQ;
import org.xmpp.packet.JID;
import org.xmpp.packet.Packet;
import org.xmpp.packet.PacketError;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The contact list the mesh component serves to clients such as TAKconvo, and the changes it pushes. */
class MeshContactFeedTest {

    private static final JID ALICE = new JID("alice", "example.org", "takconvo");
    private static final JID MALLORY = new JID("mallory", "elsewhere.org", "phone");

    private final MeshContactRegistry registry = new MeshContactRegistry();
    private final KnownContacts known = new KnownContacts(System::currentTimeMillis);
    private MeshComponent component = component("mesh.example.org");
    private final List<Packet> sent = new ArrayList<>();
    private final Set<JID> online = new HashSet<>(Set.of(ALICE));
    private boolean enabled = true;

    private final MeshContactFeed feed = new MeshContactFeed(registry, known, () -> component, sent::add,
        online::contains, jid -> "example.org".equals(jid.getDomain()), () -> enabled);

    MeshContactFeedTest() {
        known.configure(true, 0);
        // As MeshPresenceBridge does, and ahead of the feed as in the manager.
        registry.addListener(new MeshContactRegistry.Listener() {
            @Override
            public void onContactAppeared(MeshContact contact) {
                known.remember(contact);
            }

            @Override
            public void onContactUpdated(MeshContact contact, String previousCallsign, String previousTeam) {
                known.remember(contact);
            }

            @Override
            public void onContactExpired(MeshContact contact) {
            }
        });
        registry.addListener(feed);
        known.addListener(feed);
        feed.settingsChanged();
    }

    /** Lets an operator's beacon go stale. */
    private void expire(String uid) {
        registry.get(uid).expiresAt = 0;
        registry.sweep();
    }

    private static CotEvent beacon(String uid, String callsign, String team, String role) {
        CotEvent event = new CotEvent();
        event.type = "a-f-G-U-C";
        event.uid = uid;
        Element detail = DocumentHelper.createElement("detail");
        detail.addElement("contact").addAttribute("callsign", callsign);
        detail.addElement("__group").addAttribute("name", team).addAttribute("role", role);
        event.detail = detail;
        return event;
    }

    private static MeshComponent component(String domain) {
        MeshComponent c = new MeshComponent("mesh");
        c.initialize(new JID(domain), null);
        c.setNicknameSuffix("-mesh");
        return c;
    }

    private static IQ get(JID from, String... uids) {
        IQ iq = new IQ(IQ.Type.get);
        iq.setFrom(from);
        iq.setTo("mesh.example.org");
        Element contacts = iq.setChildElement("contacts", MeshContactFeed.NS);
        for (String uid : uids) contacts.addElement("contact").addAttribute("uid", uid);
        return iq;
    }

    private static IQ set(JID from, String what) {
        return set(from, what, null);
    }

    private static IQ set(JID from, String what, String ver) {
        IQ iq = new IQ(IQ.Type.set);
        iq.setFrom(from);
        iq.setTo("mesh.example.org");
        Element child = iq.setChildElement(what, MeshContactFeed.NS);
        if (ver != null) child.addAttribute("ver", ver);
        return iq;
    }

    private static List<Element> contacts(Element answer) {
        return answer.elements("contact");
    }

    private static List<String> uids(Element answer) {
        return contacts(answer).stream().map(e -> e.attributeValue("uid")).toList();
    }

    private static long ver(Element answer) {
        return Long.parseLong(answer.attributeValue("ver"));
    }

    private List<IQ> pushes() {
        return sent.stream().map(p -> (IQ) p).toList();
    }

    /** The {@code <contacts push='true'/>} of the n-th push. */
    private Element push(int n) {
        Element c = pushes().get(n).getChildElement();
        assertEquals("true", c.attributeValue("push"));
        return c;
    }

    /** The single operator in the n-th push. */
    private Element pushed(int n) {
        List<Element> in = contacts(push(n));
        assertEquals(1, in.size());
        return in.get(0);
    }

    @Test
    @DisplayName("lists each operator's UID, callsign, display name and address, on the air first")
    void listsEveryone() {
        MeshContact gone = new MeshContact("S-1-ANVIL");
        gone.callsign = "ANVIL";
        gone.lastSeen = 1_700_000_000_000L;
        known.remember(gone);
        registry.touch("S-1-BLAZER", "BLAZER");

        Element answer = feed.handle(get(ALICE)).getChildElement();

        assertEquals("mesh.example.org", answer.attributeValue("domain"));
        assertEquals("-mesh", answer.attributeValue("suffix"));
        assertEquals(feed.version(), ver(answer));
        assertNull(answer.attributeValue("since"), "a complete list has no since");
        List<Element> rows = contacts(answer);
        assertEquals(2, rows.size());

        Element blazer = rows.get(0);
        assertEquals("S-1-BLAZER", blazer.attributeValue("uid"));
        assertEquals("BLAZER", blazer.attributeValue("callsign"));
        assertEquals("BLAZER-mesh", blazer.attributeValue("name"));
        assertEquals("blazer@mesh.example.org", blazer.attributeValue("jid"));
        assertEquals(MeshComponent.resourceFor("S-1-BLAZER"), blazer.attributeValue("resource"));
        assertEquals("on-air", blazer.attributeValue("status"));

        Element anvil = rows.get(1);
        assertEquals("anvil@mesh.example.org", anvil.attributeValue("jid"));
        assertEquals("off-air", anvil.attributeValue("status"));
        assertTrue(anvil.attributeValue("last-seen").endsWith("Z"));
    }

    @Test
    @DisplayName("a lookup names operators by UID or callsign, carries no version, and may be empty")
    void lookups() {
        registry.touch("S-1-BLAZER", "BLAZER");
        registry.touch("S-1-VIPER", "VIPER");

        Element byUid = feed.handle(get(ALICE, "S-1-VIPER")).getChildElement();
        assertEquals(List.of("S-1-VIPER"), uids(byUid));
        assertNull(byUid.attributeValue("ver"), "a lookup is not the whole list, so it has no version");

        IQ byCallsign = get(ALICE);
        byCallsign.getChildElement().addElement("contact").addAttribute("callsign", "blazer");
        assertEquals(List.of("S-1-BLAZER"), uids(feed.handle(byCallsign).getChildElement()));

        assertTrue(contacts(feed.handle(get(ALICE, "S-1-NOBODY")).getChildElement()).isEmpty());
    }

    @Test
    @DisplayName("switched off it is unavailable, and users of other servers are refused")
    void accessIsChecked() {
        assertEquals(PacketError.Condition.forbidden, feed.handle(get(MALLORY)).getError().getCondition());
        assertFalse(feed.advertisedTo(MALLORY));
        assertTrue(feed.advertisedTo(ALICE));

        enabled = false;
        assertEquals(PacketError.Condition.service_unavailable, feed.handle(get(ALICE)).getError().getCondition());
        assertFalse(feed.advertisedTo(ALICE));
    }

    @Test
    @DisplayName("each push continues from the version before it: newcomer, rename, off the air, removed")
    void pushesChain() {
        registry.touch("S-1-BLAZER", "BLAZER");
        Element answer = feed.handle(set(ALICE, "subscribe")).getChildElement();
        assertEquals(1, contacts(answer).size());
        assertEquals(1, feed.subscriberCount());
        long ver = ver(answer);

        registry.touch("S-1-VIPER", "VIPER");
        assertEquals(ALICE, pushes().get(0).getTo());
        assertEquals("mesh.example.org", pushes().get(0).getFrom().toString());
        assertEquals(ver, Long.parseLong(push(0).attributeValue("since")));
        assertTrue(ver(push(0)) > ver);
        assertEquals("on-air", pushed(0).attributeValue("status"));
        ver = ver(push(0));

        registry.touch("S-1-VIPER", "COBRA");
        assertEquals(ver, Long.parseLong(push(1).attributeValue("since")));
        Element renamed = pushed(1);
        assertEquals("cobra@mesh.example.org", renamed.attributeValue("jid"));
        assertEquals("viper@mesh.example.org", renamed.attributeValue("previous-jid"));
        assertEquals(MeshComponent.resourceFor("S-1-VIPER"), renamed.attributeValue("resource"));
        assertEquals("COBRA-mesh", renamed.attributeValue("name"));

        expire("S-1-VIPER");
        assertEquals("off-air", pushed(2).attributeValue("status"));

        known.forget("S-1-VIPER", uid -> false);
        Element removed = pushed(3);
        assertEquals("removed", removed.attributeValue("status"));
        assertNull(removed.attributeValue("callsign"));
    }

    @Test
    @DisplayName("subscribing with a stored version answers with only what changed since, removals included")
    void catchesUpFromAVersion() {
        registry.touch("S-1-BLAZER", "BLAZER");
        registry.touch("S-1-VIPER", "VIPER");
        long seen = ver(feed.handle(get(ALICE)).getChildElement());

        registry.touch("S-1-ANVIL", "ANVIL");
        known.disable(uid -> true);
        expire("S-1-VIPER");

        Element delta = feed.handle(set(ALICE, "subscribe", Long.toString(seen))).getChildElement();
        assertEquals(seen, Long.parseLong(delta.attributeValue("since")));
        assertEquals(feed.version(), ver(delta));
        assertEquals(List.of("S-1-ANVIL", "S-1-VIPER"), uids(delta));
        assertEquals("removed", contacts(delta).get(1).attributeValue("status"));

        Element upToDate = feed.handle(get(ALICE)).getChildElement();
        IQ again = get(ALICE);
        again.getChildElement().addAttribute("ver", upToDate.attributeValue("ver"));
        Element nothing = feed.handle(again).getChildElement();
        assertTrue(contacts(nothing).isEmpty());
        assertEquals(upToDate.attributeValue("ver"), nothing.attributeValue("since"));
    }

    @Test
    @DisplayName("a version from before this run, from the future, or unreadable gets the complete list")
    void unknownVersionsGetEverything() {
        registry.touch("S-1-BLAZER", "BLAZER");
        for (String stale : List.of("5", Long.toString(feed.version() + 10), "yesterday")) {
            Element answer = feed.handle(set(ALICE, "subscribe", stale)).getChildElement();
            assertNull(answer.attributeValue("since"), stale);
            assertEquals(List.of("S-1-BLAZER"), uids(answer));
        }
    }

    @Test
    @DisplayName("a second's changes reach a subscriber as one push")
    void changesAreGathered() {
        List<Runnable> scheduled = new ArrayList<>();
        feed.setDelayer((millis, task) -> scheduled.add(task));
        feed.handle(set(ALICE, "subscribe"));

        registry.touch("S-1-BLAZER", "BLAZER");
        registry.touch("S-1-VIPER", "VIPER");
        registry.touch("S-1-BLAZER", "COBRA");
        assertTrue(sent.isEmpty());
        assertEquals(1, scheduled.size(), "one push for the burst");

        scheduled.get(0).run();
        assertEquals(1, sent.size());
        // BLAZER's two changes collapse into their latest, which comes after VIPER's.
        assertEquals(List.of("S-1-VIPER", "S-1-BLAZER"), uids(push(0)));
        assertEquals("COBRA", contacts(push(0)).get(1).attributeValue("callsign"));
        assertEquals(feed.version(), ver(push(0)));
    }

    @Test
    @DisplayName("a batch too big for one push goes out as a chain, each starting where the last ended")
    void bigBatchesAreChained() {
        List<Runnable> scheduled = new ArrayList<>();
        feed.setDelayer((millis, task) -> scheduled.add(task));
        long start = ver(feed.handle(set(ALICE, "subscribe")).getChildElement());

        for (int i = 0; i < MeshContactFeed.MAX_PER_PUSH + 5; i++) registry.touch("S-1-OP" + i, "OP" + i);
        scheduled.get(0).run();

        assertEquals(2, sent.size());
        assertEquals(MeshContactFeed.MAX_PER_PUSH, contacts(push(0)).size());
        assertEquals(5, contacts(push(1)).size());
        assertEquals(start, Long.parseLong(push(0).attributeValue("since")));
        assertEquals(push(0).attributeValue("ver"), push(1).attributeValue("since"));
        assertEquals(feed.version(), ver(push(1)));
    }

    @Test
    @DisplayName("a new suffix sends the complete list again, and old versions no longer give changes")
    void suffixChangeResends() {
        registry.touch("S-1-BLAZER", "BLAZER");
        long before = ver(feed.handle(set(ALICE, "subscribe")).getChildElement());

        component.setNicknameSuffix("");
        feed.settingsChanged();

        Element all = push(0);
        assertNull(all.attributeValue("since"), "a complete list, to replace the old one");
        assertEquals("BLAZER", contacts(all).get(0).attributeValue("name"));
        assertNull(feed.handle(set(ALICE, "subscribe", Long.toString(before))).getChildElement()
            .attributeValue("since"));
    }

    @Test
    @DisplayName("a new subdomain drops the subscriptions, which belong to the old component")
    void subdomainChangeDropsSubscribers() {
        feed.handle(set(ALICE, "subscribe"));
        component = component("radio.example.org");
        feed.settingsChanged();
        assertEquals(0, feed.subscriberCount());
        assertTrue(sent.isEmpty());
    }

    @Test
    @DisplayName("forgetting an operator who is off the air pushes their removal; one on the air, nothing")
    void forgettingPushesRemoval() {
        MeshContact gone = new MeshContact("S-1-ANVIL");
        gone.callsign = "ANVIL";
        known.remember(gone);
        registry.touch("S-1-BLAZER", "BLAZER");
        known.remember(registry.get("S-1-BLAZER"));
        feed.handle(set(ALICE, "subscribe"));

        known.forget("S-1-BLAZER", uid -> false);
        assertTrue(sent.isEmpty());

        known.forget("S-1-ANVIL", uid -> false);
        assertEquals("removed", pushed(0).attributeValue("status"));
    }

    @Test
    @DisplayName("an operator who was never remembered, because the list was full, is removed, not off the air")
    void notRememberedMeansRemoved() {
        for (int i = 0; i < KnownContacts.MAX_KNOWN; i++) known.remember(new MeshContact("S-1-OLD" + i));
        registry.touch("S-1-BLAZER", "BLAZER");
        feed.handle(set(ALICE, "subscribe"));

        expire("S-1-BLAZER");
        assertEquals("removed", pushed(0).attributeValue("status"));
    }

    @Test
    @DisplayName("an expiry reported after the operator is back on the air does not take them off it")
    void lateExpiryIsIgnored() {
        registry.touch("S-1-BLAZER", "BLAZER");
        MeshContact stale = registry.get("S-1-BLAZER");
        feed.handle(set(ALICE, "subscribe"));

        feed.onContactExpired(stale);
        assertEquals("on-air", pushed(0).attributeValue("status"));
    }

    @Test
    @DisplayName("the team and role in the first beacon of someone heard only in chat are pushed, and a new role")
    void teamAndRoleReachSubscribers() {
        registry.touch("S-1-BLAZER", "BLAZER");
        feed.handle(set(ALICE, "subscribe"));

        registry.observe(beacon("S-1-BLAZER", "BLAZER", "Cyan", "Team Member"));
        assertEquals("Cyan", pushed(0).attributeValue("team"));
        assertEquals("Team Member", pushed(0).attributeValue("role"));

        registry.observe(beacon("S-1-BLAZER", "BLAZER", "Cyan", "Medic"));
        assertEquals("Medic", pushed(1).attributeValue("role"));

        registry.observe(beacon("S-1-BLAZER", "BLAZER", "Cyan", "Medic"));
        assertEquals(2, sent.size(), "an unchanged beacon pushes nothing");
    }

    @Test
    @DisplayName("characters XML cannot carry are replaced, so a client's stream survives them")
    void illegalCharactersAreReplaced() throws Exception {
        registry.observe(beacon("S-1-\u0001", "BLA\u0000ZER", "Cy\u001Fan", "Me\uFFFFdic"));
        Element answer = feed.handle(get(ALICE)).getChildElement();

        Element read = DocumentHelper.parseText(answer.asXML()).getRootElement().elements("contact").get(0);
        assertEquals("S-1-\uFFFD", read.attributeValue("uid"));
        assertEquals("BLA\uFFFDZER", read.attributeValue("callsign"));
        assertEquals("BLA\uFFFDZER-mesh", read.attributeValue("name"));
        assertEquals("Cy\uFFFDan", read.attributeValue("team"));
        assertEquals("Me\uFFFDdic", read.attributeValue("role"));
    }

    @Test
    @DisplayName("what changed while the feed was off is pushed when it is switched on again")
    void changesWhileOffAreOwed() {
        registry.touch("S-1-BLAZER", "BLAZER");
        long before = ver(feed.handle(set(ALICE, "subscribe")).getChildElement());

        enabled = false;
        feed.settingsChanged();
        registry.touch("S-1-BLAZER", "COBRA");
        assertTrue(sent.isEmpty());

        enabled = true;
        feed.settingsChanged();
        assertEquals(before, Long.parseLong(push(0).attributeValue("since")));
        assertEquals("COBRA", pushed(0).attributeValue("callsign"));
        feed.settingsChanged();
        assertEquals(1, sent.size(), "once");
    }

    @Test
    @DisplayName("a suffix changed while the feed was off sends the complete list when it is on again")
    void suffixChangeWhileOffIsOwed() {
        registry.touch("S-1-BLAZER", "BLAZER");
        feed.handle(set(ALICE, "subscribe"));
        enabled = false;
        component.setNicknameSuffix("");
        feed.settingsChanged();
        assertTrue(sent.isEmpty());

        enabled = true;
        feed.settingsChanged();
        assertNull(push(0).attributeValue("since"));
        assertEquals("BLAZER", pushed(0).attributeValue("name"));
        assertEquals(feed.version(), ver(push(0)));
    }

    @Test
    @DisplayName("ended sessions make room when the subscriber limit is reached")
    void endedSessionsMakeRoom() {
        for (int i = 0; i < MeshContactFeed.MAX_SUBSCRIBERS; i++) {
            JID client = new JID("bob", "example.org", "r" + i);
            online.add(client);
            feed.handle(set(client, "subscribe"));
        }
        assertEquals(PacketError.Condition.resource_constraint,
            feed.handle(set(ALICE, "subscribe")).getError().getCondition());

        online.remove(new JID("bob", "example.org", "r7"));
        assertEquals(IQ.Type.result, feed.handle(set(ALICE, "subscribe")).getType());
        assertEquals(MeshContactFeed.MAX_SUBSCRIBERS, feed.subscriberCount());
    }

    @Test
    @DisplayName("operators loaded from storage reach clients that are already subscribed")
    void loadedOperatorsReachSubscribers() {
        registry.touch("S-1-BLAZER", "BLAZER");
        long before = ver(feed.handle(set(ALICE, "subscribe")).getChildElement());
        MeshContact stored = new MeshContact("S-1-ANVIL");
        stored.callsign = "ANVIL";
        known.remember(stored);

        feed.resendAll();
        assertNull(push(0).attributeValue("since"));
        assertEquals(List.of("S-1-BLAZER", "S-1-ANVIL"), uids(push(0)));
        assertNull(feed.handle(set(ALICE, "subscribe", Long.toString(before))).getChildElement()
            .attributeValue("since"), "and one that was offline gets the complete list too");
    }

    @Test
    @DisplayName("every list says what the bridge's own UIDs start with")
    void namesTheBridgePrefix() {
        assertEquals("OPENFIRE.", feed.handle(get(ALICE)).getChildElement().attributeValue("bridge-uid-prefix"));
        feed.setBridgeUidPrefix("GATE");
        assertEquals("GATE.", feed.handle(get(ALICE)).getChildElement().attributeValue("bridge-uid-prefix"));
    }

    @Test
    @DisplayName("a subscription ends on unsubscribe, a refused push, or the client going offline")
    void subscriptionsEnd() {
        feed.handle(set(ALICE, "subscribe"));
        feed.handle(set(ALICE, "unsubscribe"));
        assertEquals(0, feed.subscriberCount());

        feed.handle(set(ALICE, "subscribe"));
        registry.touch("S-1-BLAZER", "BLAZER");
        IQ refusal = IQ.createResultIQ(pushes().get(0));
        refusal.setType(IQ.Type.error);
        assertTrue(feed.onResponse(refusal));
        assertEquals(0, feed.subscriberCount());

        feed.handle(set(ALICE, "subscribe"));
        online.clear();
        registry.touch("S-1-VIPER", "VIPER");
        assertEquals(0, feed.subscriberCount());
        assertEquals(1, sent.size());
    }

    @Test
    @DisplayName("only a client resource can subscribe, since pushes go to one resource")
    void bareSubscriberRefused() {
        IQ answer = feed.handle(set(ALICE.asBareJID(), "subscribe"));
        assertEquals(PacketError.Condition.bad_request, answer.getError().getCondition());
        assertEquals(0, feed.subscriberCount());
    }

    @Test
    @DisplayName("answers that are not to our pushes are left alone")
    void foreignResponsesIgnored() {
        assertFalse(feed.onResponse(new IQ(IQ.Type.result, "abc")));
    }
}
