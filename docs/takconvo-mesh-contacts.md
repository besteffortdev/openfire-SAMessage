# Mesh contacts for TAKconvo

How TAKconvo can attach an XMPP address to the ATAK contacts that are really operators on a radio
mesh, so its users can chat with them. The server side is the SAMessage Openfire plugin (0.5.0 and
later); this document is the contract between the two, written for whoever implements the TAKconvo
side.

## The situation

- An Openfire server runs SAMessage, which bridges XMPP and an ATAK radio mesh (multicast CoT and
  GeoChat). Every operator heard on the mesh gets an XMPP address on the plugin's component,
  `<callsign>@mesh.<domain>/<uid hash>`, with no Openfire account behind it. A message sent to that
  address goes out on the mesh as GeoChat, and the operator's reply comes back from it.
- A TAK Server on the same mesh relays the mesh operators' beacons to its streaming clients. ATAK
  with TAKconvo, connected to that TAK Server, therefore shows those operators as ordinary ATAK
  contacts, with the **same CoT UID** the bridge knows them by. Their beacons carry no
  `xmppUsername`, so TAKconvo has no address for them today.
- ATAK cannot send them a direct GeoChat either: the TAK Server only delivers direct messages to
  clients connected to it. XMPP through SAMessage is the path that works.

What TAKconvo needs to do: find the feed, keep a UID → address mapping in step with it, and use the
address wherever it would otherwise use a contact's `xmppUsername`.

## 1. Finding the feed

**First time** (no cached component for this account):

1. Send disco#items to the user's own server domain. Openfire lists its components there; the
   SAMessage one is named `ATAK mesh contacts` and is normally `mesh.<domain>`, but the subdomain is
   configurable, so do not hard-code it.
2. Send disco#info to the item named `ATAK mesh contacts` first, then to the others only if that
   fails. The service you want has the identity `category="gateway" type="atak"` and the feature
   `urn:x-samessage:mesh-contacts:0`.
3. The feature is listed only when the admin has switched the feed on **and** this user may use it.
   No feature: do nothing until the next connection.

```xml
<iq type="get" to="mesh.example.org" id="d1">
  <query xmlns="http://jabber.org/protocol/disco#info"/>
</iq>

<iq type="result" from="mesh.example.org" id="d1">
  <query xmlns="http://jabber.org/protocol/disco#info">
    <identity category="gateway" type="atak" name="ATAK mesh contacts"/>
    <feature var="urn:x-samessage:mesh-contacts:0"/>
    <feature var="http://jabber.org/protocol/disco#info"/>
  </query>
</iq>
```

**Every time after that**, cache the component's JID per account and go straight to §2. Discover
again only when the subscribe fails with `service-unavailable`, `remote-server-not-found` or
`item-not-found` (the feed was switched off, or the admin moved the component to another
subdomain). Stop until the next connection on `forbidden`.

## 2. Subscribing and catching up

Subscribe from the resource that should receive changes, passing the last version you stored, if
any. The answer either brings you up to date from that version or gives you the complete list.

```xml
<!-- first time: no version -->
<iq type="set" to="mesh.example.org" id="s1">
  <subscribe xmlns="urn:x-samessage:mesh-contacts:0"/>
</iq>

<!-- complete list: no "since" -->
<iq type="result" from="mesh.example.org" id="s1">
  <contacts xmlns="urn:x-samessage:mesh-contacts:0" domain="mesh.example.org" suffix="-mesh"
            bridge-uid-prefix="OPENFIRE." ver="1765655305123456">
    <contact uid="S-1-5-21-1111111111-2222222222-3333333333-500" jid="blazer@mesh.example.org"
             resource="3f2a9c1d" status="on-air" callsign="BLAZER" name="BLAZER-mesh"
             team="Cyan" role="Team Member" last-seen="2026-12-13T19:48:25Z"/>
    <contact uid="ANDROID-0123456789abcdef" jid="anvil@mesh.example.org" resource="77b0e412"
             status="off-air" callsign="ANVIL" name="ANVIL-mesh" team="Red"
             role="Team Member" last-seen="2026-12-12T08:02:11Z"/>
  </contacts>
</iq>

<!-- later: catch up from the stored version -->
<iq type="set" to="mesh.example.org" id="s2">
  <subscribe xmlns="urn:x-samessage:mesh-contacts:0" ver="1765655305123456"/>
</iq>

<!-- only what changed: "since" is the version you sent -->
<iq type="result" from="mesh.example.org" id="s2">
  <contacts xmlns="urn:x-samessage:mesh-contacts:0" domain="mesh.example.org" suffix="-mesh"
            bridge-uid-prefix="OPENFIRE." ver="1765655305123459" since="1765655305123456">
    <contact uid="ANDROID-0123456789abcdef" jid="anvil@mesh.example.org" resource="77b0e412"
             status="removed"/>
  </contacts>
</iq>
```

