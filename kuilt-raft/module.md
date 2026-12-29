# Module kuilt-raft

Keeps a handful of devices agreeing on one shared list of decisions, in one order, even
while some of them are asleep, slow, or gone for good. The group picks one peer to put
decisions in order and the rest follow it, and a decision only counts once more than
half the group has written it down — so the group can lose a peer and carry on without
losing anything it had already agreed.

Raft consensus over a `Seam`: leader election + PreVote, log replication, log
compaction with chunked `InstallSnapshot`, dynamic membership, linearizable reads
(`readIndex()`), and graceful leadership transfer (`transferLeadership()`).

## Storage

A node has to remember three things between runs — which round of voting it is on, who it
voted for in that round, and the list of decisions already agreed. Forget them and it can
vote twice in one round, which is the single thing the algorithm exists to prevent.

`DurableStoreRaftStorage` keeps all of that in a `DurableStore`, so it survives a restart
on every platform:

<!-- verbatim from kuilt-raft/src/commonSamples/kotlin/us/tractat/kuilt/raft/RaftSamples.kt#sampleDurableRaftStorage -->
```kotlin
// One store per node. In production this is the platform's crash-safe implementation —
// FileChannelDurableStore(nodeDirectory), NSFileManagerDurableStore(nodeDirectory), or
// IndexedDbDurableStore.open(nodeDatabase). A sample uses the in-memory one.
val store: DurableStore = InMemoryDurableStore()

val storage = DurableStoreRaftStorage.open(store)

// Every mutator commits to the medium before it updates its own memory, so a term that has
// been saved is a term that survives — pass this to `scope.raftNode(cluster, transport, storage)`.
storage.saveTermAndVotedFor(term = 4L, votedFor = NodeId("node-a"))
storage.appendEntries(listOf(LogEntry(index = 1L, term = 4L, command = byteArrayOf(7, 8, 9))))

// A restart: a second handle onto the same store, decoding what the first one wrote.
val restarted = DurableStoreRaftStorage.open(store)
check(restarted.term() == 4L)
check(restarted.votedFor() == NodeId("node-a"))
check(restarted.entries().single().command.contentEquals(byteArrayOf(7, 8, 9)))
```

**One store per node.** The three keys are fixed (`raft/meta`, `raft/log`,
`raft/snapshot`), so two nodes pointed at one store overwrite each other's memory. They
are public constants precisely so a consumer re-provisioning a node knows what to delete.

Every mutator commits to the medium *before* it updates its own memory, so the engine is
never told a term or an entry is durable when it is not. An append rewrites the whole
retained log as one record, which is why this is the reference adapter for a **bounded**
log — a game, a room, a small cluster that compacts by publishing into `RaftNode.snapshots`
— rather than a high-throughput log engine. A consumer with a different medium, or a log
too large to rewrite, implements `RaftStorage` directly and binds
`RaftStorageConformanceSuite` to check it.

`InMemoryRaftStorage` remains the right choice for tests and for peers that rejoin from
scratch; it keeps nothing across a process exit.

## Which versions can share a group

