# Java code standards for this project

The same standard the sister Openfire-federation plugin is reviewed against (its own copy lives at
`docs/java-code-standards.md` in that repo), re-derived against *this* codebase. Two halves that
answer two different questions:

- **Part 1 — what goes wrong.** The ranked list of the most-cited complaints about AI-generated
  Java (2022–2026). Failure-driven; it tells you what to look for in a review.
- **Part 2 — what good looks like.** The widely-agreed Java canon — Oracle, Google, *Effective
  Java*, SEI CERT, OWASP, SonarSource — plus the professional-ethics codes that have concrete
  code-level consequences. Rule-driven; it tells you what to write in the first place.

Every Part 2 item carries this repo's status: **PASS** (checked, don't re-fix), **GAP** (real,
actionable), **JUSTIFIED** (deviates knowingly, reason recorded), or **N/A**.

**What makes this plugin different from its sister**, and it shapes every row below: the federation
plugin's inputs arrive from *configured peers* over authenticated S2S. This plugin's inputs arrive
as **unauthenticated UDP datagrams on a shared radio segment**. There is no handshake, no peer
identity, and no allowlist — anyone within RF range of the mesh is an input. Read every "trust
boundary" row with that in mind: here the boundary is the wire, and it is wide open by design.

---

## Part 1 — The AI-code complaint ranking

Ordered by evidence weight, not by how annoying they feel.

| # | Complaint | Evidence |
|---|---|---|
| 1 | **"Almost right, but not quite"** — plausible logic with a subtly wrong branch | 66% of developers, Stack Overflow Developer Survey 2025 |
| 2 | **Missing or swallowed error handling** | ~2× the human rate (CodeRabbit) |
| 3 | **Security defects** | Veracode: insecure in 45% of tasks; **Java worst at ~72%** |
| 4 | **Duplication instead of reusing an existing helper** | GitClear: duplicated blocks up 8× in 2024 |
| 5 | **God methods / god classes** | Cognitive-complexity violations dominate Sonar scans |
| 6 | Null handling and NPE risk | |
| 7 | Comment noise — restating *what*, never *why* | |
| 8 | Hallucinated APIs and methods | |
| 9 | Missing input validation at trust boundaries | |
| 10 | Style drift within one codebase | |
| 11 | Over-engineering / speculative generality | |
| 12 | Tautological tests that assert the implementation | |
| 13 | Concurrency misuse | |
| 14 | Performance anti-patterns | |
| 15 | Magic numbers | |

Complaint #10 turned out to be the most useful lens on this repo. Three of the four fixes in 0.3.0
were found not by spotting a bug but by noticing that **two sibling call sites disagreed**: one
`SAXReader` factory declared `throws SAXException` and the other `throws Exception`; one SHA-256
call caught `NoSuchAlgorithmException` and the other caught `Exception`; one of three scheduled
tasks had a failure barrier and the other two did not. In each case the stricter sibling was
already right, which makes the drift cheap to resolve and easy to be confident about.

---

## Part 2 — The agreed canon

### Sources and what each is actually good for

