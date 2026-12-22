# Openfire SA Message — ATAK GeoChat bridge

Bridges **ATAK / WinTAK GeoChat** on a radio mesh into [Openfire](https://www.igniterealtime.org/projects/openfire/) —
group chat rooms, contact lists, and one-to-one chat — so operators inside the mesh and users
connected over the VPN can talk to each other. Neither side installs anything or changes how it
works: ATAK operators use GeoChat as normal, XMPP users use their normal client.

There is no TAK Server involved. The plugin joins the ATAK multicast groups directly on one of the
Openfire host's network interfaces and speaks Cursor-on-Target on the wire.

## Contents

- [Features](#features)
- [Requirements](#requirements)
- [Build](#build) · [Install](#install) · [Quick start](#quick-start)
- [Admin console reference](#admin-console-reference)
- [Mesh operators in XMPP](#mesh-operators-in-xmpp) · [Looking up operators from TAK clients](#looking-up-operators-from-tak-clients)
- [Mesh operators in contact lists](#mesh-operators-in-contact-lists)
- [One-to-one chat with operators](#one-to-one-chat-with-operators)
- [Operators off the air](#operators-off-the-air) · [Searching the operators](#searching-the-operators)
- [TAK Servers and ignored senders](#tak-servers-and-ignored-senders) · [Sending as a relayed operator](#sending-as-a-relayed-operator)
- [Declarative config (openfire.xml)](#declarative-config-openfirexml)
- [Configuration properties](#configuration-properties)
- [Security](#security)
- [How it works](#how-it-works)
- [The protocol, as implemented](#the-protocol-as-implemented)
- [Project layout](#project-layout)
- [Code standards](#code-standards)
- [Status](#status)
- [License](#license)

---

## Features

- **Bridged rooms** — bind any MUC room to an ATAK conversation (`All Chat Rooms`, or a team like
  `Cyan`). Messages flow both ways, or one way, per room.
- **Room defaults by name** — glob rules such as `cyan-*=Cyan` bind a room the moment it is
  created, which is the only way to cover room creation (Openfire's *Create New Room* page is a
  core precompiled JSP a plugin cannot add fields to).
- **Mesh operators as real MUC occupants** — not a client-side illusion. They join through an XMPP
  component that owns `mesh.<domain>`, so `room.getOccupants()` really contains them and anything
  reading server-side room state — MAM, disco, the sister federation plugin — sees them too.
- **Mesh operators in contact lists** — every operator on the air appears in ordinary users'
  rosters, online/offline as they come and go, with their ATAK team as their status. Uses
  Openfire's own Contact List (Roster) Sharing; **nothing is written to LDAP or AD**. See
  [Mesh operators in contact lists](#mesh-operators-in-contact-lists).
- **Operators kept while off the air** — a radio dropout or a closed ATAK no longer takes an
  operator away: they stay in contact lists as unavailable, and one-to-one messages to them wait
  and go out, in order, when their beacon is heard again. Remembered in Openfire's own database
  until an admin-set number of days off the air, or until forgotten by hand. See
  [Operators off the air](#operators-off-the-air).
- **Searchable** — optionally, the mesh service is also a user directory (XEP-0055), so a client's
  user search finds operators by callsign or team, on the air or not.
- **Named by callsign, not by address** — an operator shows as `BLAZER-mesh` rather than the
  flattened routing address, in contact lists and user cards alike. The suffix is configurable and
  can be emptied.
- **Mesh contact feed for TAK clients** — optionally, clients such as TAKconvo can ask the mesh
  service for every operator's CoT UID, callsign and XMPP address, and be told as operators come,
  go and change callsign, without anything being put in contact lists. See
  [Looking up operators from TAK clients](#looking-up-operators-from-tak-clients).
- **One-to-one chat, both directions** — a user can message an operator with no room binding
  involved, and the operator can reply. The two directions do not use the same transport; see
  [One-to-one chat with operators](#one-to-one-chat-with-operators).
- **Unicast CoT listener** — TCP **4242** on the mesh interface, which is where an operator's
  reply to a private message actually arrives. Bound to that one interface, capped, and idle-reaped.
- **Both wire formats** — plain XML CoT and TAK Protocol version 1 (protobuf), auto-detected on
  receive and negotiated on transmit. No `protobuf-java` dependency; the codec is written directly
  against the wire format.
- **Loop prevention, belt and braces** — everything transmitted carries a known UID prefix *and* a
  `<_flow-tags_>` marker, either of which identifies our own echo, and recently-seen message UIDs
  are suppressed so retransmits and overlapping radio coverage do not duplicate messages.
- **Rate limiting that sheds rather than queues** — a busy room outruns a radio link; a tactical
  message delivered minutes late is worse than not delivered.
- **Declarative config** — the whole bridge can be declared in a `<samessage>` block in Openfire's
  own `conf/openfire.xml`, so a server can be deployed already configured.
- **Admin console UI** — a server-wide *ATAK Bridge* page with live counters, a per-room binding
  page inside the room's own settings sidebar, and a defaults page for the naming rules.

---

## Requirements

- Openfire **5.0.5+**
- Java **17**
- An interface on the mesh segment, able to join the ATAK multicast groups.

> **If Openfire runs in Docker, this is the thing most likely to bite.** The default bridge network
> does **not** deliver LAN multicast into a container. The container needs `--network host` or a
> macvlan interface on the mesh NIC. Check before anything else:
>
> ```bash
> # on the mesh-connected host — is there ATAK traffic at all?
> sudo tcpdump -ni <mesh-if> 'udp port 6969 or udp port 17012'
>
> # can the container see that network?
> docker exec xmpp sh -c 'ip -o addr; ip maddr show'
> ```
>
> The admin console's **ATAK Bridge** page lists the multicast-capable interfaces Openfire can
> actually see, which is the quickest way to confirm the container is on the wrong network.

---

## Build

```bash
mvn package             # → target/samessage.jar (the Openfire plugin archive, ~180 KB)
mvn test                # 357 tests, no server required
mvn -o clean package    # must also pass: offline builds are a supported path
```

There is deliberately **no bundled runtime dependency** — in particular no `protobuf-java`.
Openfire's own POM excludes `com.google.protobuf:protobuf-java`, so it is not on the server
classloader and would have to be shipped in `lib/` along with a protoc binary in the build. The TAK
schema is ten flat proto3 messages of strings, doubles and varints, so
[`ProtoWire`](src/main/java/com/igniterealtime/openfire/plugin/samessage/cot/ProtoWire.java) and
[`TakProtobuf`](src/main/java/com/igniterealtime/openfire/plugin/samessage/cot/TakProtobuf.java)
decode it directly. That keeps offline builds working and the jar small.

Admin JSPs are precompiled by `jetty-ee8-jspc-maven-plugin` (EE8, not EE10 — Openfire 5 runs
Jetty 12's EE8 layer, which keeps `javax.servlet`). Openfire's `PluginServlet` never compiles JSPs
at runtime; it only serves pages registered in `web/WEB-INF/web.xml`, so the **merged** web.xml the
jspc plugin writes to `target/` is what the assembly ships — not the source one.

## Install

Copy `samessage.jar` into the Openfire plugins directory (default `/var/lib/openfire/plugins`).
Openfire hot-loads it — no restart needed.

The plugin ships **disabled**, so pushing it to a whole fleet is inert; only the server with an
interface on the mesh should ever join the multicast groups.

```bash
./deploy.sh             # build + push + verify the reload
./deploy.sh --no-build  # redeploy the jar already in target/
```

> `deploy.sh` is environment-specific (one target host, container name, credentials in `.ssh_pass`)
> — adapt it before use.

## Quick start

1. **Deploy** the plugin and open **Server → ATAK Bridge → Bridge Settings**.
2. **Switch it on**: tick *Run the bridge on this server*, set the network interface, save. The
   status panel should say "Listening on the mesh", and mesh contacts should start appearing within
   a beacon interval.
3. **Bind a room**: **Group Chat → Room Summary → (pick a room) → ATAK Bridge**. Choose the ATAK
   conversation — `All Chat Rooms` for the broadcast everyone sees, or a team name for that team's
   chat. The field offers the teams currently seen on the mesh.
4. *Optional* — **Server → ATAK Bridge → Bridge Defaults**: naming rules like `cyan-*=Cyan` bridge rooms
   automatically as they are created.
5. *Optional* — turn on [contact lists](#mesh-operators-in-contact-lists) and
   [one-to-one chat](#one-to-one-chat-with-operators). Both ship off, and one-to-one chat needs a
   second switch before operators can reply.

The in-console **readme** ([`src/main/resources/readme.html`](src/main/resources/readme.html)) has
the same material written for an administrator rather than a maintainer.

---

## Admin console reference

| Page | Where | What it does |
|---|---|---|
| **ATAK Bridge** | Server → *ATAK Bridge* → *Bridge Settings* | Master switch, interface, multicast groups and ports, wire-format and rate settings, how operators are named in XMPP and whether TAK clients may look them up, contact-list and one-to-one switches. Live status: bridge state, per-channel received/undecodable/sent/errors, ingress and egress drop reasons with the reason for each, negotiated TAK version and peer count, contacts on the mesh with each one's address, and the operators learned from TAK Servers with their CoT. The status sections refresh every 5 seconds without touching the settings form. |
| **ATAK Bridge Defaults** | Server → *ATAK Bridge* → *Bridge Defaults* | Glob rules mapping room names to ATAK conversations, applied at room creation. First match wins. |
| **ATAK Bridge** *(per room)* | Group Chat → Room Summary → a room | Bind this room: enable, ATAK conversation, message flow (both ways / in only / out only), whether mesh contacts appear in the occupant list, and a per-room outbound limit. Also unbinds. |

All three pages are CSRF-protected through the plugin descriptor's `<csrfProtectionEnabled>`.

---

## Mesh operators in XMPP

Every operator heard on the mesh gets an XMPP address, `<callsign>@mesh.<domain>`, served by the
plugin's component; **no Openfire account is created**. Users can write to that address when
one-to-one chat is on, whether or not operators are put in contact lists — the settings page keeps
the two apart, under *Mesh operators in XMPP* and *Contact lists*.

**Naming.** Operators are named by the **callsign** their client beacons — in contact lists and in
user cards alike — with *Add after callsign* appended (`-mesh` by default), so BLAZER reads as
`BLAZER-mesh` and a radio is never mistaken for an account. Empty the field for the callsign alone.

This is what an operator is *called*, not where they are *addressed*. The routing address is
`<callsign>@mesh.<domain>` with the callsign flattened — "Alpha 1" becomes `alpha-1` — so without a
name to show, clients display the flattened form. Renaming changes nothing about delivery; the
component answers `vcard-temp` and registers a `UserNameProvider` for its domain, which is what a
contact list and a user card actually read. Two operators with one callsign share the node and are
told apart by the resource, a hash of their CoT UID.

### Looking up operators from TAK clients

With *Let TAK clients look up mesh operators* (`plugin.samessage.contactFeed`, off by default) the
mesh service answers a small protocol, namespace `urn:x-samessage:mesh-contacts:0`, advertised in
its disco#info. A client lists every operator — CoT UID, callsign, display name, bare JID and
resource, team, role, on or off the air — or looks some up by UID or callsign, and can subscribe to
be pushed each change: an operator appearing, changing callsign (with the old address) or team,
going off the air, or being removed. Pushes go to the subscribing resource only, and stop on
unsubscribe, when the client's session ends, or when a push comes back as an error.

Every answer and push carries a version. A client that reconnects with the version it stored gets
only what changed since; one the server cannot answer from (from before a restart, or too old) gets
the complete list. About a second of changes goes out as one push, so a mesh coming up wakes a phone
once rather than once per operator. The resource of an operator's address is a hash of their UID and
never changes, and the component finds the operator by it first, so a message sent to an address
from before a callsign change still arrives.

It exists for TAKconvo, which sees mesh operators as ATAK contacts relayed by a TAK Server: the CoT
UID it sees is the one the bridge knows, so it can attach the XMPP address to the contact and chat
with the operator over XMPP. Only this server's users may use it, and only those in *Who can look
them up* when that names groups. The protocol is specified for client developers in
[docs/takconvo-mesh-contacts.md](docs/takconvo-mesh-contacts.md).

## Mesh operators in contact lists

Switch on *Show mesh operators in users' contact lists* and each operator heard on the mesh appears
in ordinary users' rosters, online while on the air and unavailable while off it, with their ATAK
team as their status. Off by default: it writes group membership and changes what every user
on the server sees. Off, operators keep their address; see [Mesh operators in XMPP](#mesh-operators-in-xmpp).

**How the sharing works.** Through Openfire's own Contact List (Roster) Sharing. The plugin owns one
group — `ATAK Mesh` by default — and keeps its membership equal to the operators on the air plus
those it remembers while they are off it ([Operators off the air](#operators-off-the-air)). Nothing
per-user is persisted: a roster item that exists *only* because of a shared group is built in
memory, so when an operator is forgotten they leave every contact list with nothing left behind. `RosterManager` is a `GroupEventListener`, so contacts appear and disappear live with no
reconnect. The group is swept on start and on stop, because membership is real database state and a
bridge that died without emptying it would leave contacts in every roster indefinitely.

### With LDAP or Active Directory

**No AD object is ever created or modified.** Your LDAP groups go in *Visible to*, which decides
*who sees* the mesh operators — they are the **audience**, not the container. The operators
themselves live in the plugin's own group.

That group has to live in Openfire's own database, so on a server whose groups come from LDAP the
group provider is read-only and nothing can be created — the settings page says so rather than the
feature quietly doing nothing. Chain a writable provider behind the LDAP one under **Server →
Server Manager → System Properties**:

| Property | Value |
|---|---|
| `provider.group.className` | `org.jivesoftware.openfire.group.HybridGroupProvider` |
| `hybridGroupProvider.primaryProvider.className` | whatever `provider.group.className` was — e.g. `org.jivesoftware.openfire.ldap.LdapGroupProvider` |
| `hybridGroupProvider.secondaryProvider.className` | `org.jivesoftware.openfire.group.DefaultGroupProvider` |

Openfire then looks each group up in LDAP first and falls back to its own database, so existing
groups behave exactly as before and a group that exists in neither — which is what `ATAK Mesh` is —
is created in the database. Set the primary provider to the class that was there before, or the
existing groups stop resolving.

The same three settings can be written into `conf/openfire.xml`, which is what you want for a
server built from a template:

```xml
<jive>
  <provider>
    <group><className>org.jivesoftware.openfire.group.HybridGroupProvider</className></group>
  </provider>
  <hybridGroupProvider>
    <primaryProvider><className>org.jivesoftware.openfire.ldap.LdapGroupProvider</className></primaryProvider>
    <secondaryProvider><className>org.jivesoftware.openfire.group.DefaultGroupProvider</className></secondaryProvider>
  </hybridGroupProvider>
</jive>
```

**One caveat, and it decides whether this works.** Openfire reads settings from its database, not
from this file. Each one is copied out of the file into the database once, the first time it is
registered, and *only if the database does not already have it*. So the XML above takes effect on a
server that has never had these settings — a fresh install or a rebuilt one — and is silently
ignored on a server where they are already set, which includes any server whose LDAP was configured
through the setup wizard. On an existing server, use the System Properties page.

---

## One-to-one chat with operators

Turn on *Allow one-to-one chat with mesh operators* and any user can message an operator privately,
with no room binding involved. Off by default: a room has a binding an admin chose, but a direct
message needs no configuration at all, so this gives every user on the server their own route onto
a shared radio segment. The server-wide outbound rate limit still applies.

### The two directions do not use the same transport

This asymmetry is the whole of the feature's setup, and it is not obvious until you watch it fail.

| Direction | How it travels |
|---|---|
| user → operator | A **directed GeoChat** on the GeoChat multicast group: `marti/dest` names the operator's callsign and `chatgrp` names both parties. |
| operator → user | **Not** its mirror. ATAK looks the correspondent up in its contact list, reads the `endpoint` their situational-awareness beacon advertised, and opens a **TCP connection straight to it**. |

That has two consequences, and both are handled by the second switch, *Announce chatting users on
the mesh*:

- **ATAK will not open a private conversation with a UID it has never seen beacon.** A team
  conversation exists because the team does, which is why bridged rooms work with no setup at all;
  a private conversation is with a *person*, and a person ATAK has never heard of is not one. So
  XMPP users are announced as ATAK contacts (`a-f-G-U-C`) — but only while a conversation is live,
  and dropped once it goes quiet, so the radio carries traffic in proportion to conversations
  rather than to the size of the server. Capped at 200 announced users.
- **The advertised address has to answer.** The plugin listens on **TCP 4242** on the mesh
  interface and advertises exactly that. Without it every reply is met with a connection reset and
  the operator sees a message that appears to send and never arrives.

### The unicast listener

| | |
|---|---|
| Port | `plugin.samessage.unicastPort`, default **4242** — ATAK's conventional peer-to-peer CoT port |
| Bind address | the **mesh interface only**, resolved from the same interface setting the multicast transport uses. A wildcard bind would expose a CoT ingestion port on the management network too. |
| Advertised as | `<bound address>:<port>:tcp`, derived from the socket rather than from a configured hostname, because an operator's client copies it verbatim |
| Accepts | both wire formats, told apart by the first byte, and **mesh framing over TCP** — which is what ATAK actually sends here (see [the framing note](#the-protocol-as-implemented)) |
| Limits | 32 concurrent connections, 120 s idle timeout, connection dropped on an undecodable frame (a stream cannot be resynchronised after one) |

The port and what is advertised cannot be separated: changing the property changes where replies are
expected as well as where they are accepted.

### Two things to know

**Announced users appear on operators' maps.** There is no way around this: only CoT "atoms"
register as contacts, and every atom is plotted — a chat-typed event carrying the same contact
detail creates nothing at all. What works instead is the *Team* setting: put announced users on a
team no operator uses, and each operator hides that team once in ATAK's overlay manager. The markers
disappear; the contacts, and the conversations, remain. Beacons carry no position, exactly as an
ATAK client with no GPS fix does, so no coordinates are invented for accounts that have none.

**Two operators using the same callsign are one contact with two resources.** That is faithful:
GeoChat addresses by callsign and would deliver to both of them anyway.

**A user's first message waits 200 ms behind their beacon.** Sent straight after it, the message
reached WinTAK but raised no notification, presumably because the contact did not exist yet. The
wait (`firstMessageDelayMillis`) applies only to a message that causes the user to be announced,
and anything else they send meanwhile waits for the same moment, so the order is kept. The message
is held on the bridge's own scheduler, never on an Openfire thread.

### Delivery: receipts and retransmits

A radio link loses packets, so one-to-one chat is acknowledged end to end. Both switches are **on**
by default, as GeoChat itself does inside the mesh, and both act only on one-to-one chat, which is
itself off until switched on.

| Direction | What happens |
|---|---|
| user → operator | The message is retransmitted, unchanged, until the operator's **read** receipt arrives: first after `retryIntervalSeconds` (20 s), then at a doubling interval up to five minutes. A **delivered** receipt slows it straight to five minutes, where it serves only to recover a read receipt lost on the air. After `retryWindowSeconds` (30 min) the bridge gives up. Retransmits give way to the outbound rate limit; they never displace a new message. |
| operator → user | The XMPP message asks for an XEP-0184 receipt and XEP-0333 markers. The operator is sent `b-t-f-d` when the user's client confirms receipt, and `b-t-f-r` when it reports the message displayed, never before. A user who is offline gets it from Openfire's offline store; one Openfire returns is redelivered at a growing interval. |
| either | Each receipt reaches the other side: an operator's delivered and read receipts tick the XMPP sender's message, and a retransmit from an operator of something already delivered is answered with its receipt again, not shown to the user twice. |

- **Room messages are not retransmitted by default** (`retryRoomMessages`). GeoChat clients are not
  known to send receipts for team or All Chat Rooms messages, so a room message would be resent for
  the whole window. Switch it on only once a live test shows room receipts arriving; it is not on the
  settings page, only a system property or the `openfire.xml` block.
- **The receipt format is WinTAK's own**, copied from a capture of WinTAK 5.5 acknowledging one of
  our messages: a `__chat` element written from the acknowledger's side (`chatroom` and `id` name
  the original sender, `senderCallsign` and `chatgrp@uid0` the acknowledger), a `link` to the
  acknowledger's contact, and the message id as the event uid. The first version, with
  `__chatreceipt`, was ignored by WinTAK. Incoming receipts are accepted in that form and in the
  other places clients put the message id (`__chatreceipt`, a link to the message, the event uid).
  Whether ATAK on Android also accepts this form, and whether it keeps a single copy of a
  retransmitted message, is not yet confirmed; the retransmit is the same event, uid and
  `messageId`.
- **Retransmits wait for an operator who goes off the air.** Nothing is sent to them meanwhile, the
  time away does not count against the window, and what they have not acknowledged goes again as
  soon as their beacon is back.
- **Retransmits follow the writer to their relayed operator.** A message written before a TAK Server
  relayed the writer's operator (see [Sending as a relayed operator](#sending-as-a-relayed-operator))
  went out under the writer's own UID, which the mesh may never have seen. Once the operator is
  known, the bridge claims the operator's beacon, so replies come back to it, and the next retransmit
  goes as them, with the same `messageId`. This happens only before the first receipt and only in
  that direction: a message sent as the operator is never repeated under another sender, even if the
  operator is deleted meanwhile, because the recipient could see it twice.
- Pending retransmits and receipts are held in memory, so a plugin reload forgets them; saving the
  settings does not. Messages held for an operator off the air are stored, and survive both.

### Announcing users in bridged rooms

A third switch, `plugin.samessage.meshPresenceRooms` (a system property or the `openfire.xml`
block; it is not on the settings page), widens the announcement from conversations to room
membership. With it on, a user who joins a room that relays onto the mesh is beaconed at once, so
operators see who is in the room before anyone speaks and can open a private chat with them
straight away. The user is withdrawn, with an already-stale beacon, as soon as they leave the last
such room, unless a private conversation still holds them.

- Only **this server's own users**, and only in rooms whose binding is enabled with a direction
  that relays onto the mesh. Mesh occupants and users from other servers are never beaconed.
- One contact per account however many rooms or devices it is in, under the same UID and callsign
  as a private message from that user. The 200-user cap covers both kinds of announcement.
- It sits on top of *Announce chatting users on the mesh* and does nothing while that is off.
- The beacon goes out at the negotiated TAK protocol version: **protobuf (TAK protocol 1)** with
  `contact`, `__group` and `takv` as typed fields when every peer heard can decode it, and XML as
  soon as one XML-only client is on the segment.

---

## Operators off the air

A mesh flaps: radios drop out, and an operator who closes ATAK or WinTAK stops beaconing. With
*Keep operators in contact lists while they are off the air* (`plugin.samessage.keepOfflineContacts`,
**on** by default), an operator whose beacon goes stale leaves the bridged rooms but stays in
contact lists, shown as unavailable, until they are back.

- **Messages wait for them.** A one-to-one message to an operator off the air is held, and sent as
  soon as their beacon is heard again, in the order the messages were written. It then goes through
  the ordinary path: the sender is announced first (with the [200 ms wait](#two-things-to-know) if
  that took a new beacon), and it is retransmitted until read. A message sent while earlier ones
  are still waiting queues behind them, so none overtakes another.
- **Waiting is bounded.** A message that waits longer than *Return a waiting message to its sender
  after* (`holdMessagesHours`, 72) goes back to its sender as an error saying so; `0` waits for as
  long as the operator is remembered. At most 100 messages wait for one operator and 1,000 in all;
  one more is refused at once, with an error, rather than dropped later.
- **Forgetting.** An operator is forgotten after *Forget an operator after* days off the air
  (`contactRetentionDays`, `0` = never, the default), or by hand with **Forget** or **Forget everyone
  off the air** in the contacts table on the settings page. A forgotten operator leaves contact
  lists, and any message still waiting for them goes back to its sender. Anyone heard again is
  remembered again. An operator on the air is never forgotten.
- **A rename while away is followed.** An operator who comes back under a new callsign replaces the
  old contact-list entry rather than appearing twice.
- **Stored in Openfire's database**, in two tables Openfire creates the first time it loads 0.4.0
  (`ofSAMsgContact` and `ofSAMsgHeld`; scripts for every database Openfire supports are in
  `database/`). Remembered operators and waiting messages survive restarts. Last-heard times are
  written at most every five minutes per operator.
- At most 1,000 operators are remembered. Past that, a newcomer is treated as before 0.4.0: in
  contact lists while on the air, gone when off it.

Switched off, operators leave contact lists as soon as they go off the air, those remembered are
forgotten, and a message to an operator off the air is refused with *that operator is not on the
air*, as before 0.4.0. The bridge does not create Openfire user accounts for operators: they stay
addresses on the mesh component, which needs no password, cannot log in, and works with a
read-only LDAP user provider.

### Searching the operators

With *Let users search the mesh operators* (`plugin.samessage.search`, off by default), the mesh
service `mesh.<domain>` also presents itself as a user directory (XEP-0055, disco identity
`directory/user`). A client's user search then finds operators by callsign or team, on the air or
remembered, with their status: *On the air*, or when they were last heard. The form and results
match the sister federation plugin's directory: one search field, blank or `*` for everyone, a data
form or the legacy fields, at most 200 matches.

Only this server's own users may search, and of those only the ones the contact list is shared with
(*Visible to*); anyone else gets `forbidden`. Clients that use only the first user directory the
server lists (usually `search.<domain>`) will not find it until they search every one.

---

## TAK Servers and ignored senders

A TAK Server with a static subscription onto the mesh relays all its users' beacons and chat, and
every one of them arrives from the server's own address. Put that address in **TAK Servers** on the
settings page (`plugin.samessage.takServers`). Nothing a TAK Server sends is bridged, so its users
stay out of rosters and rooms and never appear twice. Its beacons are read for one purpose only:
learning the operators users may [send as](#sending-as-a-relayed-operator).

If the TAK Server also has an input listening to the mesh multicast, add a firewall rule **on the
TAK Server's host** that drops the multicast the Openfire server sends. The bridge re-sends CoT the
TAK Server already sent (copies of the beacons it relays, carrying the bridge's reply address, and
messages sent as its operators), and the TAK Server would take them back in as new traffic. A TAK
Server input cannot ignore one sender by itself, so the filtering has to happen in the firewall.
With the default groups and the Openfire server at `192.0.2.10`:

```sh
iptables -I INPUT -s 192.0.2.10 -d 239.2.3.1 -p udp --dport 6969 -j DROP
iptables -I INPUT -s 192.0.2.10 -d 224.10.10.1 -p udp --dport 17012 -j DROP
```

Once a TAK Server is listed, the settings page shows this advice under the field, with the
Openfire server's own address and groups filled in.

Any other sender to keep out goes in **Ignore CoT from** (`plugin.samessage.ignoredSources`); its
traffic is dropped entirely.

- Entries are IP addresses or subnets, IPv4 or IPv6: `192.0.2.15`, `192.0.2.0/24`, `fd00::/8`.
  Host names are refused, so the check never waits on DNS. An entry that does not parse is shown in
  red on the settings page and skipped; the others still apply.
- Nothing from either list is bridged: beacons, GeoChat, receipts and protocol-version
  announcements are dropped before the bridge looks at them, so an XML-only relay cannot force the
  mesh back to XML either. Frames arriving on the unicast reply port are filtered the same way.
- An address in both lists counts as a TAK Server.
- On save, contacts already heard from a newly listed address are removed and forgotten at once,
  rather than lingering in rosters, on the air or off it.
- The settings page counts the messages received from each list since the plugin started.

This filters by the packet's sender, not by what the CoT claims, so it also drops any genuine
operator transmitting from that address. It is a traffic filter, not a security control: a sender
on the segment can use any source address it likes.

### Sending as a relayed operator

An operator may be on two networks at once: ATAK connected to the TAK Server, which relays them onto
the mesh, and an XMPP client on this server (for instance TAKconvo, which sets the ATAK callsign
from the account's nickname). Without help, the mesh then sees two operators: the relayed one, and
the bridge's own contact for the XMPP user.

With *Send as the operator a TAK Server relays* (`plugin.samessage.relayedIdentities`, off by
default), the bridge reads the TAK Servers' beacons to learn each relayed operator's callsign and
UID. A user whose nickname is one of those callsigns (ignoring case) then sends to the mesh as that
operator. The nickname is the one the user's client publishes (XEP-0172, set by Conversations and
TAKconvo), or failing that their vCard `NICKNAME`:

- Room and one-to-one messages carry the operator's own UID and callsign, so WinTAK shows them from
  the HUGO already on its map.
- The bridge does not announce the user as a contact of their own, and withdraws one it announced
  before the operator was heard.
- **Replies come back through the bridge.** The relayed contact's own endpoint, `*:-1:stcp`, means
  "through a TAK Server", which an ATAK or WinTAK on the mesh alone cannot reach. So while the user
  is signed in, or in a one-to-one conversation, each beacon the TAK Server relays for the operator is re-sent at
  once with the bridge's reply address (TCP 4242) as its endpoint, position and times unchanged. The
  copy lands just after the original, so it is the one ATAK keeps, and the reply reaches the user
  over XMPP, with receipts sent back as the operator. The reply listener opens for this on its own,
  without *Announce chatting users on the mesh*: the copy is the TAK Server's beacon, not an
  announcement of the user. A settings save does not interrupt it.
- Being signed in is enough, so the operator can be written to before the user has written; the
  online users' nicknames are read again every 30 s. The copies stop once the user has been signed
  out and quiet for the announcement TTL (900 s), and the TAK Server's own beacons take over again. The operator is never withdrawn, so stopping the bridge
  leaves them on the map. Copies carry the bridge's flow tag and the original's time, so one relayed
  back by the TAK Server is not copied again.
- Only a private conversation's id addresses the user this way: team chat lists every member,
  relayed operators included, and stays team chat.
- The operator's own ATAK no longer sees WinTAK's replies in its chat; they arrive in the XMPP
  client (TAKconvo).
- Identities are learned only from the listed TAK Servers, never from the mesh itself, so an
  operator on the radio cannot claim an XMPP user's callsign. They are held in memory, for 24 hours
  after the last relayed beacon, at most 1,000; if two devices share a callsign, the one heard last
  wins. The settings page lists the operators heard under *Operators learned from TAK Servers*: the
  beacon's CoT, the TAK Server it came from, the XMPP user it matches and whether the mesh reaches
  them through the bridge. *Delete* forgets one and stops re-sending its beacon; it is learned again
  the next time its TAK Server relays it.

---

## Declarative config (openfire.xml)

Every setting — including the handful the admin console has no field for — can be declared in a
`<samessage>` block in Openfire's own `conf/openfire.xml`, so a server can be deployed already
configured. The block is read when the plugin starts (or is reloaded); the settings page no longer
has a button to read it again.

```xml
<jive>
  <samessage enabled="true">
    <mesh interface="eth1" ttl="8" loopback="false" subdomain="mesh"
          takServers="192.0.2.15" relayedIdentities="false">
      <sa group="239.2.3.1" port="6969"/>
      <geochat group="224.10.10.1" port="17012"/>
      <unicast port="4242"/>
    </mesh>
    <behaviour protocol="auto" egressPerMinute="60" contactGraceSeconds="60"
               announceSeconds="60" uidPrefix="OPENFIRE" flowTag="Openfire-SAMessage"
               remarksSource="BAO.F.ATAK"/>
    <roster sharing="true" group="ATAK Mesh" visibleTo="Ops,Field" directMessages="true"
            nicknameSuffix="-mesh"/>
    <presence announce="true" rooms="false" team="White" role="Team Member"
              staleSeconds="180" activeTtlSeconds="900" firstMessageDelayMillis="200"/>
    <delivery receipts="true" retryUntilRead="true" retryRooms="false"
              retryIntervalSeconds="20" retryWindowSeconds="1800"/>
    <contacts keepOffline="true" retentionDays="0" holdMessagesHours="72" search="false"
              feed="false" feedVisibleTo=""/>
    <defaults direction="BOTH" occupants="true">
      <rule pattern="cyan-*" chatroom="Cyan"/>
      <rule pattern="mesh-*" chatroom="All Chat Rooms"/>
    </defaults>
    <rooms>
      <room jid="ops@conference.example.org" chatroom="All Chat Rooms"
            enabled="true" direction="BOTH" occupants="true" egressPerMinute="0"/>
    </rooms>
  </samessage>
</jive>
```

The file is only ever **read, never written**. What it declares is applied to the ordinary settings,
so it shows up in the admin console and can be changed there afterwards — until the plugin
starts again. Every element and attribute is optional: anything the file does not mention keeps the value
it already had, and configuration that exists on the server but not in the file is never removed. A
partial block is a partial override, not a reset.

Two things behave differently, both on purpose. A `<defaults>` containing any `<rule>` **replaces**
the whole rule list, because first match wins and merging two ordered lists has no sensible meaning;
a `<defaults>` with no rules leaves them alone. And a `<room>` the server has not seen before comes
up enabled unless it says `enabled="false"` — a room named here need not exist yet, the binding
waits for it.

Anything the plugin could not use — a misspelled boolean, a room JID that is not one, a number
outside its allowed range — is skipped and written to `openfire.log`. It never stops the rest of the block from being applied.

| Element | Covers |
|---|---|
| `<mesh>` | The three sockets and the component subdomain. `<unicast>` is the TCP reply port; it has no `group` because it binds whatever `interface` resolves to rather than joining anything. |
| `<behaviour>` | Wire format, rate limit, and the identity markers stamped on outbound traffic. `announceSeconds` here is the TAK protocol-version broadcast, not contact announcement. |
| `<roster>` | *Contact lists* — how the mesh appears inside Openfire. Carries `directMessages` too, which has lived there since it was added. `visibleTo=""` is meaningful (everybody) and different from unset. |
| `<presence>` | The other direction — how this server appears **on** the mesh: whether users are announced at all, under what team and role, and for how long. |
| `<delivery>` | Receipts and retransmits. |
| `<contacts>` | Operators off the air: whether they are kept, for how many days, how long messages wait for them, search, and the contact feed for TAK clients (`feed`, `feedVisibleTo`). |
| `<defaults>` / `<rooms>` | Room-creation rules and explicit per-room bindings. |

`team` is checked against ATAK's fixed palette and stored in the client's own spelling, so
`team="dark blue"` is applied as `Dark Blue`. Anything that is not a team is refused rather than
written through: a client silently ignores a team it does not recognise, which would leave announced
users on no team at all and nothing for an operator to hide in the overlay manager.

---

## Configuration properties

Every setting is a registered `SystemProperty`, so all of them appear under **Server → Server
Manager → System Properties** with their default, a typed editor, and automatic clean-up on unload,
and all of them can be declared in the [`<samessage>` block](#declarative-config-openfirexml). The
ones marked **UI** additionally have a field on an admin page.

| Property | Default | | Meaning |
|---|---|---|---|
| `plugin.samessage.enabled` | `false` | UI | Master switch. Ships off so the jar is inert on every server but the mesh-connected one. |
| `plugin.samessage.interface` | *(empty)* | UI | Interface to join the groups on, and to bind and advertise the unicast port from: a name (`eth1`) or an address on it. Empty lets the OS choose, which on a multi-homed host is a coin-flip. |
| `plugin.samessage.sa.group` | `239.2.3.1` | UI | Situational-awareness multicast group. |
| `plugin.samessage.sa.port` | `6969` | UI | |
| `plugin.samessage.chat.group` | `224.10.10.1` | UI | GeoChat multicast group — a different group *and* port from SA. |
| `plugin.samessage.chat.port` | `17012` | UI | |
| `plugin.samessage.multicast.ttl` | `8` | UI | Router hops a transmitted CoT may cross (1–255). `1` confines traffic to the local segment and silently drops everything the moment a hop is routed. |
| `plugin.samessage.multicast.loopback` | `false` | UI | Whether our own transmissions loop back to this host. |
| `plugin.samessage.relayedIdentities` | `false` | UI | A user whose nickname (XEP-0172, else vCard `NICKNAME`) is the callsign of an operator one of the `takServers` relays sends to the mesh as that operator, and is not announced; replies come back through a re-sent beacon. See [Sending as a relayed operator](#sending-as-a-relayed-operator). |
| `plugin.samessage.ignoredSources` | *(empty)* | UI | Senders whose CoT is dropped on arrival — contacts, chat, receipts and protocol announcements alike: IPv4/IPv6 addresses or subnets, separated by commas or spaces (`203.0.113.5, 198.51.100.0/24`). Host names are refused. See [TAK Servers and ignored senders](#tak-servers-and-ignored-senders). |
| `plugin.samessage.takServers` | *(empty)* | UI | TAK Servers relaying their users onto the mesh, in the same form. Nothing they send is bridged; their beacons only name the operators users may send as. An address also in `ignoredSources` counts as a TAK Server. See [TAK Servers and ignored senders](#tak-servers-and-ignored-senders). |
| `plugin.samessage.protocolVersion` | `auto` | UI | Wire format: `auto` negotiates per the TAK spec, or pin `0` (XML) / `1` (protobuf). |
| `plugin.samessage.egressMaxPerMinute` | `60` | UI | Outbound chat messages per minute across the whole bridge (1–6000). Excess is **dropped, not queued**. |
| `plugin.samessage.contactStaleGraceSeconds` | `60` | UI | Grace added to a contact's own CoT `stale` time before it is treated as gone (0–3600), so one lost packet does not make someone flicker out of a room roster. |
| `plugin.samessage.takControlIntervalSeconds` | `60` | UI | How often the TAK protocol-version announcement is broadcast (10–600). The spec requires at least every 60 s. |
| `plugin.samessage.uidPrefix` | `OPENFIRE` | UI | Prefix of the synthetic CoT UID minted per XMPP user; doubles as a loop-detection marker. |
| `plugin.samessage.flowTag` | `Openfire-SAMessage` | UI | Stamped into `<_flow-tags_>` on everything sent — the second, independent way to recognise our own echo. |
| `plugin.samessage.remarksSourcePrefix` | `BAO.F.ATAK` | UI | Application prefix in `remarks@source` (`<prefix>.<uid>`). |
| `plugin.samessage.meshSubdomain` | `mesh` | UI | Subdomain the component registers, giving operators a routable address. Changing it changes every mesh contact's JID. |
| `plugin.samessage.rosterSharing` | `false` | UI | Show mesh operators in users' contact lists. |
| `plugin.samessage.rosterGroup` | `ATAK Mesh` | UI | The group they are placed in. Owned by the plugin; its membership is rewritten to match the mesh. |
| `plugin.samessage.rosterVisibleTo` | *(empty)* | UI | Comma-separated groups whose members see the operators; empty means everybody. **LDAP group names go here** and are never modified. |
| `plugin.samessage.meshNicknameSuffix` | `-mesh` | UI | Added after an operator's callsign wherever Openfire shows their name. Empty for the callsign alone. |
| `plugin.samessage.directMessages` | `false` | UI | Carry one-to-one chat with operators to and from the radio. |
| `plugin.samessage.meshPresence` | `false` | UI | Announce chatting users on the mesh as ATAK contacts. Required for operators to reply at all. |
| `plugin.samessage.receipts` | `true` | UI | Bridge GeoChat delivered/read receipts with XEP-0184 receipts and XEP-0333 markers. See [Delivery](#delivery-receipts-and-retransmits). |
| `plugin.samessage.retryUntilRead` | `true` | UI | Retransmit one-to-one messages to the mesh until the operator's read receipt arrives. |
| `plugin.samessage.retryRoomMessages` | `false` | | Retransmit room messages too, until anyone's read receipt arrives. |
| `plugin.samessage.retryIntervalSeconds` | `20` | UI | Wait before the first retransmit (5–600); doubles after each, up to five minutes. |
| `plugin.samessage.retryWindowSeconds` | `1800` | UI | How long to keep retransmitting before giving up (60–86400). |
| `plugin.samessage.keepOfflineContacts` | `true` | UI | Keep operators in contact lists, as unavailable, while off the air, and hold messages to them until they are back. See [Operators off the air](#operators-off-the-air). |
| `plugin.samessage.contactRetentionDays` | `0` | UI | Days off the air before an operator is forgotten (0–3650); `0` keeps them until forgotten by hand. |
| `plugin.samessage.holdMessagesHours` | `72` | UI | Hours a message waits for its operator before it returns to its sender (0–8760); `0` waits as long as the operator is remembered. |
| `plugin.samessage.contactFeed` | `false` | UI | Let this server's users look up every operator's CoT UID, callsign and XMPP address, and subscribe to changes. See [Looking up operators from TAK clients](#looking-up-operators-from-tak-clients). |
| `plugin.samessage.contactFeedVisibleTo` | *(empty)* | UI | Comma-separated groups whose members may use the contact feed; empty means every user of this server. |
| `plugin.samessage.search` | `false` | UI | Answer user searches (XEP-0055) over every known operator. See [Searching the operators](#searching-the-operators). |
| `plugin.samessage.meshPresenceRooms` | `false` | | Also announce this server's users while they are in a room that relays onto the mesh. Needs `meshPresence`. See [Announcing users in bridged rooms](#announcing-users-in-bridged-rooms). |
| `plugin.samessage.meshTeam` | `White` | UI | ATAK team announced users join — one of ATAK's fixed palette. Its real purpose is map hygiene: pick a team no operator uses and they can hide it. |
| `plugin.samessage.meshRole` | `Team Member` | | Role shown against announced users. Cosmetic, but ATAK expects the attribute. |
| `plugin.samessage.meshContactStaleSeconds` | `180` | | How long an announced contact stays valid before ATAK expires it (30–3600). Re-announced well inside the window. |
| `plugin.samessage.firstMessageDelayMillis` | `200` | | How long a user's first private message waits after the beacon that announces them (0–5000 ms), so the operator's client has made the contact first. Messages sent meanwhile wait for the same moment, in order. `0` sends at once. |
| `plugin.samessage.meshActiveTtlSeconds` | `900` | | How long after their last private message a user keeps being announced (60–86400). This is what bounds the feature. |
| `plugin.samessage.unicastPort` | `4242` | | TCP port direct CoT is accepted on **and** advertised as. The two uses cannot be separated. |

---

## Security

Every path that puts traffic on the radio, or changes what users see, ships **off**. The controls at
a glance:

| Control | What it enforces |
|---|---|
| **Ships disabled** | The master switch is off, so deploying to a whole fleet is inert. Only the mesh-connected server ever joins the groups. |
| **Every outward path is opt-in** | `rosterSharing`, `directMessages` and `meshPresence` are independently off by default — contact lists, private chat, and beaconing users onto the air are three separate decisions. |
| **Rooms are opt-in, per room** | Mesh traffic only reaches a room an admin bound, in the direction they chose. |
| **Bounded outbound** | A global rate limit plus an optional per-room one; excess is dropped rather than queued, so a busy room cannot monopolise the link. |
| **Unicast port is not wildcard-bound** | It binds the mesh interface's address only, so the TCP ingestion port is not exposed on the management network. 32 concurrent connections and at most 4 from any one address, 120 s idle timeout between frames, 30 s to deliver a frame once it has started, and a connection is dropped on the first undecodable frame. |
| **Bounded parsing** | CoT XML — whole datagrams and protobuf's `xmlDetail` alike — is refused past 64 levels of nesting, and a decoder fault drops the datagram instead of ending the receive thread. Before 0.3.3, one deeply nested datagram stopped the bridge hearing that group until the plugin was reloaded. |
| **Bounded contact tracking** | At most 500 mesh contacts and 1,000 protocol peers are tracked; past that, newcomers are refused rather than established contacts evicted. One beacon keeps a contact alive for at most an hour plus the grace period, however far out its stale time is. |
| **Bounded retransmits** | On by default but only for one-to-one chat, which ships off; room messages are not retransmitted unless switched on. At most 500 messages await a receipt, each for at most the retry window, at a doubling interval, and retransmits yield to the outbound rate limit. |
| **Bounded announcements** | At most 200 users announced, only while actually in a conversation (each expiring on its own TTL) or, if `meshPresenceRooms` is on, in a room that relays onto the mesh. The account directory is never beaconed. |
| **Bounded waiting** | At most 1,000 operators remembered, 100 messages waiting for one operator and 1,000 in all, each for at most `holdMessagesHours`; a message refused or given up on goes back to its sender with an error, never silently. |
| **Search for local users only** | Off by default. When on, only this server's users who can see the contact list may search; others get `forbidden`. |
| **Stored data** | Remembered operators (UID, callsign, team, role, first and last heard) and waiting messages (the whole stanza, body included) are kept in Openfire's database until sent, returned or forgotten. Nothing else the bridge handles is stored. |
| **Ignored senders and TAK Servers** | `ignoredSources` and `takServers` keep every frame from the listed addresses or subnets out of the bridge before any processing (a TAK Server's beacons only name operators), on the multicast groups and the unicast port alike. Literal addresses only, never resolved through DNS. |
| **Loop prevention** | Own-UID prefix, `<_flow-tags_>` marker, and recently-seen UID suppression — any one of which stops an echo. |
| **Nothing written to LDAP/AD** | The plugin's own group holds the contacts; LDAP groups are named only as the *audience*. The group provider is left exactly as configured. |
| **Nothing persisted per user** | Shared-group roster items live in memory, so a contact going off the air leaves nothing behind in anyone's stored roster. |
| **Admin CSRF** | `<csrfProtectionEnabled>` in the plugin descriptor; `PluginServlet` checks the token before it dispatches to any of the three JSPs. |
| **Log-safe** | Control characters in mesh-supplied text (callsigns, UIDs, team names) are folded before it reaches `openfire.log`, so a sender cannot forge log lines. Message bodies are never logged. |
| **Unknown detail preserved, not executed** | Unrecognised CoT detail XML is carried verbatim through a decode/encode round trip; nothing in it is interpreted. |

---

## How it works

**Inbound**

```
                       ATAK / WinTAK on the radio mesh
   ┌────────────────────────┬─────────────────────────┬────────────────────────┐
   │ UDP 239.2.3.1:6969     │ UDP 224.10.10.1:17012   │ TCP :4242              │
   │ situational awareness  │ GeoChat                 │ direct replies         │
   ▼                        ▼                         ▼
   └──── MulticastTransport (join / send) ────┘   UnicastCotServer (accept)
                        │                                 │
                        └───────────► TakFrame ◄──────────┘
                             0xbf? → protobuf : XML
                                      │
              ┌───────────────────────┼───────────────────────┐
              ▼                       ▼                       ▼
     MeshContactRegistry        GeoChatIngress        DirectMessageBridge
     who is on the air:         b-t-f → the room      b-t-f naming one of
     callsign, team, expiry     bound to that         our synthetic UIDs
              │                 conversation                  │
    ┌─────────┴─────────┐               │                     │
    ▼                   ▼               ▼                     ▼
MeshRosterGroup   MeshPresenceBridge   MucInjector      1:1 chat message,
contact lists     room occupants       ────────────────────────────────────
                                       both delivered through MeshComponent,
                                       which owns mesh.<domain>
```

**Outbound**

```
room message ──► GeoChatEgress ─────────────► b-t-f ─────► GeoChat multicast
1:1 message  ──► GeoChatEgress.sendDirect ──► b-t-f + marti/dest ──┘
XMPP user    ──► MeshContactBeacon ─────────► a-f-G-U-C ──► SA multicast
```

**Identity.** An XMPP user appears on the mesh as a chat-only contact: a stable synthetic CoT UID
(`OPENFIRE.<12 hex of sha-256(bare JID)>`) with their MUC nickname as the callsign. The UID is
derived, not random, because ATAK correlates contacts by UID — a user whose identity changed on
every restart would fragment into many contacts in every operator's client. It is also what makes
the reverse direction work: an inbound GeoChat naming that UID in `chatgrp` or `__chat@id` resolves
straight back to the user, so a rename or a nickname change never breaks a conversation.

Position beacons are emitted only for users actually in a private conversation, or in a bridged
room when `meshPresenceRooms` is on, and only when *Announce
chatting users on the mesh* is on. Without it, XMPP users cost no recurring radio
bandwidth and appear on nobody's map.

**Mesh operators** are addressed as `<callsign>@mesh.<domain>` and displayed by their callsign. They
are real MUC occupants, real roster contacts, and answer `vcard-temp` — all built from the beacons
the plugin is already receiving, which costs nothing extra on the wire.

---

## The protocol, as implemented

Researched from primary sources (ATAK-CIV `takproto/README.md` and
`commoncommo/core/impl/protobuf/*.proto`, takproto.readthedocs.io, real captures published by
FreeTAKServer and meshtastic/TAKPacket-SDK), and since confirmed against live ATAK/WinTAK clients —
see [Status](#status).

| | |
|---|---|
| SA / position multicast | `239.2.3.1:6969` |
| GeoChat multicast | `224.10.10.1:17012` — a different group *and* port |
| Direct CoT | TCP `4242`, inbound only |
| Format detection | first byte `0xbf` → TAK frame, else XML (`0xbf` is never a valid leading UTF-8 byte) |
| Mesh framing | `0xbf <version varint> 0xbf <TakMessage>` — **UDP multicast *and* TCP peer-to-peer** |
| Stream framing | `0xbf <length varint> <TakMessage>` — TAK **Server** connections; decoded, never produced |
| GeoChat type | `b-t-f`; receipts `b-t-f-d` (delivered), `b-t-f-r` (read), bridged for one-to-one chat (see [Delivery](#delivery-receipts-and-retransmits)) |
| Contact type | `a-f-G-U-C` — friendly ground unit, the only family ATAK accepts as a contact |
| Version negotiation | broadcast `TakControl` ≥ every 60 s; transmit at the highest version *all* peers support, else XML. A zero in either version field means version **1**, not 0. |

**Transport does not decide layout.** The tempting assumption — multicast means mesh framing, TCP
means stream framing — is wrong, and was a real bug: an ATAK client answering a private message
opens a TCP connection and writes a **mesh**-framed event. The two are told apart by the byte
*after* the varint: a second `0xbf` means the varint was a version, anything else means it was a
length. Mesh framing carries no length, so on a stream it runs to EOF, which is well defined because
ATAK opens a connection, writes one event, and closes.

### The detail split

Protobuf models only six children of `<detail>` as typed messages — `contact`, `__group`,
`precisionlocation`, `status`, `takv`, `track`. Everything else travels as `xmlDetail`, an opaque
XML fragment, and **all of GeoChat's payload lands there** (`__chat`, `chatgrp`, `remarks`, `marti`,
`link`). So chat looks identical whichever wire format carried it, which is why the codec normalises
everything to a dom4j `<detail>` tree and the bridge above it never has to care.

The conversion rule is all-or-nothing, and this implementation follows it literally: an element is
converted to its typed message only if it appears exactly once, has no children, and carries no
attribute the message cannot represent. A `<contact>` that also has a `phone` attribute therefore
travels whole in `xmlDetail` rather than being silently truncated. That is also what makes an
unknown detail child survive a decode/encode round trip untouched.

---

## Project layout

```
src/main/java/.../samessage/
  SAMessagePlugin, SAMessageManager      lifecycle + wiring
  SAMessageProperties                    SystemProperty registry
  LogSafe                                folds mesh-supplied text before it reaches the log
  Sha256                                 the digest synthetic UIDs and mesh addresses derive from
  SAMessageFileConfig                    the <samessage> block in openfire.xml
  RoomBinding, RoomBindingStore          which room follows which ATAK conversation
  RoomDefaults                           naming rules applied at room creation
  MucEventBridge                         the single MUCEventListener
  cot/                                   CoT model, XML codec, protobuf codec, framing, GeoChat
    TakFrame                             mesh / stream / XML framing, both transports
    ProtoWire, TakProtobuf               protobuf without protobuf-java
    XmlText                              replaces characters XML 1.0 cannot carry
  net/
    MulticastTransport                   join / send, one socket per group
    UnicastCotServer                     TCP 4242, where operators' replies arrive
    ProtocolNegotiator                   TakControl, version selection
  mesh/                                  contact registry and expiry
    KnownContacts, KnownContact          operators remembered while off the air
    ContactStore, DbContactStore         storage for both, in Openfire's database
  bridge/
    GeoChatIngress, GeoChatEgress        room traffic, both directions
    DirectMessageBridge                  one-to-one chat, both directions
    MeshComponent                        the mesh.<domain> XMPP component
    HeldMessages                         messages waiting for an operator off the air
    MeshSearch                           the XEP-0055 search over known operators
    MeshContactFeed                      the contact feed TAKconvo reads
    MeshRosterGroup                      the shared group behind contact lists
    MeshContactBeacon                    announces XMPP users onto the mesh
    MeshPresenceBridge, MucInjector      who occupies which room, and the mechanics
    LoopGuard, RateLimiter               echo suppression, load shedding
src/main/resources/
  plugin.xml                             Openfire plugin descriptor
  readme.html                            in-console usage documentation
  samessage_i18n.properties              property descriptions (PropertyBundleTest enforces them)
src/main/database/                       schema scripts Openfire runs when it first loads the plugin
src/main/webapp/                         three admin console JSPs
src/test/java/                           357 tests, no server required
docs/
  java-code-standards.md                 the standard this repo is reviewed against
  design-notes.md                        why the code is the way it is
  takconvo-mesh-contacts.md              the contact-feed protocol, for client developers
```

---

## Code standards

[`docs/java-code-standards.md`](docs/java-code-standards.md) is the standard this code is written and
reviewed against: the ranked list of common Java defects, then the agreed canon — Oracle, Google,
*Effective Java*, SEI CERT, OWASP, SonarSource — with every item marked **PASS**, **GAP** or
**JUSTIFIED** for this repo, then the house rules for comments, readability and error handling,
each with its source. It is shared with the sister Openfire-federation plugin.

Read it before a review or a cleanup. The PASS list exists to stop deliberate decisions being
"fixed" back. For example:
- every `catch (RuntimeException)` left in the code is a classified isolation barrier that a server
  plugin needs;
- `MeshContact.displayName()` is raw on purpose, because addresses are built from it;
- the admin JSPs put mesh-supplied values in element text, never attributes, because
  `escapeHTMLTags` escapes `<` and `>` and nothing else.

[`docs/design-notes.md`](docs/design-notes.md) explains why the code is built the way it is, from
mesh operators being real room occupants to contact expiry ignoring the sender's clock.

---

## Status

Working, and **confirmed against real ATAK/WinTAK clients** on the deployment this was built for:
multicast defaults, protobuf mesh framing, bridged rooms, contact lists, and one-to-one chat in both
directions. The reply path in particular was found broken against a live client and fixed in 0.2.3 —
ATAK answers a private message with mesh framing over TCP, not the stream framing a TCP connection
suggests.

Open items:

1. **`remarks@source`** — outbound messages use `BAO.F.ATAK.<uid>`, chosen for maximum compatibility
   on the theory that the UID already identifies us unambiguously. Still not confirmed against how
   ATAK parses the field.
2. **Receipts and retransmits** (0.3.5): WinTAK 5.5's receipts reach XMPP users, and the receipts
   the bridge sends now copy WinTAK's own format from a capture; see
   [Delivery](#delivery-receipts-and-retransmits). Still to confirm on a live client: that WinTAK
   ticks the bridge's receipts in that form, that ATAK on Android does too, that clients send
   receipts for one-to-one chat only, and that a retransmitted message shows once.
3. **Contact lists on an LDAP-backed server** need `HybridGroupProvider` chained in before the
   plugin's group can be created; until then the settings page reports it rather than failing
   silently. See [With LDAP or Active Directory](#with-ldap-or-active-directory).
4. **Operators off the air and search** (0.4.0): the schema installs on PostgreSQL and operators
   are stored, confirmed on the deployment this was built for. Still to confirm against live
   clients: that a message held while WinTAK was closed arrives when it is reopened, and that a
   client's user search finds the operators. The other database scripts are tested only on
   HSQLDB.
5. **Sending as a relayed operator** (0.4.2): confirmed live with WinTAK on the mesh and ATAK with
   TAKconvo behind a TAK Server. WinTAK receives from the relayed HUGO, replies, and can write
   first, and every message reaches the XMPP user. Still to confirm: what a TAK Server that also
   listens to the mesh does with the bridge's copies of its beacons when the firewall rule the
   settings page suggests (0.4.3) is not in place.
6. **The multicast ports are bound to the wildcard address.** UDP 6969 and 17012 accept unicast
   datagrams arriving on *any* interface, not only the mesh one, so firewall them to the mesh
   interface on a multi-homed host. Unlike TCP 4242, they cannot simply be bound to one address
   without losing multicast reception on some stacks.

The codec preserves unknown detail XML verbatim rather than dropping it, so version drift between
ATAK builds degrades gracefully rather than losing data.

---

## License

Apache License 2.0.