**From 0.8 on, a peer on an older build and one on a newer build can share a group.** Phones can update one at a
time. Each build reads what the other sends, and either of them can lead. If a later build does write something
that an older one cannot follow, the older one [says so](#when-the-log-holds-something-newer).

That is about kuilt's own messages. What your app puts into a command is up to you: see
[the moves of a game](https://github.com/tractat-us/kuilt/blob/main/docs/usage.md#the-same-for-the-moves-of-a-game).

**A build from before 0.8 cannot share a group with one from 0.8 or later.** Neither reads any message of the other. So update
such a group all at once. What happens if you don't depends on the old build:

- **0.7.3 or later** drops each message it cannot read and reports a
  `RaftTraceEvent.FrameUndecodable` naming the peer it came from. The group splits as if the
  network had been cut between the two builds. If you see those events after a rollout, some
  peers are still on the old build.
- **0.7.2 or earlier** does not survive it. Its receive loop was only ready for the link
  closing, so the first message it cannot read stops that node, and anything else the app
  runs in the same coroutine scope, until its process restarts. A newer peer that hears no
  leader it can read starts an election within one election timeout, so its first vote
  request stops every such peer in the group. On Kotlin/Native the escaped exception probably
  aborts the whole process; that is likely, but untested.

A room refuses such a build by name, so a `GameSession` in a room never meets one. A `ServerCluster` and its
`ClusterClient`s have no room, and nothing checks their versions. If you have clients out there from before 0.8, keep them away from the new
servers: give those another address, or exchange a version in a hello of your own.

The reason is in the messages. An entry, a snapshot and a forwarded proposal can now
say what their reader has to know, and an older build would skip that and hand its app
something it cannot read. So every message type got a new tag for 0.8 (#4572). The tags changed once before, in #2160
after v0.7.3. They only ever change together, so a mixed group refuses every message rather than exchanging
some, such as votes, and electing leaders that it can never use.

What a node has **stored** stays readable. `DurableStoreRaftStorage` opens the log and the
snapshot of an older build, and writes them in the new form from then on. The way back is
closed: an older build refuses that form with a `CorruptDurableStateException` that names the
version.

Snapshot builds of kuilt need care. Any that was built before #4932 counts as one from before 0.8, whatever it is called.

## When the log holds something newer

A later kuilt may one day write an entry that this one cannot read. The node keeps it, passes it on
and votes as before, but gives your app nothing from there on, and `propose` fails with
`LogNeedsUpdateException`. `RaftNode.needsUpdate` turns `true`: ask the user for an update then.
Once your app runs the newer kuilt over the same storage, it gets everything it missed.

Such a node never serves as the leader. If it wins an election, it brings the others up to date and
hands over to a voter that can read the log. If none of them is there, the group stands still until
one comes back or somebody updates. Nothing is lost meanwhile. `RaftNode.groupWaitsForUpdate` is
`true` then, on those who can read the log as well, so you can tell their users what they wait for.
`false` does not promise a leader.

A `RaftStorage` of your own has to store `LogEntry.needs` and `SnapshotMeta.needs`. Without them a
restart forgets that the entry is too new. `RaftStorageConformanceSuite` checks both.

## Proposing from any peer

`RaftNode.propose` may be called on **any** role. The leader appends directly; a
follower, candidate, or learner forwards the command to the current leader and
suspends until it commits (Raft §8). If no leader is known yet the call waits,
cancellably, until one is elected.

## Exactly-once forwarded proposals (§8)

A forwarded `propose` retried after a lost ack or a leader change must not be
appended or applied twice — without forbidding the retry. kuilt stamps every
application proposal with a stable `DedupKey(clientId, requestId)` and gives you
three rungs of guarantee:

1. **Auto (default).** Pass no `clientId`; the node mints
   `ClientId.auto(thisNodeId, raftConfig.random)` — `"$nodeId-$randomHex"`. The
   `NodeId` prefix keeps two nodes distinct even under the same seeded test RNG
   (a bare random GUID would alias) and is readable in logs. Auto serials are
   monotonic; this gives at-least-once forwarding with best-effort dedup, but no
   guarantee across a process restart (the suffix changes).
2. **Durable.** Pass a **stable** `ClientId` the caller persists itself, plus the
   highest `requestId` it has issued, and replay the *same* `requestId` (the
   `propose(command, requestId)` overload) on a post-crash retry. The key survives
   the crash, so the consumer skips the entry it already applied — exactly-once
   end-to-end. The one-argument `propose` is refused here, with an
   `AutoSerialRefusedException`: a serial the node drew for itself could not be on
   disk before it was issued.
3. **Ignore.** Treat the key as absent (internal no-op/config entries carry a
   `null` `dedupKey`); the entry always applies.

**Who enforces what.** The proposer stamps the key once; it rides the forward hop
**unchanged** (the leader never re-stamps). A best-effort, non-durable leader-side
cache coalesces the common lost-ack retry on a still-leading node. It has no
eviction: it keeps every keyed entry the leader applies during its tenure, so it
grows with that tenure, and it is cleared only when the leader steps down.
Retries must carry the same command bytes. A cached commit wins over a smaller
leader payload budget, but the forward hop must still fit; a leadership change
ends that guarantee. Reusing a cached key with different bytes throws
`RequestIdConflictException`, whether the proposing node leads or forwards.
The **authoritative** table is the consumer's: fold `ClientSessionTable.shouldApply`
into your apply loop and serialize it **into your own snapshot**
(`toBytes`/`fromBytes`). Because that table rides the consumer's snapshot, raft's
`InstallSnapshot` carries it with **zero raft-side change**.

**Collision detection.** A committed entry under this node's own `clientId`
bearing a serial above everything it has issued reads as another live writer sharing
the identity. A **durable** id fails loud with `ClientIdCollisionException` (two
processes were handed one id — an operational error; do not retry under it). An
**auto** id silently re-mints a fresh suffix and logs a warning.

A durable id outlives its process, so the caller hands over a floor:
`ClientIdentity.Durable(clientId, issuedThrough)`. Serials at or below it are the id's
own, so its history is not a collision however it comes back, whether replayed from
storage, replicated to a node that kept no log, or committed after the crash that lost
the forward. The log cannot do this job, because a snapshot can cut the last entry
under the id and a forward can be in flight at the crash. It also cannot say who wrote
a serial, which is why a retained foreign serial no longer raises the mark: the next
boot dies on it again rather than passing it off as its own.

The caller commits each new `requestId` as the new floor **before** proposing it, in its
own store, with the command's bytes, and reads them back at boot. A retry resends the same
bytes only if the caller kept them.

**A higher serial abandons every lower one.** The table keeps one high-water serial per id,
so once a higher serial commits, a retry of a lower one returns success, commits, and is
dropped. A crash can get there and so can a caller's own timeout. Do not issue a serial
while a lower one is unresolved: retry first. Tracked by #3107.

**A floor behind the truth has three outcomes.** It fails with the same exception on every
boot that walks the serial. If a proposal raises the mark over the gap first, it reuses a
serial and a consumer's table drops the command. If a snapshot already covers the serial,
the node never walks it and boots clean, and its next serial is a reuse with the same
ending. So a clean boot does not prove a floor true. A serial at or below the mark goes
unseen whoever wrote it, tracked by #3081, and so does a second writer's serial inside a
snapshot. `ClientIdentity.Durable` spells this out.

<!-- verbatim from kuilt-raft/src/commonSamples/kotlin/us/tractat/kuilt/raft/RaftSamples.kt#sampleDurableClientIdentity -->
```kotlin
// The floor lives in your own store, beside the id, with the command it was issued for. They share
// one record because a store commits one key at a time. A sample uses the in-memory store.
val store: DurableStore = InMemoryDurableStore()
val lastIssued = StoreKey("client/last-issued")
suspend fun readFloor(): Long = store.read(lastIssued)?.decodeToString()?.substringBefore(' ')?.toLong() ?: 0L
suspend fun readCommand(): String? = store.read(lastIssued)?.decodeToString()?.substringAfter(' ')

// Boot: read the floor and hand it over — `scope.raftNode(cluster, transport, storage, identity = identity)`.
val identity = ClientIdentity.Durable(ClientId("checkout-client"), issuedThrough = readFloor())

// A new command, once the last one has returned. Read the floor afresh each time: `identity` is
// fixed at boot, so taking it from there would reuse a serial from the second command on.
// Commit the serial and the bytes FIRST, then `node.propose(command, requestId)`.
val requestId = readFloor() + 1
store.write(lastIssued, "$requestId charge-card".encodeToByteArray())

// After a crash the floor covers that serial, so its entry coming back is not a collision. Its
// outcome is unknown, so retry this serial with these bytes BEFORE issuing another: a higher serial
// abandons this one, and a retry after that is acknowledged and then dropped.
val restarted = ClientIdentity.Durable(identity.clientId, issuedThrough = readFloor())
check(restarted.issuedThrough == requestId)
check(readCommand() == "charge-card")
```

**Bounding (v2 — supersession prune).** The table is self-bounding without any
clock, horizon, or heuristic. A `NodeId` is cluster-unique, so two incarnations
of one node are never live at once — the arrival of a new `auto:$nodeId-…` entry
proves every prior sibling is dead. `shouldApply` therefore evicts every same-family
auto sibling in the same apply step, so the table holds at most one entry per live
auto family plus the durable ids. Durable/stable ids are never pruned and keep
their cross-crash exactly-once. Long-lived clients should reuse a stable `ClientId`
so their entry updates in place.

**Explicit close.** `closeSession(clientId)` drops a client's high-water-mark
from the table. Drive it from the apply loop when a committed close op signals that
a logical client is finished. A subsequent request from that client re-opens at
mark 0 — the same at-least-once floor, never a silent drop.

## Trust between peers

Every peer you let vote in a cluster is a peer you are trusting. This module is built
to survive peers that **stop** — a phone that walks into a tunnel, a laptop whose lid
closes, a server that crashes and comes back — and it survives them well: the group
keeps agreeing as long as more than half of its voting members are reachable. It is
**not** built to survive a peer that keeps talking but lies. Someone who takes over a
voting peer can corrupt what the group agrees on.

So the security decision is *admission*, and admission happens before this layer.
Whoever you let into the cluster, you are trusting with the shared state; deciding who
may connect at all belongs to the fabric and to you (a fabric can carry a verified
identity for a peer and a host can refuse the connection — see
[`docs/superpowers/specs/2026-07-07-hub-accept-attestation.md`](../docs/superpowers/specs/2026-07-07-hub-accept-attestation.md)).
In the usual vocabulary: kuilt-raft assumes **crash faults** among admitted voters, not
Byzantine ones, as Ongaro's dissertation does throughout.

That is the whole assumption — but it is not a licence to ignore a hostile frame,
because plenty of hostile frames *are* catchable. The line this module draws:

> **Defend where the recipient can check the claim against state it already holds.
> Record as accepted where no local check exists.**

That rule says what to do with a frame. What it does not say is what a node is owed once a
hostile frame has *succeeded* in jamming it — that the wedge be locally detectable, and have
a documented way back. Those two properties, and the deliberate decision not to pursue a
third (surviving a liar), are in
[`docs/raft-wedge-diagnosis-and-recovery.md`](../docs/raft-wedge-diagnosis-and-recovery.md).

### Where it defends

- **Leader authority (§5.2 / §8).** `AppendEntries`, `InstallSnapshot` and `TimeoutNow`
  are leader→peer RPCs and only a voter can be leader, so a frame of any of those types
  from a sender outside the voter set the recipient has currently adopted is a forgery
  and is dropped (`RaftEngine.onMessage`, #1383, #1889). The witness is local:
  `membershipState.voters` is right there. One kind of sender outside that set is let through:
  the leader that a voter *inside* it says it follows (#4899). A node that was away while the voters
  changed asks for that, once in an election timeout, and only while it hears no leader. It then
  takes messages from that leader for the rest of that term, and from no other stranger. A voter
  names only a leader that it hears itself and that is a voter of its own set.
- **Well-formedness of wire fields.** A term or a snapshot position outside
  `0..2^60`, or a batch whose entry terms exceed the sender's own stated term, is proof
  of a malformed or foreign frame — checkable against the frame plus the recipient's own
  term, with no trust required (#1833, #1868, #1872, #1886).
- **A quantity is clamped**, because one conservative in-range reading exists, and
  because a throw inside the engine's actor loop would make a malformed frame permanent
  node death. A follower's snapshot `nextOffset` and a §5.3 `conflictIndex` are
  quantities (#1818, #1829).
- **A nonce is discarded, not clamped.** A read-index round echo has no conservative
  reading, so clamping it into the current round would launder a foreign or forged value
  into the *most favourable valid one* — the mistake #1817 records. An out-of-range echo
  is dropped outright, and a stale-term rejection attests to nothing rather than
  echoing a round it cannot vouch for (#1817, #1831).
- **A correlation nonce is answered only by the peer it was sent to.** A `ForwardResponse`
  (§8) carries no term and no leader identity, and its correlation id is a follower-local
  nonce starting at `0` on every node — so nothing *in* the frame distinguishes a genuine
  receipt from a fabricated one. The recipient holds the witness anyway, because it knows
  which peer it handed the `Forward` to: `PendingForward.sentTo`, stamped at both send
  sites. A receipt from any other peer is discarded on the same reasoning as the round echo
  above — a nonce has no conservative in-range reading, and clamping one would launder a
  forgery into the most favourable valid value. Discarding leaves the forward outstanding
  exactly as a lost reply would, so the genuine reply still resolves it (#1911).
- **A sender never names itself.** No frame carries a `leaderId`/`candidateId` restating its own
  origin, because the transport already supplies one: `from` is the true sender (the relay layers
  unwrap their envelope) and every handler takes it. Five such fields existed and were read as
  authority — `_leader.value`, the persisted `votedFor`, the §3.10 transfer confirmation — so a
  voter could name a third party as leader, burn a victim's vote on a phantom that never
  campaigned (denying the genuine candidate at that term thereafter), or falsely confirm a transfer
  for a node that never won. They were **deleted rather than checked** (#1912). That is the
  strongest disposition available and the one to prefer: a check must be repeated at every read
  site and can be forgotten at the next one, whereas a field that does not exist cannot be forged,
  and the diff was net-negative. The evidence it is the right call is in the set itself —
  `TimeoutNow.leaderId` sat unread for its whole life, and what protected it was that nobody read
  it, not that anyone checked it.
- **One leader per term, and the recipient remembers which.** §5.2 Election Safety permits at
  most one leader per term, so two same-term leader→peer frames naming different senders are
  proof that one is forged — and the witness is the recipient's own memory of which node was
  established as leader for the term it is currently in (`leaderForTerm`). `AppendEntries` and
  `InstallSnapshot` adopt a leader if none is established for this term and must match it
  otherwise; a mismatching frame is dropped, on the nonce reasoning above (an identity has no
  conservative in-range reading). `TimeoutNow` authenticates its sender against the same pin
  (#1900) — `_leader` is cleared by a *same-term* step-down, so a node that led term T and stood
  down at T used to accept a `TimeoutNow` from any voter for the rest of that term. Without the
  pin, `_leader` took whichever leader→peer frame arrived last, so any voter could redirect a
  victim's belief to itself in one ordinary frame. And `_leader` was read as authority, so the
  second frame cashed it in: a `TimeoutNow` that then passed its sender check, or an
  `AppendEntries` from a §3.10 transfer target that falsely *resolved* the transfer, cancelling
  the timer that would have reported the truth (#1906).
  The identity is deliberately a second value rather than a reinterpretation of `_leader`, which
  keeps its own meaning — *a live leader I can talk to*, cleared when one steps down — because
  proposal forwarding must not route to a leader that has just stood down. The term scoping is
  the whole of the rule's safety: a pin belongs to a term, so any term change re-opens adoption
  and, with honest claimants, no legitimate adoption is refused. What it does **not** do is decide
  *which* of two claimants is the real one — the pin is first-claim-wins, so a forger that lands the first leader-contact of
  a term pins itself and the honest leader's frames are the ones dropped for that term. It is not
  fixable here: the attack value is also a reachable legitimate value, so no predicate over local
  state separates them. Where the forger must already be a **voter** — i.e. wherever the §5.2/§8
  gate above is armed — the pin protects an established leader belief from later replacement and
  keeps `TimeoutNow` tied to that identity. This is an **integrity/liveness tradeoff**: under the
  previous last-write-wins behaviour, an honest frame arriving after a false claim could restore
  progress; with the pin, that frame is refused for the term. **The ruling in #2674 retains armed
  first-claim-wins and accepts this term-scoped denial.** Restarting the victim retains the refusal,
  even though its live leader pointer starts empty; a term change re-opens adoption. Reversing the
  arrival order protects the elected leader instead. This is conflict detection, not authorization:
  replacing the pin would restore belief hijacking and affect `TimeoutNow`, while authenticated
  election evidence needs a separate protocol design (#1907).
  ⚠ **While the gate is unarmed, the same denial bought no protective benefit** (#2674).
  With `voters` empty every peer is eligible to be first, so a stranger's single empty
  `AppendEntries` pinned itself on a pre-bootstrap joiner and the honest leader was refused for the
  term — the join never completed, the node never applied a config, never armed the gate, and the
  durable pin brought the same refusal back after a restart. Only a *cluster* term advance ended
  it. That is strictly worse than the behaviour the pin replaced, which was last-write-wins and so
  self-corrected on the leader's next heartbeat (verified by running the pre-pin shape against the
  reproduction, not inferred from history). `adoptLeaderForTerm` therefore **admits without pinning
  while `voters` is empty**: no witness, no durable commitment. Nothing protective is given up — a
  node with no voters cannot win an election, and `TimeoutNow` then refuses outright rather than
  matching an identity a stranger chose. The *enforcement* side is unchanged, in that window and
  every other. The pin is **durable**
  (`RaftStorage.saveLeaderForTerm`, restored on start-up), which is what closes the restart window
  the pin used to leave open: a node that establishes a leader for term T and restarts inside T
  comes back holding that identity, so `TimeoutNow` requires a match outright rather than admitting
  every sender in a no-known-leader window. Restoring it does not weaken the read-time staleness
  check — a record for any term but the current one reads as no pin at all, which is exactly the
  ordinary restart-across-a-term-boundary case (#1900).
- A **missing** local check is a bug in this class, not an accepted exposure — the
  distinction being whether *any* predicate over the recipient's own state could catch the
  claim, which is what separates this list from the accepted exposures below. Such gaps are
  **labelled `raft-missing-local-check`** and tracked there rather than enumerated here, so
  that this section stays a description of the *rule*:

  ```
  gh issue list --repo tractat-us/kuilt --label raft-missing-local-check --state open
  ```

  The label is part of the rule, not just a convenience: file a gap of this class **with that
  label**, and when it closes turn it into a bullet in this list, carrying the argument for
  the witness it found. That keeps the pointer honest — a label is a maintained index, where
  a full-text search is a guess that drifts as titles change — and it is why nothing on this
  page counts anything. The set shrinks on its own as gaps close, and the two lists that
  remain here both only grow.

### What it accepts, unauthenticated

The lane decides who can lie. On the **snapshot** lane (1–3) the first two are told *to*
a follower, so the liar must be an admitted voter — the §5.2 gate drops leader→peer
frames from anyone else. The exception is a joiner that has not yet learned any voters,
where the gate is deliberately skipped so the join cannot deadlock, and there exposure 2
is open to any admitted peer. The third runs the other way, told *to* the leader by
whichever peer it is currently catching up (voter or learner), since a peer→leader ack is
outside the gate. The **vote** lane (4–5) and the **forwarding** lane (6) are peer→peer
and sit outside the gate entirely, so any admitted peer can lie on them. That is why the
*response* half of the forwarding lane had to grow a witness of its own rather than inherit
one (#1911, above); what remains accepted here is the `Forward.dedupKey` half (6), and only
the durable-id part of that. The
`AppendEntries` lane has no equivalent *field-range* residual — an entry's index is
pinned to `prevLogIndex + 1 + i` and Log Matching pins `prevLogIndex` against the local
log.

1. **Snapshot position** (#1876). A recipient cannot distinguish a forged
   `lastIncludedTerm`/`lastIncludedIndex` from the genuine position of a far-ahead
   leader — a snapshot exists precisely to jump a follower past its own log (§7), so
   "far ahead" is not evidence of anything. The plausibility ceiling (#1872) rules out
   the implausible range and nothing more. In range, a malicious voter can advance a
   follower's `snapshotIndex`, `commitIndex` and compaction floor to a position it never
   reached, wipe its log, and thereby dominate honest candidates at the same term
   (§5.4.1). Uncheckable by construction.
2. **Snapshot config** (#1880). `InstallSnapshot.config` is adopted verbatim by
   `finalizeInstalledSnapshot`, because the config entries that produced it were
   compacted away on the leader and the snapshot is the only carrier (§4, §7). A forged
   config re-parents the victim into a cluster where it is the entire voter set; it then
   elects itself while holding no committed entry, and Leader Completeness (§5.4 /
   Figure 3.2) is gone. **Well-formedness here is locally checkable** — a recipient can
   compute its own committed config — **but authorization is not, and authorization is
   the only property that separates a forged config from an honest one.** No predicate
   over local state and the frame can do it: legitimate use *requires* accepting an
   arbitrarily distant config, since a node absent across unboundedly many membership
   changes must still be catchable-up; and the attack config `{victim}` is the endpoint
   of a legal sequence of §4 single-server removals, i.e. is itself an arbitrarily
   distant legitimate config. The predicate would have to accept and reject the same
   value.
3. **Snapshot-transfer acks.** A follower that stored nothing but acks
   `nextOffset == state.size` is credited a full `matchIndex`
   (`SnapshotSender.onAck`). The value is in range, so it is indistinguishable from an
   honest completion, and unprovable without an end-to-end digest of the transferred
   bytes. When the liar is a voter this is a safety matter and not just bookkeeping: a
   credited `matchIndex` counts toward the commit quorum (`tryAdvanceLeaderCommit`), so
   the leader can commit entries no majority actually holds.
4. **A candidate's claimed log position** — `RequestVote`/`PreVote`
   `lastLogTerm`/`lastLogIndex`, compared by `isLogUpToDate` and never stored.
   Unauthenticated *and* unbounded, unlike the sibling lanes (#1832, #1868/#1872), and
   deliberately so: this is exposure 1's uncheckability again rather than a second
   argument. `(term - 1, MAX_PLAUSIBLE_INDEX - 1)` is a value any plausibility ceiling
   must accept and it already dominates every honest log, so a bound would be decoration.
   A forged position wins votes from honest voters — §5.4.1 election safety held by
   consent rather than by construction.
5. **`RequestVote.leadershipTransfer`** — an unvalidated wire flag that bypasses §4.2.3's
   leader-stickiness deny, so any peer can make a healthy leader's voters process a vote
   request they should have denied. Only the old leader holds a witness that a transfer
   was authorized; the other voters have none.
6. **`Forward.dedupKey`** — attacker-chosen, and the leader appends it unchanged (it never
   re-stamps), so a forged key under another client's identity can advance that client's
   high-water mark, after which the client's own next request is skipped as a duplicate,
   or trips `ClientIdCollisionException` on a durable id. Partly checkable, and so partly
   a *missing* check rather than an accepted one: an **auto** id embeds the proposer's
   `NodeId` (`auto:$nodeId-…`), which can be compared to `from`; a **durable** id is
   caller-minted with no node binding, and only that half is genuinely accepted.

### One gate, two failure directions

The leader-authority gate is the "defend" exemplar above, and its predicate has failed
in both directions — worth stating because these are the cost of the rule, not
exceptions to it. The local witness is local, and it is also possibly out of date.

- **Too narrow, since fixed.** `TimeoutNow` is a leader→peer RPC too, and sat outside
  the gate's type test, so any peer — learner or spoke included — could send one at all.
  That was one of two halves, and the sharper half was elsewhere: `onTimeoutNow`'s own
  "sender must be the leader" check was scoped to `m.term == state.currentTerm`, because
  a leader identity is meaningless at a higher term, so a frame one term ahead bypassed it
  entirely and forced an immediate, pre-vote-less election. Both halves closed in #1889 —
  `TimeoutNow` joined the type test, and a `TimeoutNow` ahead of our term is now refused
  rather than adopted.
- **Too strict, and now only where no known voter is left.** The gate keys on the *recipient's*
  currently-adopted voter set, which may be stale, and the frames of a leader that it does not
  name are the only thing that could teach the node the new set. If a voter that the node knows
  follows that leader, it says so, and the frames come in (#4899). A node absent across a *full*
  rotation of the set knows nobody who could say it, and cannot accept the current leader's
  frames at all. This is reproduced, not inferred: a driven run rotates the voter set past an
  absent node through five legal §6 changes, and it then drops 500 consecutive `AppendEntries`
  from the sitting leader across two restarts (#1898).
  For such a node the gate is **unchanged**. Relaxing it on suspicion of being wedged was
  considered and rejected, because an honest long absence and a hostile peer produce the same
  local symptom, so the relaxation would fire for both. A known voter's word is evidence, and
  suspicion is not. What the node gets instead is a name for the state —
  `RaftMetric.WedgeSuspected` — and a documented route back: a fresh `NodeId` over empty storage,
  re-admitted by an ordinary §4 change, never a wiped disk under the same id. See
  [the wedge design doc](../docs/raft-wedge-diagnosis-and-recovery.md).

### Out of scope

Authenticating the snapshot channel — signed configs, an authenticated transport, a
quorum witness travelling with a config, an end-to-end digest for the ack half — is not
a Raft-layer fix and is not attempted here. Nothing in these frames proves that a config
was agreed by a quorum, and no amount of frame validation can supply that proof. A check
that constrained the *consequence* instead of the value (what a node may do having
learned its entire electorate from a snapshot) would be a change to §4 membership
handling rather than a frame check, and is likewise not attempted. Both directions are
tracked in #1907, so the exposures above have an open home even once #1876 and #1880
close against this text.
