# Module kuilt-game

Turn-based game facade over `:kuilt-raft`. Provides two bootstrap paths and a
typed turn sequencer; hides all Raft machinery from application code.

One thing it cannot hide: **every player in a game must run the same kuilt build.** Raft's
message format changes between releases, and a player on a different build cannot read the
others' messages — an older one may not survive them. If players update at their own pace,
check an app or protocol version before starting a `GameSession`. See "Every peer in a group
runs the same version" in `:kuilt-raft`'s module documentation.

## Bootstrap paths

### Roster-given — `gameNode`

All participating peers are known before the session starts (e.g. from matchmaking).
Every peer builds the identical `ClusterConfig.ofVoters` and calls `gameNode`; Raft's
own election picks the leader symmetrically — no pre-Raft coordination required.

```kotlin
val session = backgroundScope.gameNode(seam, voterIds, raftConfig = raftConfig)
```

### Appoint-the-host — `gameHost` / `gameJoin`

Exactly one peer calls `gameHost`; every other peer calls `gameJoin`. The host
bootstraps a singleton-voter cluster, detects duplicate-host declarations via lobby
presence (`DuplicateHostException`), and admits each connecting peer as
learner → voter until the cluster reaches `peerCount` voters. A joiner that is
away gets its seat when it answers, and the others play on without its vote meanwhile.

`gameHost` requires a wall `clock`, for heartbeat liveness and lobby presence. `gameJoin` and
`gameSpectate` take the wall clock as `presenceWallClock`. With it, a player that restarts under the
same peer id replaces what its earlier run declared. All of them take the presence replicator's
`presenceClock` and `presenceRandom`. Production leaves these three at their defaults; under
`runTest` the entry point throws while one is still the default, naming that parameter, so a test
passes virtual time and a seeded random, as here:

<!-- verbatim from kuilt-game/src/commonSamples/kotlin/us/tractat/kuilt/game/GameSamples.kt#sampleGameHostJoin -->
```kotlin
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
```

#### Return policy — `ReturnPolicy`

`gameHost` accepts a `returnAt: ReturnPolicy` parameter (default `FullMembership`)
that controls when it returns to the caller:

- **`ReturnPolicy.FullMembership`** — suspends until all `peerCount` voters have
  joined. The classic "wait for the full lobby" behaviour.
- **`ReturnPolicy.Quorum`** — returns as soon as a majority (`peerCount / 2 + 1`)
  of voters are present so the game can start without the slowest peer. Background
  admission continues on the caller's scope until the roster reaches `peerCount`, so
  a latecomer is promoted whenever it connects, however late.

<!-- verbatim from kuilt-game/src/commonSamples/kotlin/us/tractat/kuilt/game/GameSamples.kt#sampleGameHostQuorum -->
```kotlin
// Start with a majority (peerCount / 2 + 1 = 2 of 3); latecomers join in the background.
val hostDeferred = async {
    backgroundScope.gameHost(
        hostSeam,
        peerCount = 3,
        returnAt = ReturnPolicy.Quorum,
        raftConfig = RaftConfig(expectVirtualTime = true),
        clock = { Instant.fromEpochMilliseconds(0) },
        presenceClock = MonotonicMillis { testScheduler.currentTime },
        presenceRandom = Random(seed = 1),
    )
}
```

All three entry points return a `GameSession` — its `node` is the local `RaftNode`
(`host.node` is the leader; `joiner.node` an admitted follower). The caller passes a
**plain `Seam`** in every case — the entry points multiplex Raft traffic (channel tag 1),
lobby presence (channel tag 2, `gameHost`/`gameJoin` only) and the application-envelope
`NamedMux` (channel tag 3) internally via `MuxSeam`. Callers must not pre-mux.

## Where consensus lives — `ConsensusPlacement`

Every bootstrap entry point takes an optional `placement` parameter deciding **where the
game's authority lives** — without changing any of the code that consumes the session:

- **`ConsensusPlacement.SessionOwned`** (the default) — consensus lives among the players'
  own devices. This is the behaviour described above, unchanged.
- **`ConsensusPlacement.serverCore(core)`** — a fixed core of server nodes holds every voter
  seat (all of them vote in every game); players ride as learners, admitted by the core
  leader, proposing via learner→leader forwarding. Bootstrap **via `gameNode`** on every
  peer — the appoint-the-host paths reject this seating (their admission machinery promotes
  peers to voters, which contradicts a fixed core).
- **`ConsensusPlacement.preBuilt(node)`** — the session drives a node you already built.
  This is the testing seam: bootstrap the full game stack against a `FakeRaftNode` pinned
  to `Leader` under pure virtual time, with no real Raft engine anywhere.

```kotlin
// Server-core: every peer bootstraps identically; the placement decides who votes.
val placement = ConsensusPlacement.serverCore(coreIds)
val session = backgroundScope.gameNode(seam, coreIds, placement = placement)
val game = TurnSequencer(session.node, Move.serializer())   // identical consuming code
```

## Application channels — `GameSession.appChannel`

Ride extra named application traffic (chat, cursors, voice signalling, …) over the **same
fabric** as consensus. `session.appChannel(name)` returns a `Seam` for that name, nested as
a `NamedMux` under the reserved app-envelope tag — so the app wire-layout is identical across
all three bootstrap paths, and there is no second connection. The application owns the entire
name namespace (no reserved names). Creating a channel subscribes its view before returning;
it buffers arriving frames until collected. Frames arriving before the peer creates that name
are not replayed (`replay = 0`).