- **No `since`: the complete list. Replace your mapping with it**, do not merge: an operator removed
  while you were away is simply absent from it.
- **With `since`: changes only.** Apply each `<contact/>` over your mapping. Nothing changed gives
  an empty `<contacts/>` with `since` equal to `ver`.
- The server decides which one you get. You get the complete list when you send no version, or
  one it cannot answer from (from before a server restart, from the future, or older than the
  changes it keeps).
- Subscribing again while subscribed is harmless and is how you catch up.
- **Re-subscribe with your version on every reconnect that is not a stream resumption, and every 15
  minutes.** A plugin restart drops every subscription without telling the clients. When nothing
  changed, the periodic re-subscribe costs one small round trip.

**Persist the mapping and its `ver` together** across app restarts. A phone that comes back then
receives the changes since it left, not the whole list.

A plain `get` of `<contacts/>` (with or without `ver`) answers the same way without subscribing.
With `<contact uid="..."/>` or `<contact callsign="..."/>` children it is a **lookup** instead:
those operators only (callsign matching ignores case), no `ver`, never to be used to replace the
mapping. To stop pushes: `<iq type="set"><unsubscribe xmlns="urn:x-samessage:mesh-contacts:0"/></iq>`.

### The `<contact/>` element

| Attribute | Always | Meaning |
|---|---|---|
| `uid` | yes | The operator's CoT UID. **The key to match ATAK contacts on, and to key your mapping by.** |
| `jid` | yes | Bare address; follows the callsign, so it changes when the callsign does. |
| `resource` | yes | Hash of the UID; **never changes**. Send to `jid/resource` (§4). |
| `status` | yes | `on-air`, `off-air` (still addressable; messages wait for them), or `removed`. |
| `callsign` | not on `removed` | The callsign the operator's client beacons. |
| `name` | not on `removed` | What Openfire shows: callsign plus the admin's suffix (`BLAZER-mesh`). |
| `team`, `role` | when known | From the operator's beacon. |
| `last-seen` | when known | ISO-8601 UTC, whole seconds. |
| `previous-jid` | sometimes | The address before the operator's latest callsign change. Informational only: key by `uid`. |

The root `<contacts/>` carries `domain` (the component), `suffix` (may be empty), `ver`, `since`
when it holds changes only, and, from plugin 0.5.3, `bridge-uid-prefix` (§5, rule 4). **`ver` is a 64-bit integer**; compare versions numerically,
and store and send them as you received them. Ignore attributes and elements you do not know; later
versions may add some.

## 3. Pushes

While subscribed, changes arrive as IQ sets from the component to the subscribing full JID. The
server gathers about a second of changes into one push, so **a push holds one or more
`<contact/>`s**, and a big batch arrives as a chain of pushes, each one's `since` being the
previous one's `ver`.

