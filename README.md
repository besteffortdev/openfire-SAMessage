# Openfire SA Message — ATAK GeoChat bridge

Bridges **ATAK / WinTAK GeoChat** on a radio mesh into **Openfire MUC rooms**, so operators inside
the mesh and users connected over the VPN can talk to each other. Neither side installs anything or
changes how it works: ATAK operators use GeoChat as normal, XMPP users use their normal client.

There is no TAK Server involved. The plugin joins the ATAK multicast groups directly on one of the
Openfire host's network interfaces and speaks Cursor-on-Target on the wire.

---

## How it works

```
mesh NIC ──224.10.10.1:17012 (GeoChat)──┐
         ──239.2.3.1:6969   (SA)────────┤
                                        ▼
                              MulticastTransport
                          (join / send, one socket per group)
                                        │
                                    TakFrame
                     (0xbf? → protobuf : XML — auto-detected)
                                        │
                    ┌───────────────────┴────────────────────┐
                    ▼                                        ▼
          MeshContactRegistry                         GeoChatIngress
     (position beacons → who is on air,          (b-t-f → room lookup →
      callsign, team, expiry)                     inject into the MUC room)
                    │                                        │
                    └──────► virtual MUC occupants ◄─────────┘
                                        │
                                 RoomBindingStore
                          (which room follows which conversation)
                                        ▲
                                        │
                                 GeoChatEgress
                  (room message → CoT GeoChat → transmit on the mesh)
```

**Identity.** An XMPP user appears on the mesh as a chat-only contact: a stable synthetic CoT UID
(`OPENFIRE.<12 hex of sha-256(bare JID)>`) with their MUC nickname as the callsign. The UID is
derived, not random, because ATAK correlates contacts by UID — a user whose identity changed on
every restart would fragment into many contacts in every operator's client. No position beacons are
ever emitted for XMPP users, so they cost no recurring radio bandwidth and do not clutter anyone's
map.

**Mesh operators** appear in the room as virtual occupants named by their callsign, built from the
position beacons the plugin is already receiving — this costs nothing on the wire.

**Loop prevention** is belt and braces: everything transmitted carries both a known UID prefix and
a `<_flow-tags_>` marker, either of which identifies our own echo, and recently-seen message UIDs
are suppressed so ATAK's retransmits and overlapping radio coverage do not duplicate messages.

---

## Requirements

- Openfire 5.0.5 or later.
- The Openfire host needs an interface on the mesh segment and must be able to join the multicast
  groups.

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

## Setup

1. Deploy the plugin (`./deploy.sh`). It ships **disabled**, so pushing it to a whole fleet is
   inert.
2. On the mesh-connected server: **Group Chat → ATAK Bridge**. Tick *Run the bridge on this
   server*, set the network interface, save. The status panel should say "Listening on the mesh"
   and mesh contacts should start appearing within a beacon interval.
3. Bind a room: **Group Chat → Room Summary → (pick a room) → ATAK Bridge**. Choose the ATAK
   conversation — `All Chat Rooms` for the broadcast everyone sees, or a team name (`Cyan`, `Red`,
   …) for that team's chat. The field offers the teams currently seen on the mesh.
4. Optional — **Group Chat → ATAK Bridge Defaults**: naming rules like `cyan-*=Cyan` bridge rooms
   automatically the moment they are created, which covers the room-creation case (Openfire's
   "Create New Room" page is a core precompiled JSP that a plugin cannot add fields to).

### Settings worth knowing

| Setting | Default | Why |
|---|---|---|
| Wire format | Negotiate | Protobuf is ~⅓ the size of XML. Negotiation drops to XML if any peer needs it — one legacy client forces the whole segment down, which is what the protocol specifies. |
| Outbound limit | 60/min | A busy room outruns a radio link. Excess is **dropped, not queued** — a tactical message delivered minutes late is worse than not delivered. |
| Contact grace | 60 s | Added to each beacon's own expiry, so one lost packet does not make someone flicker out of the room roster. |
| Multicast TTL | 1 | Local segment, matching ATAK. Raise only if the mesh routes multicast between subnets. |

---

## The protocol, as implemented

Researched from primary sources (ATAK-CIV `takproto/README.md` and `commoncommo/core/impl/protobuf/*.proto`,
takproto.readthedocs.io, real captures published by FreeTAKServer and meshtastic/TAKPacket-SDK).
**Not yet confirmed against a capture from this deployment's own clients** — see *Status* below.

