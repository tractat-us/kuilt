# Consensus

Sometimes a whole group of devices needs to agree on exactly one order of events — who moved
first, what happened next — even though no single device can simply be trusted to decide alone.
This page is about the pattern that makes that possible: one device leads for a while and the
rest copy its history, so everyone ends up agreeing even as the leader changes over time. That
shows up as a game's turns, where a move only counts once it has been agreed rather than the
moment a player makes it; as a small cluster of dedicated machines that a much larger crowd of
clients send requests into, rather than clients agreeing among themselves; and as making sure
that agreed history survives a crash or a restart instead of being forgotten the moment a
device reboots.

## Consensus & turns

**Intent:** a turn-based session where actions are proposed and become authoritative (or rejected), with a leader/host and a term — "propose", "authoritative", "host elected".
**Primitive:** `GameSession` + `TurnSequencer` (`:kuilt-game`) over `:kuilt-raft`. If you're building a `propose() → Proposed/Authoritative/Rejected` facade with a `HostElected(term)`, you're rebuilding this.

<!-- verbatim from kuilt-game/src/commonSamples/kotlin/us/tractat/kuilt/game/GameSamples.kt#sampleGameHostJoin -->
```kotlin
internal fun sampleGameHostJoin() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
    val loom = InMemoryLoom()
    val hostSeam = loom.host(Pattern("tic-tac-toe"))
    val joinSeam = loom.join(InMemoryTag("player-2"))

    // Launch concurrently: gameHost suspends while admitting joiners;
    // gameJoin suspends until the host promotes it to voter.
    val hostDeferred = async {
        backgroundScope.gameHost(
            hostSeam,
            peerCount = 2,
            raftConfig = RaftConfig(expectVirtualTime = true),
            // clock is the time of day, required with no default. Heartbeat liveness reads it, and so
            // does presence, so that a restarted host replaces its old entry. Production passes
            // { Clock.System.now() }; a test never reads the real clock, so it passes a fixed or virtual
            // instant.
            clock = { Instant.fromEpochMilliseconds(0) },
            // Presence times eviction on a monotonic clock and draws its anti-entropy peer from a
            // random. Production leaves both defaults. Under runTest gameHost throws while either
            // is still the default, naming the parameter, so a test passes virtual time and a seeded
            // random. Never pass a wall clock as presenceClock.
            presenceClock = MonotonicMillis { testScheduler.currentTime },
            presenceRandom = Random(seed = 1),
        )
    }
    val joinDeferred = async {
        backgroundScope.gameJoin(
            joinSeam,
            raftConfig = RaftConfig(expectVirtualTime = true),
            presenceClock = MonotonicMillis { testScheduler.currentTime },
            presenceRandom = Random(seed = 2),
            presenceWallClock = object : Clock {
                override fun now() = Instant.fromEpochMilliseconds(testScheduler.currentTime)
            },
        )
    }

    val host = hostDeferred.await()
    val joiner = joinDeferred.await()

    // Both nodes are voters. propose() may be called on any node —
    // followers forward to the leader transparently.
    val hostGame = TurnSequencer(host.node, Int.serializer())
    val joinerGame = TurnSequencer(joiner.node, Int.serializer())

    val move = hostGame.propose(1)
    assertEquals(1, move.action)

    // Any node may propose; the joiner's call is forwarded to the host (leader).
    val joinerMove = joinerGame.propose(2)
    assertEquals(2, joinerMove.action)

    // Ride an application channel (chat, cursors, …) over the same fabric as consensus.
    // Create the receiving channel before broadcasting: an existing view buffers frames,
    // but frames for an unopened name are not replayed. runCurrent() lets async create it.
    val incoming = async { joiner.appChannel("chat").incoming.first() }
    runCurrent()
    host.appChannel("chat").broadcast(byteArrayOf(0x68, 0x69)) // "hi"
    assertEquals(2, incoming.await().payloadSize)

    // Collect committed turns on any node in the game loop:
    // scope.launch {
    //     joinerGame.events.collect { event ->
    //         when (event) {
    //             is TurnEvent.Committed -> applyMove(event.indexed.index, event.indexed.action)
    //             is TurnEvent.Reset -> resetStateMachine(event.snapshot)
    //         }
    //     }
    // }

    // Tear the session down when done (stops the node, then closes the fabric).
    host.close()
    joiner.close()
}
```

### Rebuilding a game from the log

**Intent:** a restarted or replaced host starts with an empty game and must catch up on the moves already agreed, then follow the new ones.
**Primitive:** `TurnSequencer.eventsFrom(fromIndex)`. It replays the committed log from `fromIndex`, then carries on live, with no gap and no duplicate where the two meet. `events` delivers only what commits after you collect it, so don't pair it with a replay of your own.