```xml
<iq type="set" from="mesh.example.org" to="alice@example.org/takconvo" id="samessage-contacts-17">
  <contacts xmlns="urn:x-samessage:mesh-contacts:0" push="true" domain="mesh.example.org"
            suffix="-mesh" bridge-uid-prefix="OPENFIRE."
            ver="1765655305123462" since="1765655305123459">
    <contact uid="S-1-5-21-1111111111-2222222222-3333333333-500" jid="cobra@mesh.example.org"
             resource="3f2a9c1d" previous-jid="blazer@mesh.example.org" status="on-air"
             callsign="COBRA" name="COBRA-mesh" team="Cyan" role="Team Member"
             last-seen="2026-12-13T20:14:03Z"/>
    <contact uid="ANDROID-fedcba9876543210" jid="viper@mesh.example.org" resource="0c9d11aa"
             status="on-air" callsign="VIPER" name="VIPER-mesh" team="Red" role="Team Member"
             last-seen="2026-12-13T20:14:03Z"/>
  </contacts>
</iq>
```

- **Answer every push with an empty `result`.** An `error` answer unsubscribes you.
- Only accept pushes whose `from` is the component you subscribed to.
- A push **without `since` is a complete list**: replace your mapping. The server sends one when
  the admin changes the display suffix, which renames everyone, or when it reloads the operators it
  remembers.
- Each `<contact/>` is the operator's whole current state, so applying one twice is harmless.
- Pushes come when an operator appears, changes callsign, team or role, goes off the air, comes back, or
  is removed, not for every beacon.

## 4. Keeping the mapping in step

A push can overtake the answer to your subscribe, because they travel separately. Your session also
delivers pushes in order, so one rule covers every case:

```
state: mapping (uid -> contact), ver (null until the first answer), buffer (pushes before it)

subscribe(ver):
    answer = send <subscribe ver=ver/>
    if answer has no since: mapping = answer.contacts        # replace
    else:                   apply(answer.contacts)
    ver = answer.ver
    for push in buffer: onPush(push)
    buffer = []

onPush(p):
    reply result
    if ver is null:          buffer.add(p); return           # answer not here yet
    if p.ver <= ver:         return                          # already have it
    if p has no since:       mapping = p.contacts; ver = p.ver
    else if p.since <= ver:  apply(p.contacts); ver = p.ver
    else:                    subscribe(ver)                  # a gap: catch up

apply(contacts):
    for c in contacts:
        if c.status == "removed": mapping.remove(c.uid)
        else:                     mapping[c.uid] = c
```

Persist `mapping` and `ver` after each change (§2).

## 5. Matching ATAK contacts

1. **By CoT UID.** For each ATAK contact, look up its UID in the mapping. This is exact: the TAK
   Server relays the operator's own beacon, so the UID is the one the bridge knows.
2. **By callsign, as a fallback only**, for a contact whose UID is not in the mapping. Use it only
   when exactly one entry has that callsign, ignoring case; otherwise leave the contact alone.
3. **Never override a real address.** If the contact's own CoT already carries `xmppUsername` (an
   ATAK user running TAKconvo publishes theirs), keep it. Use the mapping only for contacts without
   one. An address you applied from the mapping follows the mapping.
4. **Skip UIDs that start with `bridge-uid-prefix`**, an attribute of the root `<contacts/>`
   (`OPENFIRE.` unless the admin changed it; use that when the attribute is absent). Check this
   before rule 2. Those contacts are XMPP users the bridge announces onto the mesh, not operators.
   They are never in the feed, so the callsign fallback could give one the address of an operator
   who happens to share the name, and messages would go to the wrong person.

Where TAKconvo already resolves "the XMPP address of this ATAK contact" (from `xmppUsername`), add
the mapping as a second source behind it. That is less invasive than rewriting contacts' CoT, and
keeps the mapping from leaking to other clients.

## 6. Chatting

- **Always send to the full address, `jid/resource`.** The server finds the operator by the
  resource first, so a message sent with an address from before a callsign change still reaches
  them. It also keeps two operators who share a callsign apart. A bare `jid` works too, but picks
  one of them, and fails once the callsign has changed.
- Send ordinary `<message type="chat">`. Replies come from `<current jid>/<resource>`. Thread
  conversations by the operator's UID (or the resource), not by JID, so a rename keeps the history.