| Source | Weight | Use it for |
|---|---|---|
| [Oracle Code Conventions for Java](https://www.oracle.com/java/technologies/javase/codeconventions-namingconventions.html) | Historic baseline (1997, never updated) | Naming and file layout only. Still the reference everyone means by "standard Java naming". |
| [Google Java Style Guide](https://google.github.io/styleguide/javaguide.html) | Enforceable, mechanical | Formatting, and a short list of real rules (no wildcard imports, always braces, never ignore a caught exception silently). Deliberately avoids subjective advice. |
| *Effective Java*, 3rd ed. (Bloch) | The design canon | 90 items / 11 chapters. API design, object lifecycle, exceptions, concurrency. |
| [SEI CERT Oracle Coding Standard for Java](https://cmu-sei.github.io/secure-coding-standards/sei-cert-oracle-coding-standard-for-java/) | The security/robustness canon | ~180 normative rules across 20 categories (IDS, ERR, OBJ, MET, VNA, LCK, THI, FIO, SER, SEC…). |
| [OWASP Secure Coding Practices](https://owasp.org/www-project-secure-coding-practices-quick-reference-guide/) | Checklist | Per-area checklist: input validation, output encoding, error handling and logging, data protection. |
| [SonarSource Java ruleset](https://www.sonarsource.com/blog/top-issues-in-java-projects/) | Empirical | 600+ rules, and — unusually — published data on which violations actually correlate with faults. |
| [ACM Code of Ethics](https://www.acm.org/code-of-ethics) + [ACM/IEEE-CS SE Code](https://www.computer.org/education/code-of-ethics) | Professional obligation | The eight principles and their code-level consequences. |

Openfire itself publishes no checkstyle/PMD config and no CONTRIBUTING.md; its only formally
enforced convention is `.editorconfig` (4-space indent, spaces not tabs, LF, UTF-8, final newline).
For Java style proper, Ignite Realtime maintainers point contributors at
[Smack's guidelines](https://github.com/igniterealtime/Smack/wiki/Guidelines-for-Smack-Developers-and-Contributors)
as the de facto org style. This repo matches both.

A note on the *principles* (DRY, KISS, YAGNI, SOLID): these are **tensions to manage, not rules to
pass**. Treat a "violation" of one as a prompt to justify the trade-off, never as a defect on its own.

---

### A. Exceptions and failure
*CERT ERR-\*, Effective Java ch. 10, Sonar S112/S1166*

| Rule | Status here |
|---|---|
| **ERR07-J** Do not throw `RuntimeException`, `Exception`, or `Throwable` (Sonar S112) | **FIXED in 0.3.0** — `CotXml.reader()` declared `throws Exception` where its sibling `SAMessageFileConfig.hardenedReader()` already declared `throws SAXException`. Now zero `throws Exception` in the tree. |
| **ERR07-J (catch side)** Do not catch `Exception` where a narrower type exists | **MOSTLY COMPLIANT — the raw count is misleading.** See the classification below. Two genuine narrowings landed in 0.3.0; the rest are deliberate isolation barriers. |
| **TPS03-J** Tasks in a thread pool must not fail silently | **FIXED in 0.3.0** — see below. This was the one real robustness defect the audit found. |
| **ERR00-J** Never suppress or ignore a checked exception | **PASS** — no empty catch blocks. Every catch logs or converts. |
| **ERR01-J / IDS15-J** An exception must not expose sensitive info across a trust boundary | **PASS** — nothing is reported back onto the mesh. A failed decode drops the datagram silently; the mesh gets no oracle. |
| **ERR04-J / ERR05-J** Never complete abruptly from `finally` | **PASS** |
| **EJ Item 69** Use exceptions only for exceptional conditions | **PASS** — `CotXml.parseTime` returns 0 for unparseable input rather than throwing; malformed datagrams are an expected condition on a radio link, not an exception. |

#### TPS03-J: the scheduled tasks did not all have a barrier

`SAMessageManager.startTransport` schedules three repeating tasks. `announce()` wrapped its whole
body in a try/catch; `contacts::sweep` and `contactBeacon::beacon` did not. `MeshContactBeacon.send`
guards each *user*, so a beacon failure was contained — but `beacon()` itself, and `sweep()` itself,
could still throw past the executor.

That is not a missed tick. `ScheduledExecutorService` cancels a repeating task **permanently** the
first time its body throws, and does it silently: the exception goes into a `ScheduledFuture` nobody
holds. Mesh contacts would stop expiring, or the version announcement would stop going out, while
the rest of the bridge kept running and the log stayed clean — the exact "fails silently" shape
CERT TPS03-J exists to prevent.

Fixed by a single `guarded(what, task)` wrapper applied at the scheduling site, so the barrier is
visibly uniform across all three rather than being a property each task has to remember. `announce()`
lost its now-redundant inner catch. **This is the one place in the codebase where a broad catch is
not a smell but the requirement** — do not "narrow" it.

#### On the 42 broad catches — classify before touching any

Measured, not counted. The verdict matches the sister project's:

| Category | Roughly | Verdict |
|---|---|---|
| Guards a whole method calling Openfire internals from a plugin/component thread — `SAMessagePlugin.initializePlugin`/`destroyPlugin`, `MeshComponent.process`, `register`/`unregister`, the shutdown steps in `SAMessageManager.stop` | 10 | **Must stay broad.** An exception escaping `MeshComponent.process` reaches Openfire's component dispatcher; one escaping a shutdown step abandons the remaining steps and strands mesh occupants in rooms until the server restarts. |
| The scheduled-task barrier (`guarded`) | 1, covering 3 tasks | **Must stay broad** — required by TPS03-J, as above. |
| Per-item barrier inside a loop: registry listeners, room bindings, per-user beacons, per-binding load | 8 | **Deliberate.** One bad contact, room or stored binding must not abort the batch. |
| Guards Openfire-API or in-memory work that **declares no checked exception** — most of `MeshRosterGroup` (`group.getMembers().add/remove` writes through to the group provider and fails *unchecked* on a read-only provider), `isRoom`, the presence helpers | ~21 | **Nothing to narrow to.** "Narrowing" would mean `catch (RuntimeException)`, which is not an improvement. |
| Converts hostile input into a domain exception — `CotXml.parse`, `parseDetailFragment` | 2 | **Must stay broad**, and now says so in a comment. dom4j may surface a malformed document unchecked; every failure has to leave as `CotParseException` or a hostile packet reaches the receive loop as a `RuntimeException` instead of a dropped datagram. |
| Genuinely narrowable | 2 | **Both fixed in 0.3.0.** `SAMessageManager.ourContactUid` → `NoSuchAlgorithmException` (matching `MeshComponent.shortHash`, which already did); `RoomDefaults.Rule.matches` → `PatternSyntaxException`. |

**Lesson worth keeping:** a linter count of "broad catches" is a prompt to look, not a defect total.
In a server plugin, the boundary where your code is called by someone else's event loop is exactly
where a broad catch belongs. A mechanical sweep here would be a regression.

### B. Security and trust boundaries
*CERT IDS/FIO/SEC/MSC, OWASP*

| Rule | Status here |
|---|---|
| **IDS03-J** Do not log unsanitized user input (log forging) | **FIXED in 0.3.0 — the headline finding.** See below. |
| **IDS17-J** Prevent XML external entity attacks | **PASS** — both `SAXReader` factories disable DOCTYPE declarations and both external-entity classes outright. `CotXml`'s matters far more than its sister's: `SAMessageFileConfig` parses admin-owned `openfire.xml`, but `CotXml` parses **anonymous datagrams**, where XXE and billion-laughs are live, unauthenticated attacks. Verified; do not "harden" again. |
| **IDS16-J** Prevent XML injection | **PASS** — CoT is built through dom4j `Element`/`addAttribute`, never string-concatenated. |
| **IDS00-J** Prevent SQL injection | **N/A** — no direct SQL. |
| **Identifier injection into addresses** | **PASS** — a mesh callsign becomes a JID node only through `MeshComponent.nodeFor`, which folds to `[a-z0-9._-]`, strips leading/trailing dashes and length-caps. `nodeForUid` keeps the mapping injective by appending a hash whenever it had to repair or truncate, so two hostile UIDs cannot be made to collide onto one address. Covered by `MeshOccupantIdentityTest`. |
| **MSC02-J** Generate strong random numbers | **N/A** — no randomness in the plugin; contact identity is SHA-256 of a stable input, not random. No `Math.random()` anywhere. |
| **MSC03-J** Never hard-code sensitive information | **PASS** |
| **OWASP** Validate at the boundary; secure defaults; fail closed | **PASS**, and unusually strong — the master switch and all three outward paths (`rosterSharing`, `directMessages`, `meshPresence`) ship **off** independently, rooms are opt-in per room and per direction, and the unicast listener binds the mesh interface address rather than the wildcard. See [README § Security](../README.md#security). |
| **Resource exhaustion from the wire** | **FIXED in 0.3.3** — 0.3.2 bounded allocation but not recursion, tracked state, or time. `ProtoWire` rejects an over-long length prefix rather than allocating on it; CoT XML is refused past 64 levels of nesting; mesh contacts (500), protocol peers (1,000) and announced contacts (200) are capped, and a beacon's stale interval is capped at an hour; the unicast listener allows 32 connections, 4 per source, 120 s idle between frames and 30 s per frame. See below. |
| **XSS (admin UI)** | **PASS, with a standing caveat.** The mesh-contacts table in `samessage-settings.jsp` renders callsign, team, role and UID — the same untrusted strings as the log-forging finding — through `StringUtils.escapeHTMLTags`. Verified by execution against Openfire 5.0.5: it escapes `<` and `>` only, which **is** sufficient for the `<td>` text context it is used in. The caveat is that it is *not* sufficient in an attribute context, where an unescaped `"` breaks out — see the action list. |

#### Resource exhaustion: three things one sender could exhaust (0.3.3)

Found by attacking the listeners rather than by reading the rules, and the first was confirmed by
doing exactly that against the built plugin:

- **The stack.** A 63 KB datagram of 9,000 nested elements parsed fine, then overflowed dom4j's
  recursive `createCopy`. `StackOverflowError` is not an `Exception`, so it passed both catches in
  `MulticastTransport.receiveLoop` and **killed the receive thread for good**: one packet, and the
  bridge never heard that group again until the plugin was reloaded, while the status page still
  said it was listening. Fixed at the cause — a SAX filter in `CotXml.reader()` refuses depth past
  64 — and at the barrier: `receiveLoop` now catches `RuntimeException | StackOverflowError` from
  the decoder, so the next codec defect costs one datagram, not the listener. The overflow is caught
  by name because it leaves the thread sound; `Throwable` would also swallow `OutOfMemoryError`.
- **Tracked state.** `MeshContactRegistry` had no size bound, and a contact's lifetime was the
  sender's `stale − start`, uncapped. Random UIDs with a century-long stale time became permanent
  room occupants and roster entries. Now 500 contacts and one hour per beacon; when full, newcomers
  are refused rather than real operators evicted, and `GeoChatIngress` drops a refused sender's
  message too — relaying it would join them to the room anyway, as an occupant no expiry removes.
  `ProtocolNegotiator`'s peer table had the same shape and is capped at 1,000.
- **Time.** TCP 4242's 32 slots were one shared pool and the 120 s idle timeout restarted on every
  byte, so one host trickling a byte a minute into 32 connections refused every operator's reply.
  Now 4 connections per source, and a 30 s deadline from a frame's first byte to its last,
  implemented as a socket timeout recomputed before each read so there is still exactly one way a
  connection times out.

#### IDS03-J: mesh-supplied text reached the log verbatim

Callsigns, UIDs, team names and GeoChat bodies reached `Log.*` exactly as the sender wrote them, at
17 call sites across `MucInjector`, `MeshContactRegistry`, `GeoChatIngress`, `DirectMessageBridge`
and `ProtocolNegotiator`. A log line is newline-delimited, so a callsign containing a line break
appends what reads as a second, genuine entry — a fabricated `SECURITY:` line, or a plausible
`mesh contact ADMIN joined ops@conference` that never happened.

**This is worse here than in the sister plugin, and for a reason worth stating.** There, values
arrive as XML attributes, and attribute-value normalization folds a *literal* newline to a space on
its own — only a `&#10;` character reference survives to become a real newline. Here, half the
traffic is TAK protobuf, and `ProtoWire.readString` decodes a length-delimited field straight to
UTF-8. There is no normalization step at all: a raw `0x0A` byte in a `callsign` field reached
`Log.info` untouched. And unlike a federation peer, a mesh sender has no identity to attribute the
forged line to.

Fixed with `LogSafe.text()` — ported from the sister plugin, so the house convention is one helper
with one contract — which folds every ISO control character to `?` and caps the value at 300 chars.
Substitution rather than deletion is deliberate: `BLAZER??ADMIN` is obviously wrong on sight, where
a stripped value looks like something the operator legitimately sent.

Two design notes that are easy to get wrong later:

- **`MeshContact.toString()` sanitises itself**, rather than each of its six call sites remembering
  to. It is a diagnostic rendering and nothing else, so making it safe by construction is what makes
  the guarantee hold for the *next* call site too.
- **`MeshContact.displayName()` stays deliberately raw.** It feeds JID and nickname construction,
  which has its own, stricter sanitising. A value silently altered in the logging path would no
  longer match the address built from it, and the two would disagree about who is in the room.
  `LogSafeTest.displayNameIsNotSanitised` pins this down so it is not "tidied up" later.

`LogSafe` is only for values that crossed the mesh boundary. A JID Openfire itself parsed, a room
name from `openfire.xml`, and a node already through `nodeFor` are clean by construction — wrapping
those would only obscure where the real boundary is. `MeshComponent.reportRefusal` logs
`presence.getTo().getNode()` and is deliberately left unwrapped for exactly that reason.

### C. Concurrency
*CERT VNA/LCK/THI/TSM, Effective Java ch. 11*

| Rule | Status here |
|---|---|
| **VNA02-J / VNA03-J** Compound operations on shared state must be atomic | **PASS** — `MeshContactRegistry` uses `compute`/`remove(key, value)` rather than check-then-act; counters are `AtomicLong`. |
| **TPS03-J** Pool tasks must not fail silently | **FIXED in 0.3.0** — see section A. |
| **LCK00-J** Use private final lock objects | Review item — `synchronized` on `MeshRosterGroup`/`SAMessageManager` methods locks `this`; both are plugin-internal singletons with no external caller to contend with. |
| **THI03-J** Always call `wait()`/`await()` in a loop | **N/A** — no `wait`/`notify`. |
| **EJ Item 78** Synchronize access to shared mutable data | **FIXED in 0.3.1** — `MeshContact`'s cross-thread fields are `volatile` and the registry is a `ConcurrentHashMap`, but `MulticastTransport.endpoints` was a plain `ArrayList` that `start`/`stop` rewrote under the lock while `send`/`stats` read it without one. Every settings save restarts the transport, so a room message relayed at that moment could throw `ConcurrentModificationException` (caught and logged by the egress barrier; the message was dropped). The list is now replaced whole, never mutated. `MulticastTransportTest.survivesRestartUnderLoad` failed on every run against 0.3.0. |
| **Bounded shutdown** | **FIXED in 0.3.1** — `UnicastCotServer.stop` closed only the listening socket, so an open connection lived on until its 120 s idle timeout and could hand one more frame to the listener after the bridge was switched off. `stop` now closes every accepted connection, and a frame read during the stop is dropped. Covered by `UnicastCotServerTest`. |
| **EJ Item 80** Prefer executors and tasks to threads | **PASS** — `ScheduledExecutorService` throughout; `MucEventBridge` moves listener work off the MUC dispatch thread deliberately. |

### D. API and object design
*Effective Java ch. 2–6, CERT OBJ/MET*

| Rule | Status here |
|---|---|
| **OBJ05-J / OBJ13-J** Do not return references to private mutable members | **PASS** — every collection getter copies: `RoomBindingStore.all`, `activeChatrooms`, `forChatroom`, `RoomDefaults.rules`, `MeshContactRegistry.all`, `onTeam`, `ProtocolNegotiator.peerVersions`. Verified; don't re-check. |
| **EJ Item 54** Return empty collections, not null | **PASS** — `List.of()` on every empty path. |
| **EJ Item 17** Minimize mutability | **PASS** for value types — 9 `record`s (`Stats` on five components, `Rule`, `Decoded`, `IngestResult`). |
| **MET09-J** `equals()` implies `hashCode()` | **PASS** — no hand-written `equals`; records generate both. |
| **OBJ01-J / EJ Item 15** Minimize accessibility | **Mostly PASS** — `MeshComponent.nodeFor`/`resourceFor`/`nodeForUid` are package-private so tests can reach them without widening the API. **One deviation:** `MeshContact` exposes public mutable `volatile` fields instead of getters/setters (below). |
| **MET00-J** Validate method arguments | **PASS at the boundary** — every public entry point from the wire null/blank-checks before use. Internal helpers assume, which is acceptable, but keep the boundary obvious from the javadoc. |
| **EJ Item 62** Avoid strings where other types are more appropriate | **PASS** — `MulticastTransport.Channel`, `RoomBinding.Direction` and `PacketError.Condition` are enums; `MeshComponent.reportRefusal` switches on the enum rather than its name specifically so a renamed constant is a compile error rather than a silent default. |

#### `MeshContact`'s public fields — a known deviation

Smack's guidelines say all fields private with getters. `MeshContact` has seven public `volatile`
fields, written by the receive thread through `MeshContactRegistry.compute` and read everywhere.

Left as-is, deliberately. It is a live mutable holder, not a value type: the whole point is that a
reference handed out by `contacts.all()` keeps reflecting the operator's current callsign and
position. Wrapping seven fields in fourteen accessors would not change that contract, would not add
a validation point (the registry is the only writer), and would touch ten files. Recording it as a
knowing deviation is more honest than either churning the code or pretending the rule doesn't apply.

The one thing that *is* enforced: `toString()` is log-safe and `displayName()` is not — see section B.

### E. Readability and maintainability
*Sonar, Google, Oracle*

| Rule | Status here |
|---|---|
| **S1135** No `TODO`/`FIXME` tags | **PASS** — zero. Notable; these are the #1 and #2 most common findings in Sonar's own corpus. |
| **S125** No commented-out code | **PASS** — zero. |
| **S1128** No unused imports | **PASS** |
| **S3740** No raw types | **PASS** |
| **Wildcard imports** | **PASS** — zero. |
| **Parameterized logging** | **PASS** — zero concatenated `Log.*` calls. |
| **S1192** String literals should not be duplicated | **Acceptable, watch it.** The worst offenders are 9 × `"true"`, 8 × `"chatroom"`, 7 × `"uid"`/`"direction"`. The CoT protocol vocabulary is already hoisted into `TakProtobuf`'s field table and `CotXml`'s constants, which is the part that matters — in the large-scale Sonar fault-prediction study S1192 was the **single strongest predictor of faults** among 174 rules despite being rated a minor smell. Do not blindly merge the rest: `"uid"` names both a CoT attribute and a config key, and hoisting those together would couple vocabularies that are free to diverge. |
| **Cognitive complexity** | **Acceptable** — no god methods; the largest class is `MeshComponent` at ~620 lines, and it is a dispatcher whose branches are each short. |
| **Naming conventions** | **PASS** |
| **`.editorconfig` compliance** | **PASS** — 4-space indent, spaces not tabs, LF, UTF-8, final newline. |
| **Javadoc with `@param`/`@return`/`@throws`** | **Partial, and deliberately so** — class-level javadoc is unusually good and explains *why* (`MeshComponent`'s "Why this exists" and "Most of what it receives is discarded" sections are the model). Method-level tags are sparse on internal helpers. Complaint #7 is comment *noise*; this repo has the opposite problem, which is the better one to have. |

### F. Professional obligations that show up in the code
*ACM Code of Ethics; ACM/IEEE-CS Software Engineering Code of Ethics*

These are not style. Each has a specific, checkable code consequence.

| Principle | Code consequence | Status here |
|---|---|---|
| **ACM 1.2 — Avoid harm** | Security controls fail closed, not open. | **PASS** — everything outward ships off; a decode failure drops the datagram rather than passing it on. |
| **ACM 1.3 — Be honest and trustworthy** | The UI must never claim something the code did not do. | **PASS** — the settings page reports the `HybridGroupProvider` prerequisite rather than failing silently. |
| **ACM 1.6 — Respect privacy** | Do not log message bodies or user content. | **GAP, small but real** — `GeoChatIngress` logs a sender and chatroom but not the body, which is right. But this plugin *beacons XMPP users onto a public radio segment* when `meshPresence` is on. That is the privacy question here, and it is addressed by design (opt-in, only while in conversation, TTL-expiring, account directory never beaconed) rather than by a log rule. Worth re-reading whenever that path changes. |
| **ACM 2.5 / SE 3.10 — Adequate testing** | Automated tests proportionate to risk. | **PASS — and this is where the two repos differ most.** 172 tests across 15 classes, covering the codec round trip, framing, nickname derivation, contact expiry, protocol negotiation and now log forging. The sister plugin's largest gap is this repo's strongest area; refactors here can be verified by running them, not by diffing constant pools. |
| **SE 3.11 — Document known limitations** | Document what does *not* work. | **PASS** — README § Status lists the two open items, including one explicitly "not confirmed against how ATAK parses the field". |
| **SE 6.07 / 8.02 — Be accurate about your software** | Release notes state what was verified and what was not. | **PASS** — "confirmed against real ATAK/WinTAK clients" is scoped to the paths actually tested. |

---

## Ranked action list for this repo

Ordered by (fault-proneness × effort). Everything below the line is a compliance gap, not a live
defect — but items 1 and 2 were closer to defects than the audit expected.

**Done in 0.3.0:**

1. ~~Sanitize mesh-supplied strings before logging~~ (IDS03-J) — done, 17 sites via `LogSafe`, plus
   a self-sanitising `MeshContact.toString()`. The protobuf path had no normalization backstop at
   all, so this was exploitable rather than theoretical.
2. ~~Give all three scheduled tasks a failure barrier~~ (TPS03-J) — done via `guarded()`. Two of the
   three could be cancelled permanently and silently by a single throw.
3. ~~Narrow `CotXml.reader()`'s `throws Exception`~~ (ERR07-J) — done; zero left in the tree.
4. ~~Narrow the two genuinely narrowable catches~~ (ERR07-J) — done; the other 40 are classified
   above and deliberate.
5. ~~Add tests for the above~~ (ACM 2.5) — `LogSafeTest`, 9 cases written as the attacks rather than
   as the implementation.

**Done in 0.3.1:**

6. ~~Stop the multicast endpoint list racing a settings save~~ (EJ Item 78) — see section C.
7. ~~Close accepted unicast connections on stop~~ — see section C.

**Done in 0.3.3:**

8. ~~Bound recursion, tracked state and time against a hostile sender~~ — see "Resource
   exhaustion" in section B. `CotCodecTest`, `MulticastTransportTest.survivesDeepNesting`,
   `MeshContactExpiryTest`, `ProtocolNegotiatorTest.peerTableIsBounded` and three new
   `UnicastCotServerTest` cases are each written as the attack.

**Remaining, in order:**

9. **Keep untrusted values out of attribute contexts in the JSPs** (XSS). Today every mesh-supplied
   value in `samessage-settings.jsp` lands in `<td>` element text, where `escapeHTMLTags` — which
   escapes `<` and `>` and nothing else — is enough. Moving one into an attribute (`title="…"`,
   `value="…"`, an `onclick`, or a JS string) silently stops being safe, because a `"` in a callsign
   would close the attribute. `escapeForXML` covers the attribute case (it escapes `"` and `&` as
   well); a JS or CSS context needs a different escaper again. The sister plugin keeps `escHtml` /
   `jsArg` / `cssEscape` separate for exactly this reason — that separation is the model, not a
   thing to collapse. **The rule for this repo: element text only, or switch the escaper to match
   the context.**
10. **Consider private final lock objects** (LCK00-J) in `MeshRosterGroup` and `SAMessageManager`.
   Low value while both are plugin-internal singletons; revisit if either is ever exposed.
11. **Watch S1192** as the CoT vocabulary grows. Hoist a literal when it names one concept in more
   than one file; leave it when two files mean different things by the same word.

## How 0.3.0 was verified

Unlike the sister plugin, this one can be verified by execution: `mvn -o test` runs 159 tests, all
passing, before and after. The behavioural changes are covered directly —

- `LogSafeTest` exercises forged newlines, CRLF, NUL, BEL, ANSI escapes, over-length input, Unicode
  that must survive, and the `toString()`/`displayName()` split. The cases assert the *guarantee*
  ("no line break survives"), not the implementation, so a future rewrite is held to the same bar.
- The narrowings and the `guarded()` wrapper are covered indirectly by the existing suites, which
  pass unchanged — the point of both changes is that nothing observable moves.

## Sources

- [Oracle — Code Conventions for the Java Programming Language: Naming](https://www.oracle.com/java/technologies/javase/codeconventions-namingconventions.html)
- [Google Java Style Guide](https://google.github.io/styleguide/javaguide.html)
- [Guidelines for Smack Developers and Contributors](https://github.com/igniterealtime/Smack/wiki/Guidelines-for-Smack-Developers-and-Contributors) — the de facto Ignite Realtime org style
- [Effective Java, 3rd Edition — Joshua Bloch](https://www.oreilly.com/library/view/effective-java-3rd/9780134686097/)
- [SEI CERT Oracle Coding Standard for Java](https://cmu-sei.github.io/secure-coding-standards/sei-cert-oracle-coding-standard-for-java/) · [full rule list](https://cmu-sei.github.io/secure-coding-standards/sei-cert-oracle-coding-standard-for-java/rules/)
- [OWASP Secure Coding Practices Quick Reference Guide](https://owasp.org/www-project-secure-coding-practices-quick-reference-guide/)
- [SonarSource — Top issues found in Java projects](https://www.sonarsource.com/blog/top-issues-in-java-projects/)
- [Lenarduzzi et al. — Some SonarQube issues have a significant but small effect on faults](https://arxiv.org/pdf/1908.11590)
- [ACM Code of Ethics and Professional Conduct](https://www.acm.org/code-of-ethics)
- [ACM/IEEE-CS Software Engineering Code of Ethics](https://www.computer.org/education/code-of-ethics)