```kotlin
val chat = session.appChannel("chat")
scope.launch { chat.incoming.collect { frame -> renderChat(frame.payload) } }
chat.broadcast(message.encodeToByteArray())
```

`GameSession.close()` is a hard local teardown — it stops the node's loops, then closes the
fabric (idempotent). It is **not** a graceful cluster departure; hand off leadership and/or
change membership first for that.

## Driving the game — `TurnSequencer`

`TurnSequencer<A>(node, serializer)` wraps a `RaftNode` with typed actions — pass
`session.node`. `propose(A)` submits an action from any node and suspends until a quorum
commits it (use `propose(A, requestId)` for cross-crash exactly-once); `events` delivers every
turn event in order on all nodes (leader and followers alike): committed actions as
`TurnEvent.Committed` and, with log compaction on, snapshot installs as `TurnEvent.Reset`. Each
`TurnEvent.Committed.indexed` carries a non-null `dedupKey` — fold it through a
`ClientSessionTable` to preserve exactly-once.

`events` delivers only what commits after you collect it. To rebuild a game from the log, collect
`eventsFrom(fromIndex)`: it replays the committed turns, then follows the live ones. If the log
below `fromIndex` was compacted away, it starts with a `TurnEvent.Reset`.

```kotlin
val game = TurnSequencer(session.node, Move.serializer())
val events: Flow<TurnEvent<Move>> = game.events
val entry: IndexedAction<Move> = game.propose(Move(row = 0, col = 0))
```

## Optimistic UI — `SpeculativeSequencer` and `SpeculativeGame`

`SpeculativeSequencer<S, A>` wraps a `TurnSequencer` and applies local actions
*optimistically* before a quorum commits them, then rolls back and replays if the
committed order differs from what was predicted.

```kotlin
val speculative = SpeculativeSequencer(
    sequencer = TurnSequencer(session.node, Move.serializer()),
    game = myGame,           // SpeculativeGame<GameState, Move>
    initialState = state0,
    scope = viewModelScope,
)

// Observe for UI — always up to date, including speculative moves:
speculative.speculativeState.collect { render(it) }

// Propose a local move (optimistically applied immediately, quorum-confirmed later):
try {
    speculative.propose(myMove)
} catch (e: LeadershipLostException) { /* retry */ }
```

`SpeculativeGame<S, A>` is the consumer-owned state-machine contract the sequencer
calls:

| Method | Role |
|--------|------|
| `apply(state, action): S` | Advance the state by one action — must be **pure and deterministic**. |
| `snapshot(state): S` | Capture an independent checkpoint (deep-copy if `S` is mutable). |
| `restore(snapshot): S` | Reinstate a snapshot before replaying the pending buffer. |
| `fromSnapshot(bytes): S` | Rebuild state from a Raft snapshot install — only needed with log compaction. |

**Constraints:** `apply` must be deterministic and pure — replay correctness depends on
it. With log compaction enabled, a snapshot install surfaces as `TurnEvent.Reset`: the
sequencer discards its pending buffer and rehydrates the authoritative state via
`fromSnapshot`, then folds later commits on top. Implement `fromSnapshot` for
compaction-enabled sessions; the default throws (fail-loud) the first time an install arrives.

**Refusing a move:** throw from `apply`. At `propose` the exception reaches the caller and nothing
is proposed. A move legal when proposed can be refused later, once another player's move has landed
first: a replay then skips it, and a commit of it leaves the state unchanged, on every replica alike.

**The action type needs value equality that survives the codec.** A commit arrives as a decoded
copy and is matched to a pending action with `==`, so use a data class of values. Equal actions are
interchangeable: another player's equal move retires your pending one, and until your own commit
lands the prediction omits it. The state still converges.

## Single-collection constraint

After any of the three entry points wraps the seam, **do not collect `seam.incoming`**.
`MuxSeam` eagerly subscribes to the underlying seam and becomes its sole consumer
(ADR-034 single-collection). A second collector races the Raft engine and drops
messages, causing silent liveness failures.

## `DuplicateHostException`

Thrown by `gameHost` when another peer on the same session has already declared itself
host. Detected via lobby presence before Raft bootstraps; the conflicting peer fails
fast rather than entering an inconsistent state. Exactly one peer per session must call
`gameHost`.

## Virtual-time testing

Pass `RaftConfig(expectVirtualTime = true)` via the `raftConfig` parameter to suppress
the test-dispatcher warning and run under a `StandardTestDispatcher`. This is the *only*
supported path to virtual-time execution — the production overloads default to
`RaftConfig()` (`expectVirtualTime = false`). See `fastRaftConfig` in the test harness
(`HarnessSmokeTest.kt`) for a ready-made short-timeout configuration.

`gameHost`, `gameJoin` and `gameSpectate` (and the `gameHosted`/`gameHostedRoom`/`gameJoinRoom`
wrappers over them) also build a lobby-presence `Quilter`, and under a `TestDispatcher` each of
them throws, naming itself, unless the test passes both
`presenceClock = MonotonicMillis { testScheduler.currentTime }` and a seeded
`presenceRandom = Random(seed)`. `gameJoin` and `gameSpectate` also want a `presenceWallClock` that
reads virtual time. `expectVirtualTime` excuses none of them: a peer
that runs on virtual time but reads the real clock or an unseeded random is not repeatable.