- **Receipts:** XEP-0184 receipts and XEP-0333 chat markers are bridged to GeoChat delivered/read
  receipts when the server has them on, so ask for them.
- **Errors come back as message errors from the address:**
  - `service-unavailable`: one-to-one chat with the mesh is switched off on this server;
  - `recipient-unavailable`: the operator is not on the air, and the server is not keeping them
    while they are off it (or has forgotten them);
  - `resource-constraint`: the message could not be transmitted, or too many messages are already
    waiting for that operator.

  Show them to the user against the message.
- **Off the air:** a message to an `off-air` operator is held and sent when they are heard again,
  up to a server-set limit (72 hours by default), after which it returns as an error. Show `off-air`
  contacts as reachable but away.
- How the operator sees the sender depends on the server. If the user's XMPP nickname matches a
  callsign the TAK Server relays (the user's own ATAK), the message goes out as that ATAK contact.
  Otherwise the bridge announces the user as a separate mesh contact. TAKconvo has nothing to do
  for either.

## 7. Errors from the feed itself

| Condition | Type | When | Then |
|---|---|---|---|
| `service-unavailable` | cancel | The feed is switched off. | Rediscover on the next connection. |
| `forbidden` | auth | This user may not use it (another server's user, or not in the allowed groups). | Stop until the next connection. |
| `bad-request` | modify | Subscribing from a bare JID, or an element the feed does not know. | A bug on our side or yours. |
| `resource-constraint` | wait | Too many clients subscribed (1000). | Use `get` with your `ver` every 15 minutes instead. |
| `remote-server-not-found`, `item-not-found` | — | The cached component is gone (subdomain changed). | Rediscover now. |

## 8. Server settings this depends on

On the plugin's *ATAK Bridge* page:

| Setting | Property | Needed for |
|---|---|---|
| *Mesh operators in XMPP → Let TAK clients look up mesh operators* | `plugin.samessage.contactFeed` | Everything here. |
| *Who can look them up* | `plugin.samessage.contactFeedVisibleTo` | Which users see the feature (empty: all local users). |
| *One-to-one chat → Carry one-to-one chat with operators* | `plugin.samessage.directMessages` | Sending to the addresses. |
| *Announce chatting users on the mesh*, or *Send as the operator a TAK Server relays* | `plugin.samessage.meshPresence`, `plugin.samessage.relayedIdentities` | Operators being able to reply. |

Contact-list sharing (`plugin.samessage.rosterSharing`) is independent: the addresses exist and the
feed works with it off.

## 9. Checklist

- [ ] With the feed off, TAKconvo finds no feature and changes nothing.
- [ ] With it on, a mesh operator relayed by the TAK Server gets an XMPP address in TAKconvo within
      one round trip of login.
- [ ] After the first login, a reconnect skips discovery and sends the stored `ver`, and receives
      only the changes.
- [ ] A new operator appearing on the mesh is usable without reconnecting (push).
- [ ] Ten operators appearing at once arrive as one push, and TAKconvo applies all of them.
- [ ] A push that overtakes the subscribe answer is not lost (buffered, then applied or ignored).
- [ ] A callsign change keeps the conversation (keyed by UID), and a message sent to the old
      `jid/resource` during the change is still delivered.
- [ ] An `off-air` operator shows as away, and a message to them is delivered when they return.
- [ ] A `removed` operator loses the address, including one removed while the phone was offline.
- [ ] Changing the suffix on the server renames everyone in TAKconvo without a reconnect.
- [ ] After the plugin is restarted on the server, TAKconvo is back in step within 15 minutes.
- [ ] An ATAK contact that publishes its own `xmppUsername` keeps it.
- [ ] An XMPP user the bridge announces (UID starting with `bridge-uid-prefix`) whose name is also an
      operator's callsign does not get the operator's address.
- [ ] Every push is answered with a result.
- [ ] Two operators sharing a callsign each get their own conversation.