| | |
|---|---|
| SA / position multicast | `239.2.3.1:6969` |
| GeoChat multicast | `224.10.10.1:17012` — a different group *and* port |
| Format detection | first byte `0xbf` → TAK frame, else XML (`0xbf` is never a valid leading UTF-8 byte) |
| Mesh framing | `0xbf <version varint> 0xbf <TakMessage>` |
| Stream framing | `0xbf <length varint> <TakMessage>` — TCP only; recognised and reported, not produced |
| GeoChat type | `b-t-f`; receipts `b-t-f-d` (delivered), `b-t-f-r` (read), both ignored |
| Version negotiation | broadcast `TakControl` ≥ every 60 s; transmit at the highest version *all* peers support, else XML. A zero in either version field means version **1**, not 0. |

### The detail split

Protobuf models only six children of `<detail>` as typed messages — `contact`, `__group`,
`precisionlocation`, `status`, `takv`, `track`. Everything else travels as `xmlDetail`, an opaque
XML fragment, and **all of GeoChat's payload lands there** (`__chat`, `chatgrp`, `remarks`,
`marti`, `link`). So chat looks identical whichever wire format carried it, which is why the codec
normalises everything to a dom4j `<detail>` tree and the bridge above it never has to care.

The conversion rule is all-or-nothing, and this implementation follows it literally: an element is
converted to its typed message only if it appears exactly once, has no children, and carries no
attribute the message cannot represent. A `<contact>` that also has a `phone` attribute therefore
travels whole in `xmlDetail` rather than being silently truncated. That is also what makes an
unknown detail child survive a decode/encode round trip untouched.

---

## Building

```bash
mvn package         # → target/samessage.jar (the Openfire plugin archive)
mvn test            # 61 tests, no server required
mvn -o clean package    # must also pass: offline builds are a supported path
./deploy.sh         # build + push + verify the reload on every server
./deploy.sh --only 192.0.2.1   # just one host
```

There is deliberately **no bundled runtime dependency** — in particular no `protobuf-java`.
Openfire's own POM excludes `com.google.protobuf:protobuf-java`, so it is not on the server
classloader and would have to be shipped in `lib/` along with a protoc binary in the build. The TAK
schema is ten flat proto3 messages of strings, doubles and varints, so
[`ProtoWire`](src/main/java/com/igniterealtime/openfire/plugin/samessage/cot/ProtoWire.java) and
[`TakProtobuf`](src/main/java/com/igniterealtime/openfire/plugin/samessage/cot/TakProtobuf.java)
decode it directly. That keeps offline builds working and the plugin jar at ~115 KB.

Admin JSPs are precompiled by `jetty-ee8-jspc-maven-plugin` (EE8, not EE10 — Openfire 5 runs
Jetty 12's EE8 layer, which keeps `javax.servlet`). Openfire's `PluginServlet` never compiles JSPs
at runtime; it only serves pages registered in `web/WEB-INF/web.xml`, so the **merged** web.xml the
jspc plugin writes to `target/` is what the assembly ships — not the source one.

### Layout

```
src/main/java/.../samessage/
  SAMessagePlugin, SAMessageManager      lifecycle + wiring
  SAMessageProperties                    SystemProperty registry
  RoomBinding, RoomBindingStore          which room follows which ATAK conversation
  RoomDefaults                           naming rules applied at room creation
  MucEventBridge                         the single MUCEventListener
  cot/                                   CoT model, XML codec, protobuf codec, framing, GeoChat
  net/                                   multicast transport, protocol negotiation
  mesh/                                  contact registry
  bridge/                                ingress, egress, MUC injection, loop guard, rate limiter
src/main/webapp/                         three admin console JSPs
src/test/java/                           61 tests
```

---

## Status

Working and fully tested offline; **not yet run against real ATAK clients.** Two things to settle
against a packet capture between two real ATAK/WinTAK clients:

1. **Multicast defaults** — confirm this deployment's clients really use `239.2.3.1:6969` and
   `224.10.10.1:17012`, and whether they send protobuf or XML.
2. **`remarks@source`** — outbound messages currently use `BAO.F.ATAK.<uid>`, chosen for maximum
   compatibility on the theory that the UID already identifies us unambiguously. Worth confirming
   how ATAK actually parses that field.

The codec preserves unknown detail XML verbatim rather than dropping it, so version drift between
ATAK builds degrades gracefully rather than losing data.
