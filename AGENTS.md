# AGENTS.md

## What this is

**kuilt** is a peer-symmetric, multiplatform networking library. It moves
opaque byte frames between peers over interchangeable *fabrics* (WebSocket,
mDNS-discovered LAN, Apple Multipeer, WebRTC, Android Nearby) behind one
contract. It knows nothing about the application semantics that ride on top —
that's the consumer's job.

Published to Maven Central under `us.tractat.kuilt:*` (tagged releases), with
continuous snapshots on Tigris. Kotlin Multiplatform
(JVM, Android, iOS, macOS, wasmJs). See `docs/architecture.md` for the design
and `docs/usage.md` for how to consume it.

> **Status: in active development (pre-1.0).** The API and module layout are
> still moving as the extraction lands. Bias toward **aggressive, low-ceremony
> merging** — small PRs, auto-merge once green, fix-forward over long review
> cycles. The only hard gate is the `ci-required` check (below); everything else
> (up-to-date branches, reviews, signed-off discussions) is intentionally relaxed
> while the foundation settles.

## Module structure & dependency direction

"all" = the `kuilt.kmp-library` default target set: JVM, Android, iOS
(`iosArm64`/`iosSimulatorArm64`), macOS (`macosArm64`), wasmJs.

**Contract & core**

| Module | Targets | Role |
|--------|---------|------|
| `:kuilt-base` | all | `KuiltVersion` (`us.tractat.kuilt`), the version of the running kuilt, whose string the `kuilt.version-constant` convention plugin generates; no dependencies at all. **No other kuilt module depends on it** (#3464): every snapshot stamps a new version into it, so on native and wasm a dependent would recompile on every snapshot. A consumer declares it, versionless under the BOM. See `kuilt-base/module.md`. |
| `:kuilt-core` | all | The contract (`Loom`/`Seam`/`Swatch`/…), the `InMemoryLoom` reference impl, `MuxSeam` (multiplexes several logical channels over one fabric), and `CompositeLoom` (bonds several transports/"plies" into one multipath `Seam` — see `docs/ply-roadmap.md`). Depends on nothing but coroutines + serialization. |

**Libraries layered on the contract**

| Module | Targets | Role |
|--------|---------|------|
| `:kuilt-math` | all | Overflow-safe integer arithmetic, with no dependencies at all: `Long.plusOrNull`/`minusOrNull`/`timesOrNull`/`negateOrNull` answer `null` where Kotlin's operators would wrap, `Int128` holds an exact product or sum of `Long`s (`Long.timesWide`, `compareProducts`), and `mulDiv(a, b, divisor, rounding)` forms the product in 128 bits so only the quotient has to fit, rounding `FLOOR` or `CEILING` as the caller must say, and its `Int128` form `mulDiv(a: Int128, b, divisor, rounding)` does the same in 192 bits; `WideSum` keeps an exact running sum of them and refuses, rather than wraps, past 128 bits. Sits below `:kuilt-crdt` so the next module that counts can share it; see `kuilt-math/module.md`. |
| `:kuilt-crdt` | all | The delta-state CRDT zoo (`GCounter`/`PNCounter`/`GSet`/`ORSet`/`TwoPhaseSet`/`LWWRegister`/`MVRegister`/`LWWMap`/`ORMap`/`BoundedCounter`/`Rga`/`Causal`/`JsonCrdt`/`EphemeralMap`). Depends only on kotlinx-serialization and `:kuilt-math` (which depends on nothing), so its counters refuse an overflow instead of wrapping; no coroutines, no kuilt-core. |
| `:kuilt-store` | all | Durable key→bytes storage, and nothing else: `DurableStore` (`read`/`write`/`delete` under a `StoreKey`) promises that `write` returns only once the bytes are committed, so a caller can treat "the write returned" as "the data is safe". `InMemoryDurableStore` everywhere (**not** crash-safe — tests), `FileChannelDurableStore` on JVM/Android, `NSFileManagerDurableStore` on iOS/macOS, `IndexedDbDurableStore` on wasmJs. Depends on nothing but coroutines + atomicfu — deliberately, since a consumer wanting one durable blob should not inherit a CRDT lattice with it; see `kuilt-store/module.md`. |
| `:kuilt-seal` | all | Public-key sealed boxes: `SealedBox.seal`/`open` encrypt bytes to a recipient's `SealPublicKey` so only its `SealPrivateKey` opens them, with associated data bound to the box (P-256 ECDH + HKDF-SHA-256 + AES-256-GCM). Every seal draws a fresh ephemeral key and nonce from the platform CSPRNG; there is no deterministic form and no compression. The primitives are cryptography-kotlin's, over each platform's own implementation (JCA, CryptoKit, WebCrypto); this module composes them and owns no math. Depends on no other kuilt module; see `kuilt-seal/module.md`. |
| `:kuilt-identity` | all | One P-256 key per device, named by a `did:key`; the signed statements a room's admission exchange and grants are made of; per-platform key stores. Signing primitives are cryptography-kotlin's and SHA-256 is KotlinCrypto's, synchronous on every target so a statement hashes on virtual time; this module owns no cryptographic math beyond decompressing a point, which it does before any provider sees the key because Safari's WebCrypto refuses a compressed import: it takes the root itself on the JVM, Android and wasmJs, and on Apple checks CryptoKit's `y` against `y² ≡ x³ − 3x + b`, with every refusal decided in common code. It holds `DidKey` (the name, its syntax and on-curve checks, `verify`, and `verifyApp`), `DeviceKey` (a signing key: `generate`, and `signApp` for an app's own bytes, under an `app/` prefix no kuilt statement starts with; the raw `sign` is `@IdentityInternalApi`), the admission statements (`Challenge`, `AdmissionProof`, and `HostWelcome`, the host's signed word it admitted a joiner), `DeviceProof` (a signed proof of a device's key on one request: `sign`, `decode`, `isSignedBySubject`, over a subject, audience, resource and server nonce, and, in version 2, the persona it dials as), `ProofNonces` (a server's nonces for it, issued with no table and spent once: `issue`, `check`, `spend`, timed on a monotonic source, with a new secret drawn when the wall clock disagrees by more than the ttl), `DeviceProofGate` (a server's ordered check of a proof and the pass beside it: `verify` → `DeviceProofVerdict`, whose `Proven` only the gate builds and which records the persona a proof claims; `judgePersona` then answers a `PersonaVerdict` from the server's `PersonaCache` and the device's first frame), `Grant` (a host's signed pass back in: `issue`, `decode`, `isSignedByIssuer`), `GrantTrust` (is a presented grant good in this room now, for a host checking as a key or a persona (`GrantHost`) and a device presenting as a key or a persona's key (`GrantPresenter`): a `GrantVerdict`) with `RevocationList` (a host's cutoffs per device key or persona; `inMemory`, or `open` over a `DurableStore` so they survive a restart), and `DeviceKeyStore` (where a device keeps its key and the newest grant per host and scope, except that the pass on a room's `Welcome` replaces one dated in the future). `InMemoryDeviceKeyStore` forgets both with the process; `DeviceKeyStore.platform(...)` keeps them for real: on the desktop JVM a self-tested JWK file (`FileDeviceKeyStore`, `platform(appId, directory)`), on iOS a this-device-only Keychain item and on macOS a JWK file under Application Support (`platform(appId)`), on Android the Android Keystore with grants under `noBackupFilesDir` (`platform(appId, context)`), and on wasmJs a non-extractable WebCrypto key with grants in IndexedDB (`platform(appId)`). Every key store subclasses `:kuilt-conformance`'s `DeviceKeyStoreConformanceSuite`. A persona's signed statements: `PersonaStatement` (`decode`, `verifiedSigners`; a proposer-first signer list, and a `hash` over the layout alone), `Inception` (a persona's first statement), the statements after it (`Endorsement`, `Revocation`, `Amendment` with `AmendedCommitment` and `CommitmentRole`, `Retirement`, `Abandoned`), `PersonaId` (`persona:z` and base58btc of the inception's hash; `parse`), `CausalFields` (`Device`'s dot, `prev` and context, `Recovery`'s signer and context) with `ContextEntry`, `StatementHash`, `Commitment` (over a `CommittedKey`, whose passkey rpId it covers), `PersonaSealingKey`, `DeviceRank`, and `StatementSigner` (`DeviceKey.asStatementSigner`). A persona's keys: `PersonaKeyStore` (one `PersonaDeviceKey` per random `PersonaKeyHandle`, whose `signNext` takes the key's next seq and `prev` and keeps the statement as its head in one write, so a restore never rewinds the head without the key); every `DeviceKeyStore` is one, and its `forget` erases them. Depends on `:kuilt-store`, where revocations and every platform key store's grants are kept, and on `:kuilt-crdt` (`api`), whose `ReplicaId` and `Dot` a statement's causal fields name; see `kuilt-identity/module.md`. |
| `:kuilt-bolt` | all | Write-only operation archive kept *beside* a live replica rather than inside it: a `Bolt` takes the ops a replica applied, drops the `Compact` that records forgetting, and never merges back into the lattice — so how much history a machine keeps stops being a property of the group (a server's archive holds a year while the phone that fed it holds an hour). `BoltDecorator` is the wiring; a `replay` always ends in one `CleanTail`/`Truncated` verdict. `InMemoryBolt` everywhere, `MappedBolt` (memory-mapped segment files) on JVM/Android, `PosixMappedBolt` on iOS/macOS. Depends on `:kuilt-crdt`; see `kuilt-bolt/module.md`. |
| `:kuilt-quilter` | all | Live CRDT replication over a `Seam`: `Quilter` (renamed from `SeamReplicator`) drives delta-exchange, causal garbage-collection, anti-entropy, and `BoundedCounter` transfer coordination. Depends on `:kuilt-core` + `:kuilt-crdt`. |
| `:kuilt-gossip` | all | Partial-mesh overlay over a `Seam`: `GossipSeam` decorates a full-membership seam so `broadcast` floods only to a roster-derived **k-regular** active-neighbour view (`partialView` / `recommendedActiveViewSize`) and disseminates across the room via eager-flood-with-dedup (`GossipDedup`, bounded O(origins)) backstopped by `Quilter` anti-entropy — the O(N)→O(k) scaling decorator (epic #652; see `docs/gossip-mesh-design.md`). Pairs with `:kuilt-quilter` via `deltaTargets = { gossip.activePeers.value }`. Depends on `:kuilt-core` + `:kuilt-liveness`. |
| `:kuilt-deal` | all | Cryptographically fair card dealing over a `Seam`: `DealSession` (op-based shuffle/strip/quorum-reveal via the SRA commutative-encryption scheme, `SraScheme`) plus `FairRandom` (two-phase commit-reveal seed agreement, no trusted dealer). Depends on `:kuilt-core` + `:kuilt-crdt`. |
| `:kuilt-game` | all | Turn-based game facade over `:kuilt-raft`. Bootstrap entry points return a `GameSession`: `gameNode(seam, voterIds)` (roster-given — Raft elects symmetrically) and `gameHost`/`gameJoin` (appoint-the-host — one host admits joiners to quorum, `DuplicateHostException` on lobby-presence conflict). On top: `TurnSequencer` (propose/commit typed actions) + `IndexedAction` (committed action carrier) + `SpeculativeSequencer` (optimistic apply with deterministic rollback/replay), plus app-data channels over `NamedMux` (`GameSession.appChannel`). |
| `:kuilt-raft` | all | Raft consensus over a `Seam` — leader election + PreVote, log replication, log compaction + chunked `InstallSnapshot`, dynamic membership, linearizable reads (`readIndex()`, §3.6/§3.7) and graceful leadership transfer (`transferLeadership()` via TimeoutNow, §3.10). Ships the reference durable adapter `DurableStoreRaftStorage` (term/vote/leader-pin, log and snapshot as three fixed keys, one store per node), so it depends on `:kuilt-store` as well as `:kuilt-core`. |
| `:kuilt-cluster` | all (server side JVM/Android) | Server-cluster facade over `:kuilt-raft`: the two-tier overlay topology — a complete-graph voter core plus a sparse learner periphery — packaged as `ServerCluster` (server, JVM/Android via `KtorRoomHost`) and `ClusterClient`/`clusterClient` (client, all targets). Learner→leader propose forwarding with cross-crash exactly-once (`requestId` dedup), multi-relay star topology and cross-relay failover. Depends on `:kuilt-core` + `:kuilt-raft` + `:kuilt-session` (+ `:kuilt-websocket` on JVM/Android). |
| `:kuilt-heddle-core` | all | A whole fair-share scheduler in one process, with no network: `LocalHeddle` (weighted groups from a `Topology`, a lease per free slot charged at its real cost, `previewPicks`, and a snapshot across restarts), over the parts it is built from — `HeddlePolicy`, `EntitlementLedger`, and `FairShareAllocator` (the one copy of the pick-and-grant loop, with the seat bump and wake clamps). Depends only on `:kuilt-crdt`, `:kuilt-math` (`api`: its positions and origins are `Int128`) + kotlinx-serialization; `verifyHeddleCoreDependencies` in its build keeps the network and coroutines off its classpaths. Declarations the control plane needs are gated by `@HeddleInternalApi`; see `kuilt-heddle-core/module.md`. |
| `:kuilt-heddle-coroutines` | all | Waiting your turn for a slot in one process: `FairSharePool` holds a `LocalHeddle` and a slot count, and suspends a caller until fair share grants its leaf a slot, with no slot leaked when a waiter is cancelled at the moment of its grant; `withSlot` runs a block in the slot and charges the time it took, on return, throw and cancellation alike. Depends on `:kuilt-heddle-core` + kotlinx-coroutines (`api`) and atomicfu; see `kuilt-heddle-coroutines/module.md`. |
| `:kuilt-heddle` | all | Fair-share scheduling of one pooled resource across peers with no central referee: a tamper-evident, mergeable ledger of who was granted what, who delegated it onward, and who spent it, so each group gets the slice it was promised and an idle group's share is lent to a busy one — and it keeps working while the network is partitioned. The node and the Raft-governed control plane over `:kuilt-heddle-core`. Depends on `:kuilt-heddle-core` + `:kuilt-core` + `:kuilt-crdt` + `:kuilt-raft` + `:kuilt-quilter` + `:kuilt-liveness` (`api`; the quilter replicates the ledger, and its clock and config are on the public surface, as are the heartbeat config and partition events), and on `:kuilt-math` (`implementation`); see `kuilt-heddle/module.md`. |
| `:kuilt-liveness` | all | Peer-liveness detection over a `Seam`: `PartitionDetector` / `HeartbeatPartitionDetector` / `PartitionEvent` / `HeartbeatConfig`. Depends only on `:kuilt-core`; shared by `:kuilt-session` and (via #594) `:kuilt-game`. |
| `:kuilt-session` | all | Membership-aware `Room` over a `Loom` (`SeamRoom`): admit/identify handshake, roster, key-bound return, partition detection. `SeamRoomFactory` takes the device's `DeviceKeyStore` and a required device-id provider every join sends; a host-only device builds `SeamHostRoomFactory`, which has neither the id nor `join`. Every host entry point takes a `HostAdmission` whose `AdmissionPolicy` decides newcomers. Depends on `:kuilt-core`, on `:kuilt-identity` for the device keys admission runs on, on `:kuilt-quilter` + `:kuilt-crdt` for `RoomReplicator`, and on `:kuilt-liveness` (all `api`, since their types are in its public API: `AdmissionPolicy` decides on a `DidKey`, `RoomReplicator` returns a `Quilter`, and the room factories take a `HeartbeatConfig`). |
| `:kuilt-stream` | all | Byte-stream → message-link adapter: `framed()` wraps a kotlinx-io `Source`/`Sink` as a `Connection` with 4-byte length-prefix framing + oversize protection (`FrameTooLargeException`). The bridge a *stream* transport crosses to become a fabric; consumed by `:kuilt-tcp`. |

**Fabrics & discovery**

| Module | Targets | Role |
|--------|---------|------|
| `:kuilt-websocket` | all | Ktor WebSocket fabric — the "Far"/relay topology. `KtorClientLoom` everywhere; `KtorServerLoom` + `KtorRoomHost` on JVM/Android only. |
| `:kuilt-tcp` | JVM, Android | Raw TCP fabric (the pluggable-fabric-kit headline). `TcpLoom.host`/`join` adapt a Ktor socket via `:kuilt-stream`'s `framed()` + `handshaking()` into a 2-peer `Seam`; real-IO only (guards against virtual-time construction). |
| `:kuilt-multipeer` | iOS, macOS | Apple Multipeer Connectivity fabric — the "Near"/peer-to-peer topology. Provides `MultipeerRoomHost`. |
| `:kuilt-nw` | all (Apple impl) | Apple Network.framework full-mesh peer-to-peer fabric — every peer advertises, browses and dials, and the redundant double-dial is deduplicated into one link; TLS-PSK derived from `Pattern.roomKey`, which is a required bearer secret (an open session is refused). The replacement for `:kuilt-multipeer`, whose MultipeerConnectivity layer regressed on iOS 26 (MC is also deprecated as of Xcode 27). Native on iOS/macOS, plus a **macOS-only** desktop-JVM bridge over `libkuilt.dylib`: `appleNwLoom(serviceType, roomKey)` exists on the Apple targets and the JVM with the same parameters, so a desktop build and a phone build run one host election over it, and off macOS the JVM loom reports `Unavailable` and refuses a weave. See `kuilt-nw/module.md`. |
| `:kuilt-nearby` | all (Android impl) | Google Nearby Connections fabric — Android implementation behind `play-services-nearby`. |
| `:kuilt-webrtc` | all (browser/wasmJs) | WebRTC data-channel fabric. |
| `:kuilt-mdns` | JVM, Android, iOS | Bonjour/mDNS discovery. On JVM it depends on `:kuilt-websocket` (discovery feeds a WebSocket connection — discovery is orthogonal to topology). |

**Conformance & test support**

| Module | Targets | Role |
|--------|---------|------|
| `:kuilt-conformance` | all | The TCKs — `SeamConformanceSuite` and `RoomConformanceSuite`. Every fabric/room impl is verified by subclassing these; stores likewise subclass `DurableStoreConformanceSuite` and `DeviceKeyStoreConformanceSuite`, which runs the persona keys' `PersonaKeyStoreConformanceSuite` it extends. |
| `:kuilt-test` | all | Shared test utilities/fakes built on `:kuilt-core`. |
| `:kuilt-session-test` | all | Session test support (`FakeRoomFactory`, …). |
| `:kuilt-raft-test` | all | Raft test harness (`FakeRaftNode`, …). |
| `:kuilt-identity-test` | all | Identity test support: `FakeKeyScheme` and `fakeKeyStore(index)`, a synchronous `KeyScheme` whose signatures anyone can compute, so a room test on wasmJs never waits on a WebCrypto promise and stays on virtual time. Still refuses a wrong key, a wrong message and a tampered signature. Behind the `@TestOnlyKeyScheme` opt-in (level `ERROR`); a room selects it only by being built on a fake store. |
| `:kuilt-crdt-test` | all | The lattice-law TCK, `us.tractat.kuilt.conformance.lattice`: `LatticeLawSuite` (and `CompactableLatticeLawSuite`) binds any `Quilted` type through a `LatticeLawHarness` and checks that every replica converges, whatever order the merges arrive in, and that the encoded states agree byte for byte. Shipped in `commonMain` for subclassing. Depends only on `:kuilt-crdt` + kotlin-test, so a binding's test classpath does not carry identity, session, raft or store; `:kuilt-conformance` re-exports it (`api`) for consumers who reached it there before #4132. |
| `:kuilt-deal-test` | all | Commutative-scheme TCK — `CommutativeSchemeConformanceSuite` verifies any `CommutativeScheme` impl (round-trip recovery, commutativity, strip-order independence, key distinctness). Shipped in `commonMain` for subclassing. |
| `:kuilt-gossip-test` | all | Gossip test support — `inMemoryStarOf(n)` returns a `Star`: a started in-memory star of `GossipSeam`s (a hub plus n clients) with an accept handle (`Star.source`) for admitting a fresh client mid-test. |
| `:kuilt-warp-test` | all | Warp's published test infrastructure: the sandboxed-WASM conformance TCK plus `MultiNodeWarpSim` / `warpSimTest` — the deterministic virtual-time multi-node harness (warp's analogue of `:kuilt-raft-test`'s `MultiNodeRaftSim`; use it, don't hand-roll one). |
| `:kuilt-otel-tap-test` | all | Log-tap test/CI support over `:kuilt-otel-tap` — `awaitLog` / `awaitLogBodyContaining` for live-tailing a tapped device from a test or simulator harness. |
| `:kuilt-scale` | JVM | Scaling/bench harness: `MeteredSeam` + `SeamMetrics`/`ClusterMetrics` message-complexity counters, `ConvergenceTracker`, and `buildInMemoryMesh(n, topology)` (complete graph / ring / star). **Not published** — plain `kotlinJvm`, no `kuilt.publish`, excluded from the BOM. Real-TCP layer is opt-in via `-Pscale.tcp.tests=true`. |

**Observability**

| Module | Targets | Role |
|--------|---------|------|
| `:kuilt-otel` | all | Offline-first OpenTelemetry: record traces, metrics and logs on any target and have them reconcile across devices when connectivity returns (`WarpTelemetry`, `WarpOtlpBridge`, `WarpLogRecordExporter`). Re-merging a saved snapshot is idempotent by full value; retrying an unstamped span export after an indeterminate write and a restart can leave distinct stamped copies with the same span id. Depends on `:kuilt-crdt` + `:kuilt-core` + `:kuilt-store` + `:kuilt-math`. |
| `:kuilt-otel-tap` | all | Pull the logs off a device by **joining it as a peer** — a test or CI process connects to a running app over a fabric and reads the offline-first buffer it already keeps (`LogTapClient`). |
| `:kuilt-otel-logging` | all | The uniform capture edge: `installLogCapture` routes an app's existing `kotlin-logging` output into the durable telemetry buffer, through one call on every platform. |
| `:kuilt-otel-logback` | JVM, Android | Catches what *other* libraries log through Logback (frameworks, transitive deps) into the same buffer. |
| `:kuilt-otel-log4j2` | JVM, Android | The same for Log4j2. |
| `:kuilt-otel-sdk` | JVM, Android | Bridges an app's *existing* OpenTelemetry SDK setup into the offline-first buffer — trace-context propagation and export, both additive and optional. |
| `:kuilt-otel-otlp` | all | Forwards the buffered spans/logs/metrics to any OTLP/HTTP collector when the network returns, sending only what the endpoint has not already received. |
| `:kuilt-otel-bench` | JVM | Cost measurements for the telemetry buffer on a server: what one `incrementSum`/`setGauge` costs as the series count grows, what each durable write costs, what the OpenTelemetry SDK bridge and an OTLP drain cost. **Not published** — plain `kotlinJvm`, no `kuilt.publish`, excluded from the BOM. The default build runs each arm once at small sizes; the measured runs are opt-in via `-Pkuilt.benchmark.tests=true`. |

**Warp** — the coordination-free distributed scheduler. Pre-1.0 playground: outside the stability surface, API may change.

| Module | Targets | Role |
|--------|---------|------|
| `:kuilt-warp` | all | Spread a pile of work across whoever is connected, with no central boss and no peer doing the same job twice (`WarpNode`). See `docs/warp-vision.md`. |
| `:kuilt-warp-runtime` | all | The sandbox that *runs* code another peer sent you: a walled-off WASM engine with no files, no network, no clock, and no way to run forever. |
| `:kuilt-warp-compiler` | JVM, Android | The real optimizer a **compiler node** runs — implements `:kuilt-warp`'s `WasmOptimizer` seam by exec'ing a bundled `wasm-opt` (Binaryen). JVM/Android only: Apple bans externally-delivered machine code and a browser peer cannot fork a process. |
| `:kuilt-warp-ksp` | JVM (build-time) | The `@WarpOp` symbol processor. Deliberately not a KMP module — a KSP processor always runs on the JVM inside the build, and the code it generates is plain `commonMain`. In-repo modules apply the `kuilt.warp-ops` convention plugin instead of wiring it by hand. |
| `:kuilt-warp-planning` | all | The G4 coordination-cost model and planner over a `Draft` pipeline: `coordinationCost` scores what a monotonicity-aware executor would pay, and `Draft.plan()` rewrites the draft to a fixpoint (via `optimize()`) to minimise it. |
| `:kuilt-warp-ml` | all | Learn one shared model from everybody's data without anybody handing over their data — federated aggregation over the mesh instead of collection on a server. |
| `:kuilt-warp-otel` | all | Records `WarpNode` execution metrics (executions / duplicates / failovers) into a `WarpMetricExporter`. Idempotent under retry: the node's counters and the exporter's SUM series are the same `GCounter`. |
| `:kuilt-warp-heddle` | all | Fair share *for* warp: layers `:kuilt-heddle`'s ledger over warp so "the interactive work gets three times the grid the batch work does" is expressible, without changing how warp picks who runs what. |

**Packaging**

| Artifact | Role |
|----------|------|
| `:kuilt-bom` | A Gradle/Maven platform (`java-platform`) that constrains every kuilt module to one aligned version. Consumers import it once (`implementation(platform("us.tractat.kuilt:kuilt-bom:<v>"))`) and then declare modules without versions. Not a KMP code module. |

Fabric and feature modules depend on `:kuilt-core` (some also on sibling
libraries — e.g. `:kuilt-mdns` → `:kuilt-websocket`, `:kuilt-deal` →
`:kuilt-crdt`, `:kuilt-raft` → `:kuilt-store`). The dependency arrow never
points back into `:kuilt-core` — it must stay free of fabric-specific imports.

**These tables are enforced — `verifyModuleTable` (in the root `build.gradle.kts`, wired into
`check`, and run in the `doc-citations` CI job so a docs-only edit is covered too) fails the build
when a `:kuilt-*` module in `settings.gradle.kts` has no row above, or when a row names a module that
is no longer in the build (#2257).** There is no allowlist — adding a module means adding its row in
the same PR. Two things it leans on that are easy to move by accident: the `## Module structure &
dependency direction` heading, which bounds the scan (renaming it fails the build, deliberately), and
the row shape — a line beginning with the module path in backticks, in a real table rather than a
fenced example, since fenced blocks are skipped. It checks **presence and identity only, never a
row's content**: the prose, the targets and every type name in a row are unpinned, and two invented
type names reached review this way. Grep a symbol before you put it in a row.

## The contract (one-paragraph orientation)

`Loom` is a factory: `weave(Rendezvous): Seam` is the single abstract method —
pass `Rendezvous.New(pattern)` to host a session or `Rendezvous.Existing(tag)` to
join one. Convenience wrappers `host(Pattern)` and `join(Tag)` delegate to `weave`.
`availability(): FabricAvailability` reports whether the fabric is usable on this
runtime. `Seam` is one peer's *symmetric* view of a multi-peer session — there is
no client/server split at this layer; a 2-peer WebSocket connection is just the
degenerate `peers.size == 2` case. `Swatch` is the opaque, binary-only frame.
`incoming: Flow<Swatch>` is **single-collection** — collect it once per `Seam`;
fan out with `shareIn`, never collect twice. This is the cohered contract of
ADR-034 / ADR-002; the full rationale is in `docs/architecture.md`.

## Build & test commands

Non-interactive shells don't load `~/.zshrc`, so source SDKMAN and select JDK 25
first (the major CI builds on):

```bash
source ~/.sdkman/bin/sdkman-init.sh && sdk use java 25.0.2-tem
```

| Task | Command |
|------|---------|
| Full build + all tests | `./gradlew build` |
| JVM tests only (fast inner loop) | `./gradlew jvmTest` |
| One module's JVM tests | `./gradlew :kuilt-core:jvmTest` |
| A single test class | `./gradlew :kuilt-core:jvmTest --tests "*SwatchTest"` |
| All platforms' tests | `./gradlew allTests` |
| wasmJs / iOS sim / macOS | `./gradlew wasmJsTest` · `iosSimulatorArm64Test` · `macosArm64Test` |
| Static analysis | there is none — see below |
| Check / refresh the public-API dumps | `./gradlew checkKotlinAbi` · `updateKotlinAbi` |

**Every published module has a committed public-API dump, and `check` fails when the code drifts from it (#2684).** The `kuilt.kmp-library` plugin turns on KGP's ABI validation, which writes `<module>/api/jvm/<module>.api`, `api/android/<module>.api` and one `<module>.klib.api` for the native and wasm targets. A PR that changes public API on purpose runs `./gradlew updateKotlinAbi` and commits the diff, and the PR body says which change it records; updating the dump only to turn the build green hides the change the gate exists to show. **A module with a cinterop on any native compilation, test included, is checked on macOS only** (today `:kuilt-nw`, `:kuilt-otel-logging`, `:kuilt-warp-runtime`). Linux cannot build its Apple klibs, and KGP then infers their dump from wasmJs, so a wasm-only declaration lands in the Apple targets and the check goes red with no code change. The convention plugin therefore skips `checkKotlinAbi` and `updateKotlinAbi` for those modules off macOS, and the PR build does not check their API at all, JVM and Android included. Refresh their dumps on a Mac, or with `gh workflow run apple-nightly.yml --ref <branch> -f update_abi=true`, which uploads the dumps as the `abi-dumps` artifact. The nightly `abi` job catches their drift after merge. **The gate carries a positive control**: `.github/scripts/abi-gate-control.sh`, the last Gradle step of build-jvm, plants drift in `:kuilt-math` and fails unless `checkKotlinAbi` executes, passes on a matching dump and reds naming exactly the drifted declarations. It also dry-runs build-jvm's `./gradlew build` command, read from `ci.yml`, and fails unless that build runs `:kuilt-math:checkKotlinAbi`. Run it locally after any change to the plugin's ABI wiring, the build step's `-x` list or the Kotlin pin. The plugin has two switches, because KGP activates validation on any read of `kotlin.abiValidation` as well as on the call: the `abiValidation()` call (`kuilt.kmp-library.gradle.kts:33`) and the read in the off-macOS skip (`:265`). Deleting the call alone leaves the gate on.

**kuilt has no Kotlin linter (#2540).** No detekt or ktlint. Vale checks documentation prose only (see Readability checks below). `detektAll` and `detekt` are not tasks; a brief or a doc telling you to run either is stale. Static analysis here is **37 hand-rolled `check`-wired Gradle tasks** in the root `build.gradle.kts` (the dependencies of its `rootGuards` task, which `check` depends on) — including `verifyDocCitations`, `verifyModuleTable`, `verifySampleLinks`, `verifySamplesAreRun`, `verifySeamHarnessCoverage`, `forbidTightRunTestTimeout`, `forbidProductionDispatcherInTests`, `forbidNotNullAssertionInUnresolvedSource`, and `forbidBareRunCatching`. Most are source scans, so unlike a linter's per-source-set task graph they cover **every** source set on **every** platform, `:spike` and `commonTest` included. Most of the rest read the build itself: `forbidSourcelessKmpTarget` reads KGP's target model, and `forbidImplementationTypeInPublicApi` checks each module's committed ABI dumps against what Gradle's dependency model exports to its consumers. `verifyTimeoutShapeHostSleep` is neither: it replays a fixed log through the timeout reporter, a self-test of the reporter. `./gradlew rootGuards` runs all of them without the rest of `check`; each has a long header comment saying exactly what it does and does not see.

**Why there is no Kotlin linter, so nobody re-derives it.** detekt ran here until #2540 and enforced nothing that was both working and unique. `buildUponDefaultConfig = false` meant only five rules were live. The four production ones all need **type resolution**, and detekt 1.23.8 pinned a Kotlin 2.0.21 frontend whose metadata **read ceiling** is `[2,1,0]` while every binary on the classpath is `[2,2,0]`–`[2,4,0]`; metadata a frontend cannot read is **silence, not an error**, so those rules saw only compiler built-ins, Java/JDK types, and declarations in the task's own source files (#2471). `val m: MutableMap<Long, String> = mutableMapOf(); m.remove(k)!!` was REPORTED while `val m = mutableMapOf<Long, String>(); m.remove(k)!!` was SILENT — same file, same task — and repo-wide `detektAll` was green on 12 true-positive `!!`. The fifth rule, `ForbiddenImport` on `Dispatchers`/`GlobalScope` in test sources, was a strict **subset** of `forbidProductionDispatcherInTests`: proved by experiment on four planted probes before removal — both import shapes in `jvmTest` red on both; the same import in `commonTest` and a member import `Dispatchers.Default` in `jvmTest` red on the guard and **blind** to detekt. What dropping it did cost: the built-in- and Java-typed sliver of `UnnecessaryNotNullOperator` and `CastNullableToNonNullableType`, the two rules with no lexical substitute — accepted deliberately. Re-adopting a linter is not foreclosed (detekt 2.x under `dev.detekt` pins this repo's exact Kotlin and would restore type resolution in full), but a proposal has to beat that measurement, not the idea of linting.

**Android Lint is the same shape one layer over, and it sits *inside* `ci-required` (#2595).** `lint` runs from `check` → `build` → `ci-required` with AGP's default `abortOnError = true`, across every `kuilt.kmp-library` module × three analyze tasks — and it is **blind to every Kotlin *library* symbol**. Lint 31.13.2 (AGP 8.13.2) bundles `com.android.tools.external.com-intellij:kotlin-compiler`, whose `META-INF/compiler.version` reads `2.2.20-Beta1-for-lint`, so its read ceiling is `[2,3,0]` while kotlin-stdlib/kotlin-test 2.4.10, play-services-nearby and every sibling `us.tractat.kuilt_*.kotlin_module` are all `[2,4,0]`. Unreadable metadata is **silence**, so lint prints "No issues found" in both states. Silently unenforced: every check keyed on a Kotlin library symbol — stdlib, coroutines, serialization, Ktor, any sibling kuilt module. Still live: everything keyed on **Java/JDK/Android** APIs, which is what the positive controls fired on (four Java/Android arms red, both kotlin-stdlib arms silent, and forcing `kotlin-stdlib:2.2.20` onto one module made the silent arms fire — causation, not correlation). The **Kotlin compile is fine** — `androidUnitTest` resolves a full classpath; the emitter is lint alone. **There is nothing to bump**: lint's frontend is pinned by AGP, the same trade detekt's was before #2540 dropped it. So the decision, recorded rather than left implicit, is that **lint stays in `check`** — a partial gate beats none for a library with this thin an Android surface — and `forbidLintFrontendSkew` in the root build reds when AGP's bundled frontend catches up, so this paragraph cannot quietly become false. What was **not** measured: whether any *real* finding is missed repo-wide. Treat a green `lint` as evidence about Java/Android APIs only.

**`!!` is banned by `forbidNotNullAssertionInUnresolvedSource`**, a per-file count ratchet over every source set under a module's `src/` (887 Kotlin sources in the task's output, #2039/#2471), and it is now the only thing in the repo that sees the operator. It sees neither a typealias nor a helper. `commonTest`/`commonSamples`/`jvmAndAndroidTest` are the one carve-out, too big to baseline today (#1960).

**Verify before marking a PR ready: `./gradlew :<module>:jvmTest :<module>:macosArm64Test :<module>:checkKotlinAbi rootGuards --no-watch-fs` for each module you touched, and let PR CI run the rest.** While iterating, `--tests` on `:<module>:jvmTest` is enough. Never run a whole-project local gate. `rootGuards` is the root source-scan guards, which take seconds and which no test task reaches. PR CI runs on GitHub-hosted Linux: `build-jvm` runs the full `./gradlew build` (JVM, both Android variants, every `check` guard, the `:examples` E2E tests) and `build-native` runs `wasmJsTest`. What it cannot run is an Apple test, which runs only in `apple-nightly`, after merge. So the local gate's job is the Apple targets of what you changed, because a cross-target claim needs a cross-target run (below) and this is the one run CI cannot do. `macosArm64Test` is enough: `iosSimulatorArm64Test` walks the same Kotlin/Native trajectory and is left to the nightly. Add `wasmJsTest` for the module when the change is target-sensitive.

**Why scoped, not whole-project and cached: the build cache never serves a Kotlin/Native test.** KGP marks `KotlinNativeTest` `@DisableCachingByDefault`, so `macosArm64Test` is skipped only when it is up to date *in the same worktree*. A fresh worker worktree has run nothing, and CI's remote cache holds Linux results only, so a whole-project `macosArm64Test` re-runs every module's Apple suite. That is ~15 minutes for `:kuilt-heddle-core` alone, paid on PRs that never touched it. JVM test tasks do cache, so the cost is all in the Apple half.

**Widen the scope when the change reaches other modules' Apple code.** A new abstract member on a conformance suite or a widely implemented interface can break a subclass in another module's `appleTest`, which no JVM or wasm run compiles. Add those modules' `macosArm64Test` (`git grep` the subclasses). Add `checkKotlinAbi` for a cinterop module (`:kuilt-nw`, `:kuilt-otel-logging`, `:kuilt-warp-runtime`), since CI skips their API check off macOS. A cache hit on a task whose inputs you did not change is a legitimate result, and so is CI's: the remote cache is written only by CI on `main` (`settings.gradle.kts`), so a hit there means the inputs match a build `main` ran. A full local `./gradlew build` is for what CI cannot tell you before you push, such as a `build-logic` change. Four false greens recur here, and each says which run covers it. (1) `jvmTest` (or a scoped `:module:jvmTest`) does **not** compile the Android variant — a `commonTest` source can compile on JVM yet fail `compileDebugUnitTestKotlinAndroid` (and Kotlin/Native test targets) on a type-inference difference the JVM compiler accepts. CI runs the full `./gradlew build`, so it catches this; your local `jvmTest` won't. (2) Gradle's **build cache** can serve a stale `FROM-CACHE` "success" for a test-compile task whose source is actually broken, so a re-run "passes locally" without executing the failing code. So when a test-compile task whose source you just changed shows `FROM-CACHE`, distrust it: re-run that module as `./gradlew clean && ./gradlew :<module>:build --rerun-tasks --no-build-cache` and confirm the tasks are genuinely `EXECUTED`. The same uncached run is the tool for a mutation or revert-check row and for an incremental-compilation symptom such as an ICE. "Built locally" via `jvmTest` is not proof the Android variants compile; CI's `build` is. (3) A **`:<module>:build`-scoped build is a false green for consensus/runtime *behavior* changes** — even the full *module* build (not just `jvmTest`) skips the downstream `:examples`/`:kuilt-cluster` **E2E cluster tests**, which exercise the whole runtime stack. A change to `:kuilt-raft` consensus *behavior* (election / replication / membership / forwarding) that passes every `:kuilt-raft` test can still break a cluster E2E invariant — e.g. a forward-reaping change broke `ClusterClientMultiClientHardeningE2ETest`'s "no double-apply", entirely invisible to `:kuilt-raft:build`. CI's full build runs them; the local gate above does **not**: `:examples` is a plain `kotlinJvm` module whose test task is `test`, so `jvmTest` never selects it. For such a change add `:examples:test` to the local gate (a `--tests` filter on the cluster E2E classes is enough). (4) **`--rerun-tasks` alone is not "cache-disabled": it does not clear Kotlin's incremental-compilation state, which is why `clean` leads the command (#1913).** That state is not a tracked task *output*, so re-executing a task need not delete it. Measured on Kotlin 2.4.10, and again on 2.4.20 and 2.4.21 with the same result, by planting a sentinel file in every Kotlin IC directory and running one `:kuilt-core:build --rerun-tasks`: the IC directories of ordinary **compile** tasks *are* cleared (**0 of 9** sentinels survived — Gradle's stale-output cleanup reaches them), while the IC directory of the Kotlin/Wasm **link** task `compileTestDevelopmentExecutableKotlinWasmJs` is **not** (**1 of 1** survived, with that task confirmed `> Task` `EXECUTED` in the same run, so this is the task family and not a skipped task). A task therefore re-runs "from scratch" while still reading state an earlier, differently-shaped execution wrote — the condition that produced #1893's ICE. **`clean` is the mechanism because it is a *task*, and only a task runs on a configuration-cache hit.** With `org.gradle.configuration-cache=true` (the default here) a hook in `settings.gradle.kts` on `gradle.startParameter.isRerunTasks` — the fix #1913 originally proposed — **never runs**: `--rerun-tasks` *reuses* the configuration-cache entry, so settings is not evaluated at all, and a `-P` gate flag fares no better, firing once on the invocation that changes it and silently no-oping on every one after. Both were measured with a `println` in `settings.gradle.kts`; it prints only under `--no-configuration-cache`. **Do not "optimise" this into a wipe keyed to specific paths** — the paths move, and have already: #1913's own table named `<module>/build/klib/cache` (37 dirs when filed), which is **0** today because of `kotlin.incremental.wasm=false`, while the path that table recorded as empty is the live one. `clean` is backend-agnostic and cannot rot. That matters because a new retaining family is one property away. Kotlin/Native link IC (`kotlin.incremental.native`) was on by default in 2.4.20-Beta2 and is off again in 2.4.20 and 2.4.21; opted in on 2.4.20, its `build/kotlin-native-ic-cache/` kept **3 of 3** sentinels through `--rerun-tasks` and lost them to `clean`. #1914 may also restore wasm IC. Two caveats: root `clean` does not reach the `build-logic` **included build**, whose two IC directories belong to ordinary compile tasks and so are covered by the mechanism above; and `clean` is a separate invocation (`&&`) rather than a task in the same one because `org.gradle.parallel=true` makes intra-invocation `clean`-versus-build ordering a thing to reason about rather than rely on.

**A cross-target CLAIM needs a cross-target RUN — `jvmTest` is not merely incomplete here, it is misleading (#2592).** Any statement of the form *"this arm never fires"*, *"this tolerance is inert"*, *"this branch is unreachable"* or *"`prefixSafety` is 0 across 80 runs"* is a claim about **every** target, and only `allTests` (or at least one native target plus `wasmJs`) can back it. The three cases above are about *compiling*; this one is about **executing a different trajectory**: a seeded property generator that walks a hash-ordered collection reaches different states on JVM and Kotlin/Native from the same seed (see the seeded-generator rule under *Coroutine test determinism*). So a clean, well-run, 80-sample JVM measurement can be a *correct measurement of the wrong trajectory*, and nothing in the number says so. The near-miss that produced this rule: a JVM measurement of `0 / 80` justified deleting a tolerance, and `:kuilt-heddle:build` reddened on `iosSimulatorArm64` where the same seed reaches breach 17. Before deleting a tolerance, pinning a zero, or removing an "unreachable" arm on the strength of a measurement, run it on a native target too.

**And do not then treat one target as the representative — the coverage is the UNION (#1979).** Once you know JVM is blind to a determinism defect, the tempting economy is to run a native target *instead*. That is wrong in the other direction: measured on #1979 the two families reddened **disjoint arms of the same suite** — JVM caught the three *associativity* arms and passed `convergesAtSeedZero`, while `macosArm64` and `wasmJs` caught *permutation* and *commutativity* and passed all three associativity arms. Same seeds, same code; `HashMap` is bucket-ordered on JVM and insertion-ordered on Native/wasm, so each walks a different trajectory to the same defect. Run all three and read the rows together. Two corollaries that are easy to get backwards: a differing failure **count** across targets (5 vs 3) is usually different **arms**, not different severity — compare which assertions fired, never the total; and a **`failures=0` row taken PRE-fix is the vacuous case, not a pass** — that arm cannot see the defect at all, so its green afterwards proves nothing and is an evidence-grounds block whatever CI says.

**A `-P`-gated probe must never decide at runtime whether to run.** A self-skipping `@Test` is a
green XML row that says the same thing whether it did the work or none of it, which defeats the one
check that catches an un-run rig — count the test in `build/test-results/`. Duration is not the
fallback: `macosArm64Test` reports `time="0.0"` for a Kotlin/Native run that provably completed 3 000
iterations, so on the one target where a gate *must* be an env var the clock is not a witness at all.
Gate at the **task** level over `AbstractTestTask` (`Test` silently misses every native target — a
`KotlinNativeHostTest` is not a `Test` task) so an un-run probe is *absent* from the XML, or on the
JVM use `Assume.assumeTrue`, which is recorded as `skipped`. `forbidRuntimeSelfSkippingProbe` in the
root build enforces it. Separately, **every stress probe asserts its own iteration count** — on K/N
that is the only witness that the body ran, and it is what stops an arm asserting an *absence* from
passing by never having executed.

## Conventions specific to this repo

**Remedy shape — a type before a guard, a guard before a paragraph (#2752).** The structural audit
behind #2752 measured which fixes ended their defect class and which kept producing instances.
Where a class got a *type* — `init { require(...) }` on the wire type plus its codec TCK (#1822) —
it stopped within a week. Where it got a lexical scan, a paragraph in this file, or a TCK
obligation for a property only a type can carry, the remedy's own blind spot became the next issue:
47 times in six weeks, the whole cancellation and roster families. So **before wiring a new scan,
write down whether the property is type-shaped, needs a type-resolving linter, or is genuinely
lexical, and why the stronger option was rejected — and commit a positive control the scan must red
on, in the same PR.**

The five recurring shapes — an available-but-optional primitive policed by a scan, a fabric
implementing `Seam` directly instead of composing `Connection`, a conformance suite whose reference
cannot fail, a decomposition tracker closed and never re-read, and appending the rationale here —
are enumerated with their receipts in #2752. This file carries the rule and the pointer rather than
the evidence, which is the fifth shape applied to itself.

- **`explicitApi()` is enforced** (set in the `kuilt.kmp-library` convention
  plugin). Every public declaration needs an explicit visibility modifier or the
  build fails. New public types get `public`.
- **Internals shared across a module split take a `@…InternalApi` opt-in marker, and nothing
  else does.** When one module has to read another's internals — `:kuilt-heddle`'s control plane
  reading `:kuilt-heddle-core`'s ledger, for instance — `internal` cannot cross the boundary, so
  make those declarations `public`, annotate them with a
  `@RequiresOptIn(level = ERROR)` marker that says there is no stability promise
  (`HeddleInternalApi` is the pattern), and opt in through `compilerOptions.optIn` in the
  modules that need them. The ABI dump shows them; do not filter them out. It is not a way to
  publish an API you are unsure about: Java callers ignore opt-in, so it only marks the surface.
- **Build logic is centralized** in `build-logic/`: `kuilt.kmp-library` defines
  the standard target set + Android namespace (`us.tractat.kuilt.<module>`);
  `kuilt.publish` wires the in-tree `TigrisStaging` (file://) Maven repo that
  `publish.yml` stages publications into. New modules apply
  `id("kuilt.kmp-library")` and almost nothing else. A module that deliberately
  does **not** — a bench harness, a KSP processor, a demo app — needs no extra
  lint wiring: there is no Kotlin linter, and the root build's guards are source scans
  that reach every module by construction (#2540 removed `kuilt.detekt-jvm`,
  `kuilt.detekt-kmp` and the `forbidUnlintedModule` guard that policed them).
  A published module needs a third edit beyond `settings.gradle.kts` and its
  module-table row (above): a branch in `moduleDescription()` in
  `build-logic/src/main/kotlin/kuilt.publish.gradle.kts`, the POM description
  Maven Central search and klibs.io show a reader. It has no fallback — the
  `else -> error(...)` arm fires at the eager, configuration-time call site
  (`description.set(moduleDescription(project.name))`), so an omitted module
  fails *before* any task runs, including `verifyModuleTable` itself. Hit for
  real extracting `:kuilt-store` (see #2498). Since #2770 there is a **fourth**
  edit, and it is mechanical: run `python3 .github/scripts/llms-txt.py` and commit
  the result, because that same POM description is what the generated `llms.txt`
  shows a coding agent in a consumer repo. CI reds with the command if you forget.
  The index derives its module list from exactly the branches of
  `moduleDescription()`, so that missing fallback is also what keeps the index
  complete rather than merely current.
- **A per-build value lives in a module that only its readers depend on, and it is never a
  `const` (#3464).** Every snapshot publishes at a new `-Pversion`, so whatever the version
  reaches recompiles on every snapshot. Through five `api` edges onto `:kuilt-base` it reached
  nearly every compile, and the publish job grew from 2 to 30+ minutes. A klib carries every
  literal, so on native and wasm only staying off the module helps. The stamp-invariance step
  enforces it: `.github/scripts/stamp-invariance.sh`, in `build-jvm` and in `apple-nightly`,
  re-runs the compile and JVM test tasks at a changed version and fails on any that re-ran outside
  `.github/stamp-invariance-allowlist.txt`. A module that starts reading `KuiltVersion` adds
  itself there in the same PR.
- **Spec-critical refactors get a spec-conformance review, not just a behavior-preservation
  review** — see `.claude/rules/consensus.md`.
- **A conformance property is only as strong as the weakest failure the REFERENCE implementation can
  reach.** When the in-memory reference makes a failure structurally impossible, nobody writes the
  property for it, the suite goes green, and every real backend has to invent the guard alone. In the
  `:kuilt-bolt` epic (#2240) two workers who never saw each other's code shipped the **identical**
  cross-segment defect, because `InMemoryBolt`'s segments are an in-process list that cannot lose an
  element — and the reference **carried that bug too**, so don't stop at "it can't reach the failure",
  ask whether it would even *detect* it. The remedy is copyable from `BoltConformanceSuite`: a
  **non-nullable** abstract fixture hook per unreachable failure, each KDoc'd with *why* non-nullable
  (an "I cannot reach this state" opt-out moves the vacuity one level up, where it is harder to see),
  and a property that asserts its own **precondition**, so a backend handing back a healthy fixture
  fails loudly instead of passing quietly. Where a state is unreachable for a *correct* reason — an
  in-memory bolt promises no durability, so it can never degrade — use a **two-armed sealed fixture**
  rather than a nullable hook, and state in KDoc what the arms cannot detect. Sweeping every suite in
  the repo for this is #2247.
- **A fixture's CONFIGURATION is a prescription too, and it drifts toward the setting where the
  property cannot fail.** Five instances in that one epic, and **twice the vacuous fixture was written
  by the very PR whose subject was fixture vacuity**: `segmentFrameBytes = 1L` (the one budget at which
  a segment has no pre-allocated zero tail, so the defect under test could not occur); 3 ops against a
  65,536-entry window (cannot distinguish "bounded" from "deferred by `N/M` rounds"); an async budget
  at which nothing ever rolls, so the rigged failure was never reached. Three habits catch it:
  enumerate the fixture's numeric knobs and ask what each one switches **off**; make every arm
  **assert its rig fired** — an unreached rig is green by absence, so count the rig's firings rather
  than inferring them from a side effect ("a roll happened" stays true when the bug under test is
  reintroduced); and read a red's **shape**, not just its presence, since #2244's mutation reddened
  one assertion of six and a reader scanning for "did it red" would have ticked it off. Where a suite
  already pairs subclasses over complementary configurations, **thread the budget through a new hook
  the way the existing hooks do** — hardcoding it collapses every subclass onto one configuration.
- **A documented fixed width is enforced in the wire type's `init { require(...) }`, not in the
  decoder** — see `.claude/rules/fabrics.md` (its exemplars `LogRecord`/`SpanRecord`/`MetricKey` live
  in `:kuilt-otel`).
- **After fixing anything, ask what the fix itself is now unpinned on.** The same defect recurs one
  level up, and on the `:kuilt-bolt` epic it landed *inside* the fix for the previous instance twice.
  Make it the explicit closing step of every fix and every review: name the property the fix now rests
  on, and whether anything reds when that property breaks. Carrying the question is what caught a fix
  whose obvious implementation would have re-vacuated the very property it repaired.
- **Then ask the converse: what does this fix now INVALIDATE?** A different question, and the one
  that is *not* answerable by reading the diff — the claims a change falsifies are usually in files
  it never touched, so nothing in review puts them in front of you. Three instances landed on
  2026-09-05 alone, one created and caught the same afternoon. The sharpest: #2634 made the seam
  **decorators** publish a payload budget without enforcing it, and several hundred lines away
  `Seam.kt` still said the over-budget obligation is *"one every in-tree seam that publishes one now
  meets"* — true while only fabric seams published a budget, false the moment the decorators did
  (#2644). The other two were **citations**, which are the cheap half of the same class: a comment
  naming `#N` asserts a world-state, so a CLOSED issue silently inverts the claim it backs (#2419
  citing closed #1539; #2634 citing closed #2069). A citation to an issue is fine as *provenance*
  for where a principle was established — it is a claim only when it says the work is outstanding.
  So the closing step is to grep for the **concept** you changed rather than the files you edited,
  and re-read every claim and open-issue citation that lands.
  The **citation** half has a backstop: `.github/workflows/citation-staleness.yml` runs
  `.github/scripts/stale-citations.sh` nightly and opens a tracking issue when a comment says work
  is outstanding under an issue that has since closed. It is deliberately **not** in `ci-required` —
  the verdict needs GitHub's issue state, which no offline Gradle task can resolve, and a stale
  citation is not a reason to block someone else's merge. It triggers only on the four verbs that
  take an issue as their grammatical object (`tracked by`, `blocked on`, `deferred to`,
  `stays open under`); the looser "openness word near a number" formulation was measured at ~57%
  precision on this tree, every false positive being `open` attached to a *seam* or a *gap*, so it
  is not the trigger. A deliberate provenance citation to a closed issue clears with a line-tight
  `ALLOW-staleCitation: <reason>`, reason mandatory. **It does not see the larger half** — the
  `Seam.kt` shape above, a claim falsified while its issue is still OPEN, and any outstanding-work
  claim phrased some other way. Grepping the concept is still the mechanism; this automates only
  the cheap half, and the script's header lists what it misses.
- Test methods: no `test` prefix (the `@Test` annotation suffices); multi-assert
  tests use `assertAll()`.
- **Coroutine test determinism:** types that own a `CoroutineScope` take an
  injectable dispatcher (production default), or inherit `currentCoroutineContext()`;
  tests inject a test dispatcher rather than letting a real production dispatcher run
  under `runTest` (the cause of a past Kotlin/Native flake). Use
  `StandardTestDispatcher(testScheduler)` (FIFO at each virtual instant) for any
  system with concurrent timers + messages — e.g. `RaftNode`'s election/heartbeat
  loops, which switched to it in #383; `UnconfinedTestDispatcher(testScheduler)` is
  fine only where eager-inline ordering doesn't matter. See
  `docs/testing-coroutine-determinism.md`.
  - **Multi-node / consensus tests run through the canonical simulation harness — never hand-roll
    one** — see `.claude/rules/consensus.md` (cited from heddle and warp tests too).
  - **A seeded generator must impose its own total order on any collection it walks.** The sibling
    of the per-node seeded election RNG rule in `.claude/rules/consensus.md`, and the half that is
    invisible when it breaks: `Random(seed)` is
    portable across targets, `HashSet`/`HashMap` iteration order is **not** — bucket layout differs
    between the JVM and Kotlin/Native, so the *same seed* walks a *different trajectory* on each
    target. Sort at the point the generator walks it (`state.store.entries.keys.sorted()` in
    `CausalDotMapConvergenceTest`, `chargersIn` in `EntitlementLedgerConservationTest`) — in the
    **test**, not in the production accessor, which has no reason to pay for it.
    `forbidHashOrderedSeededDraw` in the root build (wired into `check`) catches the greppable
    half — a `.random(`/`.shuffled(` whose receiver came, inline or via a local two lines up, from a
    `Map` view or a `HashSet` — with no baseline (there is nothing to grandfather) and an
    `// ALLOW-hashOrderedDraw: <reason>` escape hatch whose reason is mandatory. **Its green is
    evidence about explicit `Set`/`Map`-view draws and nothing else.** The hazard is not limited to
    an explicit `HashSet`: any draw or branch keyed on `Map.keys`, `Set` iteration or `groupBy`
    output over a hash-backed collection has it, and **that set is not greppable by container
    name** — `groupBy` returns a `LinkedHashMap`, so its non-determinism lives one hop away in its
    input, where no scan can see it. Taint also does not cross a helper or a function return, and
    `.first()`/`.last()`/`[i]` are deliberately not treated as draws (measured: including them took
    the population from 1 real site to 15, the other 14 benign). So the tell you still have to spot
    by eye is a `.random(`/`.first()`/`[i]` whose receiver came out of a `Set` or a `Map`'s entries
    rather than out of a `List` the test built.
    Two properties make this the nastiest failure shape in the repo. **It is invisible in the
    number** — nothing about `0 / 80` hints the walk is target-dependent — and **it inverts the
    usual asymmetry**: "green on JVM, red on native" normally means a native bug; here it means the
    JVM measurement was not measuring the thing at all. It also defeats the standard vacuity drill,
    since a control derived from the JVM observation can sit *inside* the breach the other target
    reaches. Measured on #2592: the honest arms of `EntitlementLedgerConservationTest`, which never
    reach the unordered draw, were byte-identical on JVM and `macosArm64` while the under-acked
    arms, which do, disagreed on every counter from one seed.
  - **No real-dispatcher defaults.** A factory/helper that owns a scope makes the
    `scope`/dispatcher a **required** parameter — never `= CoroutineScope(Dispatchers.Unconfined)`
    or similar. A default real dispatcher silently decouples the work from `runTest`'s
    virtual clock; a `backgroundScope` (lazy `StandardTestDispatcher`) silently breaks
    tests that assume eager delivery. Both bit us; required injection makes the caller choose.
  - **Production dispatchers are banned in test sources** (`Dispatchers.{Unconfined,Default,IO,Main}`,
    `GlobalScope`), enforced by `forbidProductionDispatcherInTests` in the root build (#1934). The
    rare deliberate real-threading harness (a true-parallelism stress test, a callback-thread
    regression test, a `runBlocking` benchmark) declares itself with a line-tight
    `// ALLOW-realDispatcher: <reason>` on its `import kotlinx.coroutines.Dispatchers`, and the
    reason is mandatory. **An `@Suppress("…")` is not a mechanism here** — those name detekt rules,
    and the repo has no detekt (#2540). Even when it did, `ForbiddenMethodCall` was configured
    nowhere and never fired (#1329, 21 such annotations swept by #1934), and
    `@file:Suppress("ForbiddenImport")` named a rule that only ever reached `jvmTest` and the two
    `androidUnitTest` source sets. The marker is the only mechanism.
  - **Thread-safety of scope-owning types — use real primitives, never single-thread confinement.**
    kuilt is a genuinely multi-threaded library: a scope-owning type (`Seam`/`Loom`/`Room` impl) MUST be
    correct under a **multi-threaded** dispatcher. Guard shared mutable state (`var`s, mutable collections)
    with **explicit, local primitives** — atomicfu `reentrantLock` (suspend calls kept *outside* the locked
    section) or `kotlinx.atomicfu` atomics, or genuinely thread-safe structures (`Channel`, `MutableStateFlow`).
    **Do NOT use `Dispatchers.X.limitedParallelism(1)` + `withContext` as a substitute for mutual exclusion.**
    Relying on single-threaded dispatch to serialize access to otherwise-unguarded state is a banned *retreat*:
    it conflates scheduling with locking, masks races under test dispatchers (everything is serial under
    `runTest`), and breaks the instant the type runs on a real multi-threaded scope. Correctness must be a
    local, explicit property of each field — never an emergent property of where coroutines happen to run.
    The review question: *"is this still correct if the dispatcher is multi-threaded?"* If no, it needs a
    lock/atomic. **Still legitimate** (proper primitives, not confinement crutches): a single dedicated writer
    coroutine draining a `Channel` for FIFO ordering; the single-collection `incoming` contract (ADR-034, one
    event loop per session); running coroutines on an injected dispatcher purely for *scheduling*. The line: a
    dispatcher may decide *where* work runs, but must never be the *only* thing preventing a data race.
    Exemplars: `Quilter`/`SeamRoom`/`CompositeSeam` (lock-guarded). `CompositeSeam`/`CompositeLoom`'s
    old `limitedParallelism(1)` confinement is gone — migrated to `reentrantLock` + `SeamStateGate`,
    and the #2752 audit found no use left in either file — so do not cite it as the shape to avoid;
    the dispatcher *defaults* in `:kuilt-tcp`/`:kuilt-websocket` are scheduling, which is permitted.
- **Exception discipline — never swallow cancellation.** Bare `runCatching` is banned in any
  `suspend`/coroutine context: it catches `CancellationException` and turns a structured-concurrency
  cancel into a normal `Result`, a silent bug. What replaces it turns on one question — **whose
  cancellation would this be, mine or the callee's?** Mine must propagate. But a callee can *mint*
  one and throw it at me while my job stays perfectly alive: `withTimeout` inside a
  consumer-authored `Seam.close`/`sendTo`/`Loom.weave` throws `TimeoutCancellationException` **to
  its caller** without cancelling that caller. Rethrowing *that* one is #1834, and it is maximally
  silent — the escaping throwable *is* a `CancellationException`, so my coroutine is **cancelled
  rather than failed**: no handler runs, no stack trace, and every obligation behind the guard is
  skipped.

  **`currentCoroutineContext().ensureActive()` is the discriminator.** It throws only when *this*
  job really is cancelled and falls through on a callee-minted one; type cannot tell the two apart,
  which is why `runCatchingCancellable { … }` (`:kuilt-core`) rethrows both. So the full form is
  `try { … } catch (_: Throwable) { currentCoroutineContext().ensureActive(); logger.debug { … } }`,
  and **unshielded, with anything the caller still owes following the guarded call, it is the only
  correct guard.** The trigger is *"does work follow"*, **not** *"is it a loop"*: #1834 first scoped
  itself to two multi-item loops and was wrong about three single-item closes.
  `MeshSeam.closeBestEffort` carries the full argument; `CompositeSeam.reconcile` and `SeamRoom`'s
  admit fan-out writer are the others. There are exactly two legitimate elisions of it:

  - **`runCatchingCancellable`, where a wrong rethrow costs nothing** — a best-effort call with no
    obligation behind it (`runCatchingCancellable { seam.broadcast(frame) }.onFailure { logger.debug { … } }`),
    or one on `sendTo`/`broadcast`/`weave`, which the contract forbids to mint at all — there the
    elision rests on the callee's obligation rather than on consequence. This stays the default for
    ordinary best-effort sends.
  - **A plain `catch` inside `withContext(NonCancellable)`** (#1803, #1824) — the degenerate case:
    my job cannot be cancelled there, so `ensureActive` is dead code and every reachable
    `CancellationException` is necessarily callee-minted. One guard **per** cleanup item; that bans
    `runCatchingCancellable` **and** the hand-written `if (e is CancellationException) throw e`,
    either of which aborts the very cleanup the shield exists to guarantee.
    `NwLoom.discardUnreturnedSeam` and `CompositeSeam.discardOrphanedPly` are the patterns.

  ```kotlin
  // Unshielded, work follows: `ensureActive` is LIVE — my own cancel ends the loop, a minted one doesn't.
  losers.forEach { conn ->
      try { conn.close() } catch (_: Throwable) { currentCoroutineContext().ensureActive() }
  }
  // Shielded: `ensureActive` could never fire, so this is the same guard with the dead branch elided.
  withContext(NonCancellable) {
      seams.forEach { seam ->
          try { seam.close() } catch (failure: Throwable) { logger.debug { "close failed: $failure" } }
      }
  }
  ```

  **A NARROW catch is not a safer one — `catch (e: IllegalStateException)` swallows cancellation
  too.** Every shape above is a *broad* catch, which is precisely why the eight sites #2535 found
  sat here unremarked: this one is specific, it names a plausible exception, and it looks nothing
  like the thing this section warns about. The receipt is one line —

  ```
  IllegalStateException.class.isAssignableFrom(java.util.concurrent.CancellationException.class) == true
  ```

  — so a `CancellationException` **is** an `IllegalStateException`, and an arm catching one catches
  both. In a test the cost lands on the *diagnosis* rather than the behaviour, which is what makes
  it invisible: an arm with an assertion in it throws an `AssertionError` **instead of** the
  `TimeoutCancellationException` the wedge harness watches for, so a hung test reports a failed
  assertion inside the arm and the dump that would have named the wedge is destroyed. Measured, on
  a real hang. Same remedy as everywhere else — `currentCoroutineContext().ensureActive()` at the
  top of the arm — unless nothing inside the `try` can suspend, in which case keep the arm and say
  so in a line-tight `// ALLOW-ise: <reason>` marker. The reason is not paperwork: it is a claim
  that stops being true the moment that body gains its first suspension point.

  If a cancellable bound (`withTimeout`/`withTimeoutOrNull`) intervenes *inside* the shield, its
  premise is false at that position — hoist the `try`/`catch` outside the bound rather than
  swallowing within it. **On most of this the prose is the enforcement.** Three `check`-wired root
  guards scan lexically, and all three are backstops rather than proofs. Two cover production
  `*Main` sources. `forbidRunCatchingCancellableUnderNonCancellable` looks for the
  `runCatchingCancellable` **token** inside a shield: it cannot see the hand-written rethrow, and
  sees neither form when reached through a helper called from the shield.
  `forbidCancellationRethrowAroundBound` (#2292) takes the one **unshielded** case where the
  ambiguity is decidable — a rethrow written *directly around a `withTimeout`*, where the
  cancellation reaching it can only be the bound's own — in both its `try`/`catch` and its
  `runCatchingCancellable` spellings, and clears the site if an earlier
  `catch (…: TimeoutCancellationException)` already handles the expiry by type. The third,
  `forbidCancellationSwallowingCatch` (#2598), covers the narrow-catch shape above across the WHOLE
  tree, production and test: it clears an arm carrying `ensureActive()`, an arm sitting behind an
  earlier `catch (…: CancellationException) { throw … }` on the same `try`, or an `// ALLOW-ise:`
  marker with a non-empty reason. It is the one of the three that is not production-only, and
  deliberately so — in a **test** a swallowed cancellation costs the *diagnosis* (the hang report is
  destroyed); in **production** it costs *behaviour* (the cancel is never observed and the coroutine
  carries on), which is the stronger case, not the weaker one. Everywhere else unshielded the two cancellations
  really are lexically ambiguous, and one helper hop defeats every one of the three.
  `ensureActive()` remains the only thing that decides it at runtime.

- **A long-lived pump is launched through `Flow.pumpIn` (`:kuilt-core`, public), never a bare
  `onEach { … }.launchIn(scope)`.** A pump has no restart and no backstop, so an escaping throw is
  permanent — and on Kotlin/Native it is **fatal**, because an unhandled coroutine exception reaches
  the runtime default and aborts the process (measured on #1788; a `SupervisorJob` is the mechanism,
  not the protection, and kuilt installs no `setUnhandledExceptionHook` anywhere). **A pump dies two
  ways and a hand-written `try` covers one of them.** `onEach { … }.launchIn(scope)` desugars to
  `scope.launch { flow.onEach { … }.collect() }`, so the `try` is *inside* the collector: it sees what
  the body throws and structurally cannot see a throw raised by the flow itself, which ends the flow
  and escapes the `launch`. That is why `pumpIn` is **one call owning both halves** rather than a
  guarded-launch helper plus a `.catch` — a helper doing only the first reads as "handled" at every
  call site while leaving process death open, which is worse than no helper because it stops anyone
  looking. `PumpFailure.ITEM`/`UPSTREAM` puts the second half in the signature.

  Two things this costs, stated rather than discovered later. **It is public and in `:kuilt-core`
  deliberately** — the sibling remedy `SeamStateGate` was correct and `internal`, and four fabrics
  outside the module then hand-rolled it, three of them writing the exact race its KDoc bans (#1803):
  an `internal` pump helper is a known-failed design. And **centralising the guard blinds the two
  lexical root guards** (`forbidRunCatchingCancellableUnderNonCancellable`,
  `forbidCancellationRethrowAroundBound`), both of which are already defeated by one helper hop — so
  the discipline inside `pumpIn` is now reviewed once, in one file, instead of scanned for. The rule
  that makes it unavoidable is `forbidBareLaunchIn` in the root build (#1803 Shape B): no bare
  `.launchIn(` in production `*Main/` source. Its population is **20 sites across 11 files**, measured
  by running it with its baseline emptied — #1803 says 26 in the body and 24 in the STATUS block, and
  both count the token where it appears in *prose*, including three times in `PumpIn.kt`'s own KDoc.
  Those 20 are a per-file **count ratchet**, i.e. migration debt that may only shrink; an
  `// ALLOW-bareLaunchIn: <reason>` marker is for the different case of a flow that genuinely
  *completes*, where there is no long-lived pump to lose. It cannot see a pump spelled as a bare
  `scope.launch { flow.collect { … } }`.

- **Keep the throwable on a log line. Drop it only where the failure is *routine* and the
  exception's type and message are the whole diagnosis.** The qualifying cases are narrow — an
  unreachable telemetry collector on a best-effort drain, an entry that was never meant to decode —
  and there the trace under it is the same framework frames every time
  (`WarpOtlpBridge.drain`, `HeddleControlPlane.applyEntry` are the two in-tree examples, #1596).
  Where the failure is unexpected, or the throwable came out of the **consumer's own** code, the
  trace *is* the diagnostic: keep it. Interpolate (`"… : ${r.exceptionOrNull()}"`) rather than
  attach when you do drop it — type and message survive, and it stays inside the lazy lambda.

  The cost has two parts, and only the first argues against a sweep. On Apple targets the
  **first** stack trace a process materializes pays a one-time symbolizer init that collapses under
  load (~65 ms idle, ~6 s saturated; measured on a debug `.kexe` on a dev Mac under synthetic
  saturation). Because that part is **one-time**, no single site can be "the expensive one" —
  trimming a handful removes none of it, and the lever is the consuming app's
  `sourceInfoType=libbacktrace` (flat under load, `file:line` preserved), documented in
  `docs/usage.md`. The second part is **per trace**, and it is not small: measured during #3532 in
  a `macosArm64` debug test binary, every rendered trace cost ~25 ms with `libbacktrace` and ~23 ms
  with `coresymbolication` on a 16-core dev Mac at load 8–22, and 50–70 ms on the 3-vCPU
  apple-nightly runner (448 refused commits: 12.2 s on the Mac, 23–31 s on the runner, 0.03 s
  without the throwable). `libbacktrace` does not remove it; a
  throwable-free `logger.warn { … }` never symbolizes at all. So a site that logs a throwable
  **per event** on a routine path pays that per event, and that site — not a sweep — is where
  dropping the trace is worth weighing. The rule above still decides it: `SpeculativeSequencer`'s
  `onCommit` logs a refusal from the consumer's own `apply` once per refused commit, and keeps the
  throwable because the trace is the consumer's diagnostic (#3537). A release build and a real
  device are unmeasured for both parts.

- **Debugging bugs a local suite can't see** (hardware/network/contention-only) follows the
  process rules in [`docs/debugging-process.md`](docs/debugging-process.md): don't `closes #N` a
  hardware-reproduced bug until validated against the reproducer (a `FakeSeam`-injected test proves
  the consumer's *reaction*, not the transport's *emission*); after one failed fix round, ship
  **evidence capture** (log identities+`state`, not sizes) before a second hypothesis; and a
  contract-impossible value is a **fork** — probe both the measurement bug and the contract-violation
  bug. Distilled from the #1466 post-mortem.

## Documentation

Two published surfaces plus a generated index, deployed to GitHub Pages by `.github/workflows/docs.yml` on every push to `main`:

- **Dokka API reference** (`https://tractat-us.github.io/kuilt/api/`) — generated by `./gradlew dokkaGenerate`. The root `build.gradle.kts` aggregates all modules into one site under `build/dokka/html/`. Per-module KDoc is in `<module>/module.md`; code examples on a declaration's KDoc use `@sample` tags pointing at functions in `<module>/src/commonSamples/kotlin/…` (e.g. `kuilt-core/src/commonSamples/`, `kuilt-crdt/src/commonSamples/`, and `kuilt-quilter/src/commonSamples/`). **A `module.md` cannot use `@sample`** — Dokka expands the tag only in KDoc and renders it as literal text in a module doc (#2206) — so a module doc inlines the sample's body under a `<!-- verbatim from … -->` citation instead (`kuilt-bolt/module.md` shows the shape).
- **Writerside guide** (`https://tractat-us.github.io/kuilt/guide/`) — source in `Writerside/` (instance id `kuilt`). CRDT zoo topics are one file per type: `Writerside/topics/crdt-<type>.md`. Each code block is a snippet copied verbatim from a specific test function, cited with an HTML comment `<!-- verbatim from <path>#<symbol> -->`.

**`llms.txt` is generated — never hand-edit it (#2770).** The root `llms.txt` is the index a
coding agent in a *consumer* repo reads to find these surfaces, and it exists twice on purpose,
because the tools that read it resolve it two different ways: from the repository's default branch
(hence the committed file) and from the published site (hence `site/llms.txt`, written by the docs
deploy). Both are written by `python3 .github/scripts/llms-txt.py`, whose own inputs are the
`##` headings of the cookbook index and of each `docs/agent-cookbook/<family>.md`,
`Writerside/kuilt.tree`, and the POM descriptions in
`moduleDescription()` — so adding a module, a guide topic or a cookbook family changes it, and the
edit is *running the script*. `--check` runs in the `doc-citations` CI job on every PR and fails
with the command to run, so a stale index cannot merge. It is deliberately **not** a Gradle task:
it reads four files, needs no toolchain, and runs before the JDK setup in that job. Its one
assumption the tree cannot settle — that the API site still holds a page per module at
`api/<module>/index.html` — is checked by `--verify-site` against the assembled site, in the deploy,
before the upload.

### Readability checks

Follow [kuilt's voice](docs/voice.md) across the repo: concrete stories, compact
prose, a little wit, and depth as the reader needs it. Keep the character when
simplifying; extra explanation must earn its space.

The README and Writerside guide use Vale 3.22.0. Run
`vale --no-global README.md Writerside/topics` after editing prose; the same gate
runs in the required `doc-citations` CI job. Entry pages target reading grade 7,
practical guides grade 11, and deeper topics grade 13. README and practical-guide
opening paragraphs have a separate grade-7 gate. See `docs/readability.md` for
the exact scope, sentence limits, baseline measurements, and local commands.

### Write top-down: accessible first, technical depth only deeper (REQUIRED)

Documentation must be **meaningful to a non-technical reader** — a student, a product manager,
someone who has never heard of CRDTs, Raft, or consensus — at the **top of every surface**:

- The guide landing page (`Writerside/topics/overview.md`), each section's intro topic, the
  README opening, and the **first paragraph of every page** must read in plain language. Lead with
  *what the thing does for a person* and a concrete example. Short sentences, everyday words.
- **Technical depth — algorithms, type names, wire formats, guarantees, edge cases — appears only
  as the reader digs deeper**: lower on the page, and in the deeper topics. A reader should be able
  to stop reading at any point and never have hit jargon they weren't first eased into.
- **Never open a top-level surface with jargon or a bare definition.** A term like *CRDT*,
  *quorum*, or *delta* may appear only after a plain-language framing, and only deeper in. When you
  must use one up top, define it in one short phrase, then use the plain name.
- **Section names are the plain ones: Network Fabric / Replicated Data / Consensus** — never expand
  to "Conflict-free Replicated Data Types" or "Consensus (Raft)" in guide headings or the TOC
  (`Writerside/kuilt.tree`). The expanded/technical forms belong in body prose, deeper down, once.
- This is a stylistic decision that is easy to lose: an AI- or contributor-authored docs rewrite
  tends to re-derive headings from the technical baseline. When you touch any doc, **re-read it
  top-to-bottom and confirm it still flows accessible → technical** before committing.

The test: could a curious non-engineer read the first screen and understand *what kuilt is for*?
If the first screen needs a CS background, the page is wrong — move the depth down.

### The descent: narrative shape for vision & design docs

Accessible-first (above) is the *rule*; this is the *shape* it takes in a longer narrative doc —
a design doc, an ADR's motivation, a vision page. Exemplar: [`docs/warp-vision.md`](docs/warp-vision.md).
When a doc has room to tell a story, walk the reader **down the mountain**, in this order:

1. **One idea, in plain language** — a single concrete "what if…" a non-engineer gets on the first
   screen.
2. **Recognition** — show the thing is mostly already built; point at the pieces that exist.
3. **The reduction** — let a terrifying list of machinery visibly *collapse* into a few lines of
   surface. The feeling to engineer is **relief**.
4. **The honest seam** — the one place the simplicity is *allowed* to leak, and *why* (the
   constraint, not a missing feature).
5. **The fantasy, last** — the most exciting/speculative capability is dessert, never the opener.

Two devices that carry it:

- **Name the role, reveal the primitive under it.** Every time a low-level type appears, lead with
  the domain term and reveal the kuilt primitive as the thin wrapper: "a `TaskScheduler` *is* the
  `BoundedCounter` equalizer," "a work-queue *is* an `ORSet`." The domain layer reads as
  *vocabulary, not machinery* — and the recognition lands on every mention, not once.
- **Diagrams are the visual spine of the walk**, not decoration. Author them as committed,
  dark-themed SVGs under `docs/images/<topic>/` (they render natively on GitHub and stay diff-able
  text); embed one per beat of the descent.

Why this is written down: an AI- or contributor-authored rewrite re-derives a doc from the
*technical* baseline — leading with type names, lattices, and consensus — and the walk is the first
thing lost. **The walk is the product as much as the API is.** When you touch a narrative doc,
re-read it top-to-bottom and confirm the descent still survives.

### Keeping docs in sync with code

**`@sample` functions are compiled as part of `commonTest`** (wired by the `kuilt.kmp-library` convention plugin — any `src/commonSamples/kotlin/` directory is added to `commonTest` source roots). A typo or API change that breaks a sample breaks the build. Treat sample functions as load-bearing.

**The `@sample` *link* is enforced too — `verifySampleLinks` (in the root `build.gradle.kts`, wired into `check`, and run in the `doc-citations` CI job so a docs-only `module.md` edit is covered) fails the build on a tag Dokka cannot resolve (#2259), and on **any** `@sample` in a `module.md`, which Dokka never expands there (#2206).** A tag resolves only when it **starts its KDoc line** (written mid-line Dokka does not parse it as a tag at all — no sample, no warning), is **fully qualified** (a bare name never resolves, even in the sample's own package), names a **function**, and lives in the **citing module's own** `src/commonSamples/kotlin`. That last one is the quiet trap: the convention plugin gives each module only its own samples root, so a tag naming a real sample in a *sibling* module compiles, reads correctly, and renders nothing.

When you change public API:
- Update the KDoc on the changed declaration.
- Update (or add) the matching `@sample` function in `src/commonSamples/kotlin/`.
- If the type has a `crdt-<type>.md` Writerside topic, update its inlined snippet so it still matches the source, and update the `<!-- verbatim from … -->` citation if the function was renamed.

When you rename or remove a test function that a Writerside snippet cites, update the `<!-- verbatim from … -->` comment and the inlined code block in the corresponding topic file.

**Citations are enforced — `verifyDocCitations` (in the root `build.gradle.kts`, wired into `check`, and run as its own `doc-citations` CI job so docs-only PRs are covered too) fails the build on a citation that has drifted from, or dangles off, the source it names (#1792).** Two markers, two strengths:

- `<!-- verbatim from <path>#<symbol> -->` — the block must still appear in the cited declaration character-for-character, modulo indentation. Accepted forms: the whole declaration (including its leading `@annotations`), its body with braces stripped, or a *contiguous* run of either (which is what lets one long test back several walkthrough blocks). A citation with no `#symbol` is matched against the whole file.
- `<!-- condensed from <path>#<symbol> -->` — the block is deliberately abridged or reworded; only the path and symbol have to resolve.

**A bare `// …` line marks an omission and keeps the block `verbatim` (#1825).** It is for the shape a contiguous run cannot express — most often a class shell with members left out:

```kotlin
class InMemoryLoomConformanceTest : SeamConformanceSuite() {
    private val loom = InMemoryLoom()
    override fun newLoomPair(): Pair<Loom, Loom> = loom to loom
    // …
}
```

The marker *adds* an assertion — "source was omitted here" — it does not relax one. Each part between markers must still be a contiguous, character-for-character run of the source; the parts must appear in **source order**, must not overlap, and every marker must elide **at least one real line** (so a marker between two adjacent lines is rejected, not waved through). A marker at the start or end of a block, or two in a row, is rejected too — it would assert an omission on one side and nothing on the other. Reach for it instead of `condensed from` whenever the only reason a block isn't verbatim is that you left the middle out.

**A block using the marker must name a `#symbol`.** Without one the block is matched against the whole file, and elision over a whole file would let it draw its parts from two unrelated declarations and present them as one flow — every line real, every line in order, and the block still misrepresenting the source. Naming the declaration bounds the match to it (and buys rename protection on that declaration for free).

So when a block stops being a literal quote — you dropped the source's own comments, trimmed an assertion message, reworded a line — **relabel it `condensed from` rather than leaving a `verbatim from` that lies.** A block that claims to be verbatim and isn't is worse than no citation, because a reader stops checking. Run `./gradlew verifyDocCitations` (about a second) after touching either side.

**Relabel only when the block *cannot* be a literal quote — otherwise re-copy it, or mark the gaps.** `condensed from` is the cheapest way past a red gate and it is a **one-way door**: that block is never content-checked again. Reach for it when the snippet is genuinely illustrative or reworded; not when re-copying is a two-line edit, and **not merely because you left the middle out** — a block that splices non-adjacent chunks, or abridges a class down to the members being discussed, stays `verbatim` with a `// …` at each gap. And relabelling never hides a *rename* — a `condensed` citation whose symbol disappears still fails.

## CI & merging

`.github/workflows/ci.yml` uses an aggregator pattern: a cheap `detect` job
classifies the change, the heavy `build` job (`./gradlew build`) runs only when
the change is **not** docs-only, and `ci-required` aggregates them into the one
required status check. **Docs-only PRs** (every changed file is `*.md` or under
`docs/`) **skip the build** — `ci-required` goes green without it — so the many
documentation PRs don't wait on a KMP build. Touch any non-doc file and the full
build runs.

`main` is branch-protected to require only `ci-required` (no required reviews,
no up-to-date-branch requirement, admins not enforced — matching the aggressive
pre-1.0 posture). Auto-merge is enabled and head branches are deleted on merge,
so the normal flow is: open PR → `gh pr merge <n> --auto --squash` → it lands as
soon as `ci-required` is green.

**Before starting work on an issue, check whether someone already is.** Several
Claude sessions run against this repo concurrently. Two independent sessions
implemented #1556 in parallel on 2026-07-19; the second finished after the first
had already merged and closed the issue, so the whole second implementation was
thrown away. Two cheap checks prevent it:

```bash
gh issue view <N> --json closedByPullRequestsReferences \
  --jq '.closedByPullRequestsReferences[]? | select(.state == "OPEN")'
gh pr list --search "<N> in:body" --state open --json number,title,headRefName
```

An open PR referencing the issue means it is claimed — coordinate or pick
something else. Then **claim it yourself the same way**: open a Draft PR with
`closes #N` before the bulk of the work, so a parallel session sees your claim
too. This matters most for a long-running dispatched worker, which can spend an
hour on work that landed elsewhere in minute five.

**A worktree with uncommitted changes is ACTIVE, not abandoned.** The same
incident began with a session deleting a sibling worktree it read as dead. Both
signals it relied on point the other way: uncommitted edits are the signature of
a session *mid-edit*, and "no PR yet" means work *not yet claimed*, not work
never shipped. Before removing any worktree or branch you did not create, check
`git worktree list` for a lock, look for recent commits, and prefer asking over
deleting. If you delete anyway, commit the uncommitted work first so it survives
as a recoverable object — commits outlive a deleted branch, a dirty working tree
does not.

## Versioning & publishing

The `major.minor` version line lives in `kuiltVersionLine` in `gradle.properties`;
the full version is `<line>.<patch>`. Group is `us.tractat.kuilt`. Two axes move
independently:

- **Snapshots → internal, automatic.** Every push to `main` publishes a Tigris
  snapshot at `${kuiltVersionLine}.0-dev.<run_number>` — the patch is `0` and the
  `-dev.<run_number>` suffix (the CI run number) advances on its own with no PR
  and sorts *below* real releases in semver/Maven order. These are the continuous
  internal builds consumers iterate against; nobody hand-edits them.
- **Releases → external, deliberate, PATCH by default.** A Maven Central release
  is a `v<x.y.z>` tag on the target commit (the tag drives the version). **Default
  to a PATCH bump** (`v0.7.0` → `v0.7.1`) — no `kuiltVersionLine` change needed. A
  **minor** bump (`kuiltVersionLine` `0.7` → `0.8`, a one-line PR before the tag) is
  reserved for a deliberate breaking-API release and is a human call, not a default.
  Pre-1.0 low-ceremony: patch is the normal external cadence.

So: don't pin a concrete `0.4.0`-style number in prose or examples (it dates the
moment a snapshot publishes) — describe the line, and link consumers to the
"latest release". `build.gradle.kts` sets the local default to
`${kuiltVersionLine}.0-dev`.

There are **two publish channels**, by trigger:

**Tigris snapshots — every push to `main`** (plus manual `workflow_dispatch`).
Continuous `${kuiltVersionLine}.0-dev.<run_number>` builds; no tag required. Flow:

1. Gradle stages publications into `build/staged-maven-repo/` via the
   `TigrisStaging` Maven repo (file:// URL).
2. `aws s3 sync build/staged-maven-repo/ s3://buildcache/maven/` uploads the
   whole tree to **Tigris** (Fly's S3-compatible storage) in one parallel
   pass.

Wall time is ~5 min total, ~12–20 s for the upload itself. Bypassing Gradle's
native `s3://` transport is deliberate: it silently sets a request header (ACL
or storage-class) Tigris rejects with HTTP 400. The stage-then-`aws s3 sync`
pattern sidesteps it entirely. Consumers reading from Tigris hit the same
Gradle s3:// transport for GETs, but GETs don't set those headers so the read
path works.

**Maven Central releases — on a `v<x.y.z>` tag** (a patch by default, or a minor
bump on a deliberate breaking-API release; or a manual dispatch with
`release_to_central=true`), **never** on a plain main push. The
`maven-central` job derives the version from the tag (`v<x.y.z>` → `<x.y.z>`),
publishes signed artifacts as a **PENDING** deployment to the Central Portal that
a human then releases by hand at central.sonatype.com. The README carries no
concrete version: its snippets say `<version>` and its Maven Central badge shows
the latest (#2321). This is the
consumer-facing channel — the README's `mavenCentral()` setup and version badge
resolve here.

GitHub Packages still hosts the historical 0.1.x and 0.3.x artifacts
(read-only — consumers can still resolve them from
`https://maven.pkg.github.com/tractat-us/kuilt` if needed). New versions go to
Tigris (snapshots) and Maven Central (tagged releases).

## Composite-build consumption

Consumers should depend on kuilt via published coordinates
(`us.tractat.kuilt:kuilt-*:<version>`). For zero-latency iteration when a
consumer is developed alongside kuilt, the standard pattern is a
**presence-gated `includeBuild`** in the consumer's `settings.gradle.kts`:

```kotlin
if (file("../kuilt").exists()) includeBuild("../kuilt")
```

Absent the side-by-side checkout (CI, ephemeral worktrees), the published
artifact resolves. The public API and Maven coordinates are the compatibility
surface — keep them stable across patch versions.

## References policy

When documenting kuilt (KDoc, README, design docs, commit messages, PR bodies,
this file), follow two rules:

- **Don't reference external projects / issues / PRs without explicit approval.**
  Citations to third-party trackers date quickly and mislead future readers —
  what's "the bug" today may be "the fix" tomorrow (see #24's history: it cited
  gradle/gradle#8950 as the *cause* of serial publishes when that issue is
  actually where the fix landed in 2019). If a citation is genuinely necessary,
  ask first.
- **Avoid references to other `tractat-us/*` repos where possible.** kuilt
  ships as a standalone library; cross-repo references leak organisational
  context that doesn't belong in this codebase and become dangling if those
  repos move or restructure. Describe kuilt's own behaviour and contracts in
  terms that stand alone. (Wire identifiers shared with consumers — service
  types, dylib names, cdecl symbols — are the unavoidable exception and stay.)