If the log below `fromIndex` has been compacted into a snapshot, the first event is `TurnEvent.Reset`: load that snapshot, then apply the turns that follow. To resume a game already applied up to index `i`, pass `i + 1`.

<!-- verbatim from kuilt-game/src/commonSamples/kotlin/us/tractat/kuilt/game/GameSamples.kt#sampleRestoreFromLog -->
```kotlin
internal fun sampleRestoreFromLog() = runTest(timeout = TEST_WEDGE_BACKSTOP) {
    val node = FakeRaftNode()
    node.setRole(RaftRole.Leader)
    val game = TurnSequencer(node, Int.serializer())
    listOf(5, 7, 1).forEach { game.propose(it) }

    val scores = mutableListOf<Int>()
    game.eventsFrom(1L).take(3).collect { event ->
        when (event) {
            is TurnEvent.Committed -> scores += event.indexed.action
            // The log below the snapshot is gone: start again from the snapshot, then carry on.
            is TurnEvent.Reset -> {
                scores.clear()
                scores += event.snapshot.state.map { it.toInt() }
            }
        }
    }
    assertEquals(listOf(5, 7, 1), scores)
}
```

## When one of the peers is a server

Sometimes the peers are not symmetric. A handful of machines hold the authoritative record
and a much larger number of clients connect in, ask for something to be written, and read
back what was agreed — and a client whose machine goes away has to come back on another one
without losing its place in the queue.

**Intent:** exactly that shape — a small core of servers that agree among themselves, many
clients attached to the edge, proposals forwarded to whichever server is currently in charge.
**Primitive:** `ClusterClient` on the client side (`:kuilt-cluster`, every target) and
`ServerCluster` on the server side (JVM/Android). Don't hand-roll the forwarding hop, the
endpoint rotation, or the "which server is the leader now" bookkeeping.

Client side: `CoroutineScope.clusterClient(loom, clusterEndpoints, clientNodeId, clusterConfig, raftConfig, deviceKeyStore, actAs, deviceId, clock)`
owns the whole connect → use → reconnect lifecycle, rotating through `ClusterEndpoints` on a tear and
swapping the transport underneath one long-lived node rather than rebuilding it.
`clusterClientWithNode(raftNode)` is the plainer entry point when you manage the transport yourself.

<!-- verbatim from kuilt-cluster/src/commonSamples/kotlin/us/tractat/kuilt/cluster/samples/ClusterClientSample.kt#connectAndPropose -->
```kotlin
val client: ClusterClient = clusterClientWithNode(fakeNode)

// Propose with an auto-minted requestId — at-least-once but survives failover. ClientIdentity.Auto
// only: a real node with a durable id refuses this form, which a FakeRaftNode does not model.
val entry = client.propose("set x=1".encodeToByteArray())

// Propose with a caller-pinned requestId for cross-crash exactly-once semantics.
val dedupEntry = client.propose("set y=2".encodeToByteArray(), requestId = 42L)

// Collect the committed stream and apply through ClientSessionTable for dedup.
val table = ClientSessionTable()
val committed = client.committed
    .filterIsInstance<Committed.Entry>()
    .first { table.shouldApply(it.entry.dedupKey) }
```

**Ask for exactly-once or you get at-least-once.** The one-argument `propose(command)` mints a fresh
request id per call, which survives a *failover* but not a *crash*: after a restart the retry looks
like a brand-new command and can apply twice. `propose(command, requestId)` with an id you persisted
**before** calling is the cross-crash form — the server's `ClientSessionTable` recognises the replay.
Pair it with `ClientIdentity.Durable(clientId, issuedThrough)`, because the identity that table keys
on has to outlive the restart too; the default `ClientIdentity.Auto` mints a new one per incarnation,
which is right only where at-least-once genuinely is. A durable identity refuses the one-argument form
with an `AutoSerialRefusedException`, since a serial the node drew for itself could not be on disk first.

`issuedThrough` is that persisted id, handed back at boot. A client keeps its log in memory, so after
a process restart its own earlier entries come back over replication, and the floor is what says they
are its own and not another writer's. Commit it **before** each new proposal, because a floor behind
the truth reads your own history as a `ClientIdCollisionException` on every boot that walks it. If a
proposal gets in first, or a snapshot already covers the serial so the boot comes up clean, it reuses
a serial whose command a consumer's table then drops.

