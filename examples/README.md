# kuilt examples

Runnable, compiled examples showing how to compose kuilt modules. Each file is a
self-contained JVM test (`@Test`), compiled from `examples/src/test/kotlin/`.

```
./gradlew :examples:test                              # all examples
./gradlew :examples:test --tests "*TicTacToeChatTest*"  # one example
```

---

## Game & consensus

| File | What it teaches |
|------|-----------------|
| `TicTacToeTest.kt` | `TurnSequencer` + `FakeRaftNode` — typed game moves committed through a Raft log (no live network) |
| `TicTacToeChatTest.kt` | Full two-peer game via `gameNode` (roster-given bootstrap) with a convergent `Rga`+`Quilter` chat log riding `appChannel` on the same fabric |

## CRDT zoo (offline / value-object)

| File | What it teaches |
|------|-----------------|
| `ChatTest.kt` | `Rga` as a standalone value object — two replicas merge chat messages by hand with `Rga.piece`, no network |
| `CausalAddWinsTest.kt` | The `Causal` + `DotSet` lattice primitive — the engine behind ORSet, MVRegister, and ORMap |

## CRDT + live replication (`Quilter` over `InMemoryLoom`)

| File | What it teaches |
|------|-----------------|
| `GCounterReactionTallyTest.kt` | `GCounter` — grow-only per-replica reaction tally, converges via `Quilter.mutate` |
| `VoteTallyTest.kt` | `PNCounter` — upvote/downvote tally with decrement, net count converges |
| `SeatReservationTest.kt` | `BoundedCounter` — fixed seat pool split into per-replica quotas; quota transfer when one side runs low |
| `SharedTitleTest.kt` | `LWWRegister` — last-writer-wins shared title; timestamp+replicaId tie-break |
| `PresenceRosterLWWMapTest.kt` | `LWWMap` — presence roster; each peer owns its own key slot, no conflicts |
| `PresenceTest.kt` | `EphemeralMap` — "who's typing" indicator with TTL expiry and graceful departure |
| `GrowOnlyTagSetTest.kt` | `GSet` — additive tag set; join is set union, no tombstones |
| `AddWinsTagSetTest.kt` | `ORSet` — add-wins label set; concurrent re-adds survive concurrent removes |
| `TombstonedTagSetTest.kt` | `TwoPhaseSet` — permanently tombstoned label set; remove always wins |
| `MemberRosterORMapTest.kt` | `ORMap<String, GSet<String>>` — member roster with nested CRDT values; add-wins on keys, a set of devices per member |
| `CollabDocTest.kt` | `JsonCrdt` — concurrent edits to different fields of a shared JSON document merge without conflict |
| `ConcurrentEditTest.kt` | `MVRegister` — multi-value register; surfaces concurrent writes so the app can resolve the conflict |
| `RgaCollabEditTest.kt` | `Rga` + `Quilter` over a live seam — insert/delete at arbitrary positions, convergent collaborative text editing |

## Session & presence

| File | What it teaches |
|------|-----------------|
| `RelayRoomTest.kt` | `KtorRoomHost` relay-room topology — a single-voter Raft node behind a real WebSocket relay, learner admitted via `changeMembership` |
| `roompeer/ReleasedBuildRoomTest.kt`, `ReleasedBuildDataTest.kt`, `ReleasedBuildLogTest.kt` | A released kuilt and this one in one room, each in a process of its own, the data they share and their Raft log. Tests and not a pattern to copy; how to run another build is in [`session.md`](../docs/architecture/session.md#the-released-build-in-a-room-with-a-newer-one) |

## Cluster / server-side E2E (real Ktor WebSocket sockets)

| File | What it teaches |
|------|-----------------|
| `ServerClusterE2ETest.kt` | `ServerCluster` + `ClusterClient` M=1 — propose commits through a real WebSocket relay |
| `ServerClusterM3E2ETest.kt` | `ServerCluster` M=3 — three-voter consensus over real sockets |
| `ClusterClientProductionPathE2ETest.kt` | `clusterClient` production extension — single-endpoint proposal over a real admission handshake |
| `ClusterClientFailoverE2ETest.kt` | Cross-relay failover — relay A killed mid-session; client reconnects to relay B and continues proposing |
| `ClusterClientMultiClientHardeningE2ETest.kt` | Two learner clients connected at once + forced leader change + entry-relay kill mid-propose; each applies the other's commands throughout |
| `ConcurrentAdmissionE2ETest.kt` | Two clients connect simultaneously — both are admitted and each applies the other's command |
| `ExactlyOnceHappyPathTest.kt` | M=1 exactly-once deduplication — a retry with the same `requestId` coalesces to the original committed entry |
| `NoDoubleApplyFailoverTest.kt` | Exactly-once under mid-flight leader change + entry-server death — round-robin retry, `ClientSessionTable` dedup |

## Warp — federated learning

| File | What it teaches |
|------|-----------------|
| `warp/FederatedLearningExampleTest.kt` | End-to-end federated learning on the substrate: devices fetch a wasm training kernel by content address, and each device pins its training step **to itself** (`WarpNode.enqueueLocal`) so it runs only on that device's own private batch — captured in a node-local op, never serialized. Only the `(model, lr)` header and the resulting model update travel; the updates converge to one shared model through the replicated results board. The data never moves. The default test runs in-process under the `raftSimTest` virtual-time cluster; add `-Pwarp.fl.ws=true` to run the same round over a real Ktor WebSocket fabric (reader-run — it binds a localhost port, so CI skips it). Both print the convergence trajectory. |
