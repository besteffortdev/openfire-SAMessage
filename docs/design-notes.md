# Design notes

Why the code is the way it is. The Javadoc says what each class does; this file keeps the reasoning
behind it, much of it learned the hard way, which used to sit in long code comments. Read the
relevant section before changing that part. User-facing behaviour is in the [README](../README.md),
and the coding standard is in [java-code-standards.md](java-code-standards.md).

- [Plugin lifecycle](#plugin-lifecycle)
- [Mesh operators in Openfire](#mesh-operators-in-openfire)
- [Addresses and names](#addresses-and-names)
- [Contact lists](#contact-lists)
- [One-to-one chat](#one-to-one-chat)
- [Contact tracking](#contact-tracking)
- [Wire format](#wire-format)
- [Hostile input](#hostile-input)
- [Loop prevention](#loop-prevention)
- [Admin console](#admin-console)
- [Defaults](#defaults)

## Plugin lifecycle

- **A failed start stays loaded.** Openfire registers a plugin's admin pages only after
  `initializePlugin` returns: in the 5.0.5 `PluginManager.loadPlugin`, `AdminConsole.addModel` runs
  after it, inside the same `catch (Throwable)`. A start that threw would therefore take the pages
  needed to fix the configuration with it. `SAMessagePlugin` catches the failure, stops whatever the
  partial start had registered (MUC listener, mesh component, scheduler), and stays loaded without a
  manager; the pages then say the bridge is not running. An `Error` is rolled back and rethrown.
- **Start order matters.** `SAMessageManager.start` applies the `openfire.xml` block before reading
  any property. It builds `DirectMessageBridge` before the mesh component starts, because a probe
  answered without it reports every contact as gone. It starts the injector before the MUC
  listener, which asks it on every room event whether a JID is a mesh JID, and it creates the
  scheduler before the listener, which runs its roster work there rather than on Openfire's MUC
  threads.
- **Stop order matters.** The listener goes first, so the withdrawals do not re-enter it. Then
  presence, the roster group and the occupants, while the domain is still ours to send from. A mesh
  occupant has no session, so one that is not withdrawn stays in its room until the server restarts.
  Each step runs even if an earlier one failed.
- **Scheduled tasks are guarded.** `ScheduledExecutorService` cancels a repeating task permanently,
  and silently, the first time it throws (CERT TPS03-J). Before 0.3.0, two of the three tasks had no
  barrier, so contacts could have stopped expiring with nothing in the log.
- **`SAMessageProperties.PLUGIN` must equal plugin.xml's `<name>`.** On unload Openfire calls
  `SystemProperty.removePropertiesForPlugin` with the display name. Registering under anything else
  (the lower-case directory name is the tempting mistake) means unload removes nothing, and the next
  hot reload fails in the static initialiser with "A SystemProperty already exists". Registration
  also adopts an instance a failed load left behind, so a duplicate can never stop the plugin loading.
- **`STARTED_MARKER` is what `deploy.sh` waits for.** Openfire's plugin monitor can extract a new JAR
  while the old code keeps running, so the plugin.xml on disk proves nothing; a start line stamped
  after the JAR swap does.

## Mesh operators in Openfire

- **They are real MUC occupants.** An earlier version fabricated presence and wrote it straight to
  client sessions. Clients drew an occupant, but `room.getOccupants()` never contained one, so
  nothing that reads server-side room state could see mesh operators. That included the sister
  federation plugin, which propagates a room's roster by iterating that collection. MUC sends the
  roster, subject, messages and presence to each occupant's real address, so an occupant needs a
  routable JID: `MeshComponent` owns `mesh.<domain>` and answers for every address under it.
- **Joins are routed stanzas, not `MUCRoom.joinRoom()`.** The federation plugin sees a join only
  through its packet interceptor, which sees only routed stanzas. The stanza has also not changed
  since 2002, while Openfire's occupant type was renamed between the version this builds against and
  the one it runs on. `maxchars=0` stops the room replaying its history, once per contact per room on
  every reload, to an address that discards it.
- **No membership is tracked.** Whether a contact is in a room, and under what nickname, is asked of
  the room every time. Openfire routes component traffic on the calling thread, so a join is complete
  when `route()` returns and can be confirmed at once; a private map would be a second source of
  truth to drift.
- **Ghosts are swept.** Nothing detects a mesh occupant's disconnection, so a plugin killed without
  leaving its rooms leaves occupants behind. `MucInjector.start` claims the domain and then withdraws
  every mesh occupant on the server, in that order, because a leave sent before the domain is ours
  has the room replying into a domain with no route.
- **Most of what the component receives is discarded.** Room traffic addressed to a mesh occupant is
  the room echoing what the mesh already sent, and relaying it would loop. The component answers only:
  - errors, which is how MUC refuses a join;
  - presence probes;
  - subscriptions, approved on sight because everything on a mesh segment is public, except for a
    shared-group contact, whose subscription Openfire owns and refuses to have changed;
  - disco and vCard queries;
  - one-to-one messages.

  A room's refusal is logged as a warning that names the cause (a nickname clash, a members-only or
  password-protected room, a ban), because it is a configuration problem an admin can fix.
- **Departures are pushed.** Openfire probes a shared-group contact at login and when it is added,
  which covers a contact appearing. Nothing probes for one going away, so the component remembers who
  asked (for 30 minutes, at most 5,000 bare JIDs) and pushes the departure to them.
- **Temporary rooms are released.** Mesh contacts never leave on their own, so when the last real
  occupant of a non-persistent room leaves, they are withdrawn and the room can close.

## Addresses and names

- **`<callsign>@mesh.<domain>/<uid hash>`.** The bare JID is what people see: clients show it in a
  non-anonymous room, and archives attribute to it. A callsign is the name an operator goes by, where
  a WinTAK machine SID says nothing. But callsigns are neither unique nor fixed. Two operators called
  BLAZER would share one full JID, which MUC merges into a single occupant, and a rename would
  strand the old occupant. The UID hash in the resource makes every contact's full JID unique and
  stable. A rename is then a real change of address, withdrawn under the old callsign before the new
  one is announced.
- **The node is a lossy rendering of the callsign:** lower-cased, punctuation turned to dashes, at
  most 60 characters. So lookups recompute the node from each live contact instead of comparing
  callsigns. The name Openfire shows comes from the live contact, not the node, so "Alpha 1" is not
  displayed as "alpha-1". A node built from a UID gets a hash appended whenever sanitising or
  truncating altered it, so two hostile UIDs cannot collide onto one address.
- **A nickname clash in a room** gets a suffix from the UID hash, so the same contact keeps the same
  name across reloads.
- **XMPP users get a synthetic UID,** `OPENFIRE.<12 hex of sha-256(bare JID)>`:
  - derived rather than random, because ATAK correlates contacts, messages and receipts by UID, and a
    changing one would split a user into many contacts;
  - hashed, so account names are not broadcast in clear.

  Every UID the bridge mints is recorded so a reply can be routed back. Up to 5,000 accounts are also
  indexed up front, so an operator can be the one to start a conversation.

## Contact lists

Mesh operators reach contact lists through one plugin-owned shared group whose membership tracks who
is on the air. A roster item that exists only because of a shared group is built in memory and never
stored per user, so a contact going off the air leaves nothing behind.

- **Nothing is written to LDAP.** Wrapping Openfire's group provider was rejected: it is resolved
  before any plugin loads, so every LDAP group would read as empty until then. Existing groups are
  only named as the audience (`visibleTo`). On an LDAP-backed server the plugin's own group needs
  `HybridGroupProvider`; see the README, "With LDAP or Active Directory".
- **The group is reconciled on start,** which clears members left by a bridge that died without
  stopping. On stop it is emptied but kept, because other settings may name it.

## One-to-one chat

- **The two directions use different transports.** A message to an operator goes out as GeoChat on
  the multicast group. The reply comes back over TCP to the `endpoint` the XMPP user's contact beacon
  advertised; with nothing listening, every reply would be met with a TCP reset.
- **A private message needs three parts** to stay private:
  - the chatroom is the recipient's callsign;
  - `chatgrp` names both UIDs, which threads the reply;
  - `marti/dest` addresses it, so other clients on the segment do not display it.
- **ATAK opens a private conversation only with a known contact,** and contacts come only from
  situational-awareness beacons. So `MeshContactBeacon` announces an XMPP user while they are in a
  conversation: at once when it starts, every 20 seconds after that, and expired as soon as the
  conversation has been quiet for the active TTL. Beaconing the whole directory was rejected, because
  the radio link is the scarce resource. Beacons carry no position, as from an ATAK client with no GPS
  fix, but they are still map markers. That is why announced users get their own team, which
  operators can hide.
- **A direct message is recognised before the room bindings are consulted.** An operator's reply
  carries our callsign as its chatroom, which may also name a bound room.

## Contact tracking

- **Expiry uses the beacon's interval, not its timestamp.** Mesh devices often have no time source.
  A WinTAK client 44 minutes behind the host sent beacons already stale on arrival, so each 3-second
  beacon recreated the contact and each 15-second sweep evicted it, flapping the occupant in and out
  of the room. The interval `stale − start` is measured on our clock and capped at an hour. The grace
  period (60 s by default) does most of the work for clients that beacon every few seconds.
- **The caps refuse newcomers rather than evict.** At 500 contacts, new UIDs are refused while
  existing contacts keep updating; evicting the oldest would let a flood push real operators out of
  their rooms. A refused sender's chat is dropped too, since relaying it would add the sender to the
  room as an occupant no expiry removes. The protocol peer table is capped at 1,000 the same way.

## Wire format

- **Format detection.** A first byte of `0xbf` means a TAK frame; well-formed UTF-8 XML cannot start
  with it. The byte after the varint tells mesh framing (another `0xbf`) from stream framing.
- **Transport does not decide framing.** An ATAK client answering a private message opens a TCP
  connection and writes mesh framing, not the stream framing a TAK server uses. Assuming otherwise
  made every reply undecodable in 0.2.2. Mesh framing has no length, so on a stream it runs to the end
  of the connection, which ATAK closes after one event.
- **The detail split follows the spec literally.** An element becomes a typed protobuf message only
  if it appears once, has no children and carries no attribute the message cannot represent.
  Everything else travels in `xmlDetail`, so unknown detail survives a round trip. On decode, the XML
  copy wins over a typed duplicate. Proto3 omits zero values, so an absent altitude decodes as 0, not
  the 9999999 sentinel, and a typed message with every field at its default is dropped.
- **Version negotiation.** The bridge transmits at the highest version that every peer heard in the
  last three announcement intervals can decode.
  - A peer that has sent only XML counts as XML-only: guessing too high loses messages, while
    guessing too low only costs bytes.
  - The spec reads a zero version field as version 1, so XML-only cannot be written as
    `TakControl(0, 0)`.
  - A chat event's uid is unique per message, so the sender's UID is taken out of it before peers are
    counted.
- **No protobuf-java.** Openfire keeps it off its classpath, and the TAK schema is ten flat messages.
  A small hand-written reader costs less than bundling the library and a protoc build step, and it
  keeps offline builds working.

## Hostile input

Everything from the mesh is an unauthenticated datagram on a shared radio segment.

- **XML parsing.** The reader refuses DTDs and external entities outright (XXE, billion laughs).
  A SAX filter refuses nesting past 64 levels, because dom4j's `createCopy` recurses once per level;
  in 0.3.2 one 63 KB datagram of 9,000 nested elements overflowed the stack. It is a filter rather
  than the JDK's `jdk.xml.maxElementDepth` property, which exists only on the JDK's own parser and is
  an error on the one Openfire may supply.
- **Decoder faults.** The receive loops catch `RuntimeException` and `StackOverflowError` from the
  decoder, by name. An escaping error would end the thread, and the bridge would not hear that group
  again until a reload. The overflow can be caught because it leaves the thread sound;
  `OutOfMemoryError` would not.
- **The TCP listener** allows 32 connections, 4 per source address, 120 s idle between frames and
  30 s per frame. The frame deadline works by setting the socket timeout to whatever is left of it
  before each read, so a connection times out in only one way. A stream cannot resynchronise after a
  bad frame, so the connection is dropped.
- **Protobuf lengths** are checked against the bytes left before anything is allocated.
- **Logging.** Mesh-supplied text goes through `LogSafe` before it reaches the log. Every control
  character becomes `?`, and the value is capped at 300 characters. Characters are replaced rather
  than deleted, so `BLAZER??ADMIN` is obviously wrong on sight.
  - `MeshContact`, `CotEvent`, `TakControl` and `GeoChatMessage` render safely by construction, and
    `GeoChatMessage` leaves out the message text.
  - `MeshContact.displayName()` stays raw, because addresses are built from it. Sanitising it in one
    place would make the log and the address disagree.

## Loop prevention

The bridge recognises its own echoed traffic three independent ways, because each has a gap:
- a UID prefix, which survives a relay that strips unknown detail;
- a `_flow-tags_` marker, which survives a relay that rewrites UIDs;
- a one-minute cache of recent event UIDs, which also catches ATAK's retransmits and overlapping radio
  coverage.

On the XMPP side, a room message from a mesh JID is never relayed back out. Outbound UIDs are
remembered before transmitting, because with loopback or a repeater the echo can arrive before
`send` returns.

## Receipts and retransmits (0.3.5)

- **The receipt format is copied from WinTAK.** The first version was a hedge built without a
  capture: it wrote `__chatreceipt@messageId`, a `link` to the message's event uid and the message
  id as its own uid, and WinTAK 5.5 ignored it. A capture of WinTAK acknowledging our message showed
  its form: `__chat` written as if the acknowledger were sending to the original sender (`chatroom`
  and `id` name that sender, `senderCallsign` and `chatgrp@uid0` the acknowledger, `chatgrp@uid1`
  and `@id` the sender), a `link` to the acknowledger's contact, the message id as the event uid,
  and no `contact` or `marti`. `GeoChatReceipt` now writes exactly that, and still reads
  `__chatreceipt`, `__chat`, a link to the message or the event uid, in that order.
- **A receipt is matched by message id, not filtered by uid.** A client may give its receipt our
  message's uid, which carries our prefix and would be dropped as our own echo. Only our flow tag
  marks our own receipts.
- **Retransmits are the same event.** Same uid, `messageId` and time, so a client keyed on either
  keeps one copy. A new uid per attempt would guarantee duplicates on every client.
- **Read, not delivered, ends the retries.** A delivered receipt slows them to five minutes instead,
  because the one thing a later retransmit can still achieve is prompting the client to re-send a
  read receipt lost on the air. The same reasoning answers an operator's retransmit with its receipt.
- **Rooms are excluded by default** because, as far as is known, clients acknowledge one-to-one chat
  only; tracking a room message would retransmit it for the whole window.
- **Inbound tracking outlives the one-minute duplicate cache.** Keyed by sender UID and message id
  for 24 hours, it also stops a late retransmit from reaching the user twice.
- **A returned message is never a message.** Openfire bounces carry the original body; before
  0.3.5 the component sent that body onto the radio as if the user had written it.

## Admin console

- **CSRF.** `PluginServlet` checks the submitted token against the session's copy and redirects on a
  mismatch, then mints a new token for the response. The pages render that token and never compare
  it; comparing it once rejected every save as an expired session.
- **Escaping depends on context.** Mesh-supplied values go into element text, where
  `StringUtils.escapeHTMLTags` (which escapes only `<` and `>`) is enough. An attribute needs
  `escapeForXML`; a JavaScript or CSS context needs its own escaper.
- **Failures.** An admin action that fails shows a fixed message and logs the exception in full.
- **Room creation.** Openfire's "Create New Room" page cannot be extended by a plugin, so
  `RoomDefaults` naming rules are how a room comes up bridged at creation.

## Defaults

- `receipts` and `retryUntilRead` ship **on**, because they only act on one-to-one chat, which itself
  ships off; `retryRoomMessages` ships off.
- `rosterSharing`, `directMessages` and `meshPresence` ship off, independently. Contact lists, private
  chat and beaconing users onto the air are three separate decisions.
- Rate limits drop rather than queue: a chat message delivered minutes late misleads, and an unbounded
  queue would eventually take the server down.
- The multicast TTL defaults to 8, for a mesh routed across subnets; 1 confines traffic to one segment.
- `remarks@source` defaults to the string a real ATAK client writes. Whether ATAK parses it that way
  is still unconfirmed (README, Status).
- The announced users' `team` must be from ATAK's fixed palette, which the file reader canonicalises,
  because ATAK silently ignores any other value.

## Openfire's MUC recursion on group changes (0.3.5)

- **What happens.** Openfire 5.1 notifies every MUC room when a group gains or loses a member
  (`MUCRoom.memberAdded` / `memberRemoved`). A room holding that member as an occupant sends an
  updated presence with the room's own self-occupant as sender. If the room broadcasts no presence
  for moderators (`rolestobroadcast` without moderator; the lab's busiest room had `0`), the room hands
  that presence back to the self-occupant, whose nickname is null, so `MUCOccupant.send` gives it to
  the room again, without end, until the stack overflows.
- **How it hit the bridge.** A beacon's thread joined the contact to its rooms and then added it to
  the contact-list group. The overflow escaped the listener and ended the SA receive thread, so the
  group went unread (the socket's receive queue filled) and no operator reappeared until a reload.
- **The rule.** A mesh contact's group membership never changes while it is in a room: roster first
  on arrival, rooms first on departure, and a rename swaps group addresses between leaving and
  rejoining. Every group write also runs inside `MucInjector.withoutOccupant`, which steps the contact
  out of any room it is in and back, for the paths that cannot be ordered (switching contact-list
  sharing on while operators are in rooms). Shutdown withdraws occupants before emptying the group.
- **Belt and braces.** The receive threads and the scheduler's tasks catch `StackOverflowError`, which
  leaves a thread sound, so a recursion anywhere under them costs one frame, not the whole group.

## Operators off the air (0.4.0)

- **Why keep them.** A mesh flaps, and an operator who closes WinTAK stops beaconing. Before 0.4.0
  they left contact lists the moment their beacon went stale, so a message written a minute later
  bounced with *not on the air*. Now `KnownContacts` remembers everyone heard, and contact-list
  membership is everyone on the air plus everyone remembered. Rooms still show only who is on the
  air: a room roster is a statement about who can hear the room right now.
- **Who decides.** `MeshPresenceBridge` owns contact-list membership as before. It updates
  `KnownContacts` on every appearance and change. On expiry it takes a remembered contact out of
  the rooms only. It listens for forgetting, which takes a contact out of the lists.
  `MeshContactRegistry` is unchanged and still means "on the air"; everything that transmits asks it.
- **Mesh addresses, not user accounts.** An operator stays an address on the mesh component. A real
  Openfire account would need a password, could be logged into, and cannot be created at all
  through a read-only LDAP user provider, which is what the deployment this was built for uses.
- **Held messages go through the ordinary path.** On the operator's return, `HeldMessages` hands
  each message to `DirectMessageBridge.releaseHeld`. That announces the sender, waits for the
  beacon to settle as a first message always does, transmits, and tracks the message for
  retransmits and receipts. A message arriving for a contact whose queue is not empty joins the
  queue, even if the contact is on the air. Otherwise it would overtake.
  One scheduled task drains the queues; a refusal (for instance the outbound limit) stops it until
  the next tick, so order is never broken.
- **Retransmits pause.** `MeshRetryQueue` asks whether the recipient is on the air. While they are
  not, nothing is sent and the window does not run; on their return what they have not acknowledged
  goes at the next tick. Bounded by the same `holdMessagesHours`, so a message whose recipient never
  returns is still given up on.
- **Storage.** Two tables in Openfire's own database, created by Openfire from
  `database/samessage_<type>.sql` because plugin.xml declares `databaseKey` `samessage`, version
  1. No column is called `uid` or `role` (reserved in Oracle and elsewhere). Writes happen off the
  receive thread: contacts are flushed every minute, and a last-seen time is written only once it
  has moved five minutes, because retention is counted in days. A held message is written when it is
  held and deleted when it is sent or returned. Memory stays authoritative; a failed write is logged
  and costs only what a restart would forget.
- **Ignored senders are forgotten, not just removed.** Otherwise a TAK Server's relayed users would
  now stay in contact lists as operators off the air.
- **TAK Servers have their own list (0.4.2).** In 0.4.1 the relayed identities came from
  `ignoredSources`, so one field both dropped traffic and named the TAK Server, which the settings
  page could not make clear. `takServers` is now the trusted list; `ignoredSources` is a plain filter
  again. An address in both counts as a TAK Server (`SourcePolicy`), so a configuration that still
  lists the server as ignored keeps working once it is added.
- **Relayed identities come from listed TAK Servers only.** Trusting the mesh as well would let
  anyone on the radio beacon an XMPP user's callsign and speak as them. The match is on the nickname the client publishes to PEP (XEP-0172), which is where
  Conversations and TAKconvo put it, then the vCard `NICKNAME`. On an LDAP server the vCard is
  read-only and mapped from directory attributes, so a nickname set in the client never reaches it;
  the first live test failed on exactly that. Both lookups are served from Openfire's caches.
- **Replies come through the bridge, by copying the relayed beacon.** The first build left replies
  to the TAK Server; on the lab WinTAK received HUGO's message and could not answer, because the
  relayed endpoint `*:-1:stcp` needs a server connection a mesh-only client lacks. A beacon of the
  bridge's own under HUGO's UID would have moved him to no position between relayed beacons, so the
  bridge re-sends each relayed beacon instead, unchanged but for the endpoint, straight after the
  original, while the user is signed in or conversing. The lab first copied only during a
  conversation, and WinTAK could not write to HUGO until the user had written; being signed in now
  claims the operator, the online users' nicknames read at most every 30 s. A copy is recognised coming back by our flow tag and by
  the original's time, so it cannot loop through the TAK Server. A relayed UID is never withdrawn.
- **A relayed UID addresses a user only as a private conversation's id.** Team chat names every team
  member in `chatgrp`; matching relayed UIDs there would turn a team message into a private one.
- **Search lives on the mesh component.** A second disco identity, `directory/user`, rather than a
  separate component: the federation plugin already owns `directory.<domain>`. The form and result
  fields copy that directory's, because the user's client was changed to search every directory and
  reads them the same way.

## Mesh contact feed (0.5.0)

- **Why a feed at all.** ATAK with TAKconvo, connected to a TAK Server, sees mesh operators as ATAK
  contacts relayed by that server, with no `xmppUsername`, and cannot message them: the TAK Server
  routes direct messages only to its own streaming clients (5.8, read from the server's code), and
  the operators' clients cannot reach a server-relayed contact either. The bridge already gives each
  operator an address; the feed tells TAKconvo which UID has which address.
- **Keyed by CoT UID.** The TAK Server relays the operator's own beacon, so the UID TAKconvo sees is
  the one the bridge knows. A callsign plus the suffix was the first idea, but the address node is a
  lossy rendering of the callsign and two operators can share one; the UID is exact.
- **A custom namespace on the component, not PubSub or the roster.** The roster is exactly what the
  admin wanted to keep separate: operators must be addressable without being pushed into anyone's
  contact list. PubSub would need nodes, access models and item storage in Openfire's service for a
  list that already lives in memory. The namespace uses the experimental `urn:x-` form because it is
  private to this plugin.
- **Pushes are IQ sets to one resource.** A message would show up in every client of the user, some
  of which render headlines. An IQ needs an answer, and an error answer is the unsubscribe signal;
  the session is also checked before each push, so a client that vanished is dropped without a
  round trip.
- **Pushes follow the registry's events, not beacons.** Appearance, rename or team change, expiry,
  forgetting: a few stanzas per operator per session instead of one per beacon.
- **Versions, not just pushes.** A phone reconnects often and a push can overtake the answer to a
  subscribe. Every answer and push carries a version, so a client ignores what it already has,
  catches up from the version it stored, and spots a gap in a chain of pushes. The journal keeps
  each operator's latest change only, which is all a client needs and bounds it by operators rather
  than by events; it holds more than the live and remembered limits together, so it only forgets
  operators removed long ago, and a client behind that gets the complete list. The first version is
  the clock in microseconds, so versions keep increasing across restarts without being stored, and a
  stored version from an earlier run is recognised as too old rather than misread.
- **A second's changes per push.** One IQ per operator per subscriber woke every phone 50 times
  when a mesh came up. Pushes are built from the journal, so a burst collapses to each operator's
  latest state, chained in slices of 100 so no stanza grows without bound.
- **The resource decides first.** The node follows the callsign, so a rename invalidated every
  address a client held; the resource is a hash of the UID and stable. Matching by resource first
  makes an old full address still reach its operator; only a hash collision falls back to the node.
- **State is read when a change is recorded (0.5.3), not taken from the event.** Beacons and expiry
  run on different threads, so an expiry delivered late could mark an operator who had just come back
  as gone. Under the feed's lock, whichever event is recorded last sees the final state.
- **Off does not mean lost (0.5.3).** While the feed is off, subscribers stay and their changes stay
  owed; switching it on sends them. A change no event reports, such as loading the stored operators,
  sends the complete list.
- **Mesh text is made safe for XML 1.0 where it is decoded (0.5.3).** Protobuf strings and XML 1.1
  can hold control characters no XML 1.0 stanza may carry, even escaped; one in a callsign made a
  client's parser drop its connection. `XmlText` replaces them with U+FFFD in both decoders, and the
  feed cleans again because operators stored by an earlier version may hold them.
- **The suffix moved to its own section.** It names operators wherever Openfire shows them, which
  is independent of contact-list sharing; the settings page now says so by grouping it with the
  addresses and the feed.