Keep one command outstanding per id. The table holds one high-water serial, so a higher serial
abandons every lower one: a retry of the lower one after that returns success and is dropped, crash or
no crash (#3107). Store the command's bytes with the serial, because a retry has to resend them:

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

Server side: `CoroutineScope.serverCluster(host, voterIds, raftConfig)` stands the voter mesh up and
mounts a `RoomHost` — a `KtorRoomHost` on a WebSocket path, in practice — as the relay clients attach
to. `start()` runs the accept loop (launch it; it suspends until the scope is cancelled), `committed`
is the stream of agreed entries to apply, and `awaitLeader()` waits for the mesh to elect one.
`runRelay(anotherHost)` mounts a second endpoint onto the *same* mesh, which is the server half of
cross-relay failover: cancelling one relay's coroutine tears just that endpoint's rooms, and its
clients reattach elsewhere with the same node id and the same log position.

Two boundaries worth designing around rather than discovering. **A cross-server reconnect is always a
fresh join** — each server's reconnect-window registry is in-memory and per-room, so a token issued by
one server can never validate at another. `clusterClient` therefore does not even attempt an
optimistic resume: every reconnect is a plain `join`, and the cost is a re-snapshot of the client's
log rather than a lost session. And `committed` keeps `RaftNode.committed`'s
single-collection contract: collect it once per client, `shareIn` for fan-out.

**A learner stays in the config until you ask for it to leave.** By default every client id that ever
connected stays a learner, and the leader keeps replicating to all of them. When clients take a fresh
id per session, pass `learnerGrace` to `serverCluster`: a learner disconnected that long is removed,
and one that reconnects under the same id inside the grace never is. Removal touches no voter, so the
quorum is unchanged, and a client that comes back later is admitted again and catches up.

## Durable consensus state

**Intent:** make a Raft node remember what it knew across a restart — its current term, who it voted for in that term, the leader it established, its log and its snapshot. A node that forgets any of those can vote twice in one term, which is the single thing Raft exists to prevent. Don't write an `expect`/`actual` `RaftStorage` per platform, and don't invent a SQLite or IndexedDB schema for consensus state.
**Primitive:** `DurableStoreRaftStorage.open(store)` (`:kuilt-raft`) over any `DurableStore`. `InMemoryRaftStorage` stays the right answer for tests and for peers that rejoin from scratch.

**One store per node.** The three keys are fixed — `raft/meta`, `raft/log`, `raft/snapshot` — so two nodes pointed at one directory or one database overwrite each other's term and vote, and nothing shows it until the cluster splits. There is deliberately no prefix parameter to make sharing safe: a key built from data (a game id) walks into `StoreKey`'s length and case-folding caveats. They are public constants so a consumer re-provisioning a node knows exactly what to delete; `DurableStore` has no key enumeration, which is the gap #2208 recorded.

Every mutator encodes the state it is about to have, waits for `DurableStore.write` to commit it, and only then updates its own memory — so the engine is never told a term is durable when it is not. `saveTermAndVotedFor` and `saveLeaderForTerm` each write **one** record, which is what makes their §5.1/§5.2 atomicity requirements hold on a store that is atomic per key.

An append rewrites the **whole retained log** as one record, so cost is O(retained entries) and what bounds it is how often you compact — publish a state-machine snapshot into `RaftNode.snapshots` and the engine drops the covered prefix. That makes this the reference adapter for a bounded log (a game, a room, a small cluster), not a high-throughput log engine; a log too large to rewrite wants your own `RaftStorage`, bound to `RaftStorageConformanceSuite`. `Bolt` is not the medium for this — it is write-only and forbids authoring from a replay, while a Raft log must be restored from and truncated at the tail.

The stored format is private and versioned, independent of the wire format. A record that will not decode, or one written by a newer build, raises `CorruptDurableStateException` naming the key. `open` validates nothing else: range checks are the engine's (#1887), and an adapter that repaired a bad term would be laundering the evidence that the disk is wrong.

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

## A Raft group of one

**Intent:** keep one server's decisions in a Raft log that survives a restart, with no other voter to talk to. Don't write a `RaftTransport` with an empty peer set, and don't host a `Seam` nobody joins to get one.
**Primitive:** `NoPeerRaftTransport(selfId)` (`:kuilt-raft`) with a one-voter `ClusterConfig` and `DurableStoreRaftStorage`.

**Pass the same `NodeId` on every boot.** The vote and the term's leader are stored under it, and the one-voter config names it. `SeamRaftTransport` takes its id from the seam, which may be new each session, so a restarted server would be a stranger to its own records.

It cannot serve two or more voters: a node that reaches nobody never gets a majority, so it never leads and its `propose` waits forever. For those use `SeamRaftTransport`.

<!-- verbatim from kuilt-raft/src/commonSamples/kotlin/us/tractat/kuilt/raft/RaftSamples.kt#sampleNoPeerRaftTransport -->
```kotlin
// Fixed, and the same on every boot: the records on disk are written under this id.
val self = NodeId("server")
// The platform's crash-safe store in production. A sample uses the in-memory one.
val store: DurableStore = InMemoryDurableStore()

suspend fun boot(): RaftNode = scope.raftNode(
    clusterConfig = ClusterConfig.ofVoters(listOf(self)),
    transport = NoPeerRaftTransport(self),
    storage = DurableStoreRaftStorage.open(store),
    raftConfig = raftConfig,
)

// A group of one is its own majority, so it leads and commits with nobody to talk to.
val node = boot()
node.awaitLeadership()
val first = node.propose("open the table".encodeToByteArray())
node.close()

// A restart: the same id over the same store carries on from the log it left.
val restarted = boot()
restarted.awaitLeadership()
val second = restarted.propose("deal".encodeToByteArray())
check(second.index > first.index)
check(restarted.leader.value == self)
```

## Adding a voter to a running Raft group

**Intent:** let one more device vote, or replace one that is gone, while the group goes on.
**Primitive:** `RaftNode.changeMembershipWithRetry` (`:kuilt-raft`), twice: as a learner, then as a voter.

**One step is refused.** The leader makes a node a voter only once that node has read the log as far as the entry that names the
present voters. It sends the log to members alone. Until then it throws `VoterNotCaughtUpException`, which names the nodes, and
changes nothing. A node that is no learner never catches up, so for one of those no retry helps. A learner with a long log to read
gets its vote later.

The reason is that a new voter counts against the majority at once. One that is away could stop the group, and one that has never
heard of the leader, or has read only up to older voters, can refuse it.

The voters that stay count too: those that have caught up, the leader included, have to be a majority of the new voters. So you
can remove a dead one, and another dead one can stay while you do. A leader elected a moment ago has heard from nobody yet, and
`changeMembershipWithRetry` waits for that. `gameHost` does all this for its players.

<!-- verbatim from kuilt-raft/src/commonSamples/kotlin/us/tractat/kuilt/raft/RaftSamples.kt#sampleAddAVoter -->
```kotlin
val now = leader.membership.value

// A learner first. The leader sends it the log, and it counts toward no majority. A joiner that never comes costs nobody anything.
leader.changeMembershipWithRetry(ClusterConfig(now.voters, now.learners + joiner))

// Then a voter. This tries for about four seconds, until the joiner has caught up.
try {
    leader.changeMembershipWithRetry(ClusterConfig(now.voters + joiner, now.learners - joiner))
} catch (e: VoterNotCaughtUpException) {
    // It is away, or still reading a long log. The group goes on without its vote. Try again later.
}
```

## A log from a newer kuilt

**Intent:** tell the user to update when the others run a newer version of your app, and this one can no longer follow what they agreed.
**Primitive:** `RaftNode.needsUpdate` (`:kuilt-raft`), and `ClusterClient.needsUpdate` for a client of a cluster.

Without it the app only goes quiet. `committed` stops before the first entry that this kuilt cannot read, `commitIndex` stops there too, and
`propose` fails at once with `LogNeedsUpdateException`. Don't retry that one, and don't wipe the storage: the node keeps every entry,
and the updated app gets them all.

**The others can be stuck too.** If nobody who is there and has a vote can read the log, the group stands still until one of them updates or comes back. `leader` is
`null` then and `propose` waits, which looks like a lost connection. `RaftNode.groupWaitsForUpdate` tells it apart, on every member that hears the group:

<!-- verbatim from kuilt-raft/src/commonSamples/kotlin/us/tractat/kuilt/raft/RaftSamples.kt#sampleGroupWaitsForUpdate -->
```kotlin
combine(node.needsUpdate, node.groupWaitsForUpdate) { thisOne, group ->
    when {
        thisOne -> "Update this app to go on."
        group -> "The game waits until the others have updated."
        else -> null
    }
}.distinctUntilChanged().collect(show)
```

A host who comes back with a log that is too new for this app gets `LogNeedsUpdateException` from `gameHost`. Close the seam, and keep the storage: the game goes on from it after the update. Until then this device
takes no part, and nobody is seated or evicted.

It is about kuilt's own format. An action of your app that an older version of it cannot read is for your app to notice.

<!-- verbatim from kuilt-raft/src/commonSamples/kotlin/us/tractat/kuilt/raft/RaftSamples.kt#sampleNeedsUpdate -->
```kotlin
// Beside the loop that applies `committed`, which goes quiet at the first entry this kuilt cannot read.
node.needsUpdate.first { it }
askForUpdate()
```

In a test, `FakeRaftNode.setNeedsUpdate(true)` and `setGroupWaitsForUpdate(true)` play them.
