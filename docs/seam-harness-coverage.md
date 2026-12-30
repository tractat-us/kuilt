# Which connections we actually test

kuilt moves data between devices over a handful of different connection types — a
Wi-Fi link between two phones in the same room, a WebSocket to a server, a browser
data channel. Internally each of those is a `Seam`, and each one promises to behave
the same way: deliver what you send, tell you who else is here, and say so cleanly
when it goes away.

We check those promises with a shared test suite. Every connection type is supposed
to be plugged into it. The trouble is that nothing used to tell us when one *wasn't* —
so a connection could quietly sit outside the suite for months, and the test report
would look perfectly healthy the whole time. That happened: two connection types
broke a brand-new promise while the coverage table read a clean 6/6.

This page is the fix. It is a list of **every** connection implementation in the
codebase, each one either pointed at the test harness that exercises it, or written
down as untested with a reason. A build check keeps the list complete: add a new
connection type without adding a line here and the build fails.

## What this page proves, and what it does not

It proves the list is **complete**. Nothing is missing from it, and nothing on it
points at a test or a file that has since been deleted or renamed.

It does **not** prove the mapping is right. Nothing verifies that the harness named
beside a seam really exercises that seam — a row could name the wrong harness and the
build would stay green. That mapping is a human claim, reviewed like any other prose,
which is why every row has to say *how* the harness reaches the seam: the written path
is the thing a reviewer can go and falsify.

The limit is not laziness. "Is seam X covered by some harness?" is not decidable from
the source. `SeamConformanceSuite` drives a seam **through a `Loom`** — a harness hands
the suite a `Loom`, the suite calls `host()`/`join()`, and which `Seam` implementation
comes out is a runtime fact of `weave`. Nothing in the text of
`InMemoryLoomConformanceTest` says the words `InMemorySeam`. A check that *claimed* to
detect real coverage would be exactly the kind of falsely reassuring artifact that
caused the original miss.

## Adding a row

One row per production `Seam` implementation, keyed by the file it is declared in and
its type name. The harness column is either one or more backticked
conformance suite subclass names, or the bare word `none`. A seam that a `Loom` weaves
takes a `SeamConformanceSuite` subclass. A seam that some class wraps around another by
itself takes a `SingleSeamConformanceSuite` subclass, which needs no `Loom`. The last column is
required either way, and must be a real sentence:

```markdown
| `MySeam` | `kuilt-thing/src/commonMain/kotlin/us/tractat/kuilt/thing/MySeam.kt` | `MyLoomConformanceTest` | `MyLoom.weave` returns it; the harness returns `loom to loom`. |
| `MySeam` | `kuilt-thing/src/commonMain/kotlin/us/tractat/kuilt/thing/MySeam.kt` | none | A per-peer view minted inside `MyNode`; no `Loom` produces it. |
```

Prefer binding a harness to writing an opt-out. Not every entry below marked `none` is
*untestable* — `FakeSeam` comes out of a real `Loom` and would take a subclass. It is simply
unbound, which is the finding this page exists to publish. `ControllableSeam` was in the same
position until #2441 bound it, and the binding immediately turned up a real defect (#2443, since
fixed), which is the argument for doing this rather than writing a reason.

## Registry

| Seam | Declared in | Harness | Why |
|------|-------------|---------|-----|
| `ChannelView` | `kuilt-core/src/commonMain/kotlin/us/tractat/kuilt/core/MuxBase.kt` | `MuxClientLoomConformanceTest`, `MuxServerLoomConformanceTest`, `MuxChannelSingleSeamConformanceTest`, `NamedMuxChannelSingleSeamConformanceTest` | Both ends of `MuxClientLoomPair`: each `LazyMuxLoom.weave` goes through `MuxClientLoom.weave`, which mints this view under a `ResumableChannel`. Also the joiner side of the hub harness, where `RoomHubLoomPair.clientLoom.weave` returns `NamedMux(base, scope).channel(name)`. **The position is the point** (#2372): the hub harness had it as the *joiner* only, and every core close obligation closes the *host*, so `close()` was never called on a channel view and then looked at — the view reported the base's `Woven` forever while this row read as covered. The last two put a `MuxSeam` or `NamedMux` channel straight over a link with a frame limit, so they reach its payload budget. |
| `CompositeSeam` | `kuilt-core/src/commonMain/kotlin/us/tractat/kuilt/core/composite/CompositeSeam.kt` | `CompositeConformanceTest` | `CompositeLoom.weave` returns it; the harness returns one `CompositeLoom` as both ends of the pair. |
| `InMemorySeam` | `kuilt-core/src/commonMain/kotlin/us/tractat/kuilt/core/InMemoryLoom.kt` | `InMemoryLoomConformanceTest` | `InMemoryLoom.newSeam` mints it and the harness returns `loom to loom`; also the joiner tier of `TieredSeamConformanceTest`, and the base under both ends of `MuxClientLoomConformanceTest`. It was the base of `GossipSeamConformanceTest` until #2605 swapped that harness onto `peerMesh`, so nothing in the gossip module constructs one any more. |
| `LinkSeam` | `kuilt-core/src/commonMain/kotlin/us/tractat/kuilt/core/fabric/LinkSeam.kt` | `IdentifiedConformanceTest`, `HandshakingConformanceTest`, `TcpConformance`, `TcpConformanceTest`, `TcpOnlyTheHostPacesConformanceTest`, `TcpOnlyTheJoinerPacesConformanceTest`, `GreetedLinkSeamConformance`, `BothEndsPacedConformanceTest`, `OnlyTheHostPacedConformanceTest`, `OnlyTheJoinerPacedConformanceTest`, `WebRTCConformance`, `WebRTCConformanceTest`, `OnlyTheHostPacedWebRTCConformanceTest`, `OnlyTheJoinerPacedWebRTCConformanceTest`, `RpcFabricConformance`, `RpcFabricConformanceTest`, `RpcFabricOnlyTheHostPacesConformanceTest`, `RpcFabricOnlyTheJoinerPacesConformanceTest` | `identified(...)` returns it directly, and `greeted(...)` and `handshaking(...)` return it over a greeted link, so every harness here lands on this one class. All but the first two offer `Paced`, at both ends or at one. Of those, the four for TCP go through `TcpLoom` over loopback, and the four for WebRTC go through `WebRTCPeerLinkFactory` over a fake of the browser, and the four called `Rpc…` through the example fabric of `docs/extending-fabrics.md`; it is also the seam `ObservedCapabilitySeam` wraps. |
| `Mesh` | `kuilt-core/src/commonMain/kotlin/us/tractat/kuilt/core/fabric/MeshSeam.kt` | `PeerMeshConformance`, `PeerMeshConformanceTest`, `PeerMeshFlushByReportConformanceTest`, `GossipSeamConformanceTest`, `HubSpokeConformance`, `KtorMeshClientLoomConformanceTest`, `KtorHubLinkLoomConformanceTest` | The interface `peerMesh(...)` returns and `MeshSeam` implements; `PeerMeshLoom.weave` calls `peerMesh(...)`, and since #2605 so does the gossip harness's `GossipLoom.weave` — one per end of a `connectionPair`, wrapped in a `GossipSeam`. |
| `MeshSeam` | `kuilt-core/src/commonMain/kotlin/us/tractat/kuilt/core/fabric/MeshSeam.kt` | `PeerMeshConformance`, `PeerMeshConformanceTest`, `PeerMeshFlushByReportConformanceTest`, `GossipSeamConformanceTest`, `HubSpokeConformance`, `KtorMeshClientLoomConformanceTest`, `KtorHubLinkLoomConformanceTest` | `buildMesh` mints it behind `peerMesh(...)`, which the harness's `PeerMeshLoom.weave` calls — and, since #2605, `GossipLoom.weave`, so it is the base whose roster the gossip harness's joiner obligation now reads through. It is also the client base under `MuxServerLoomConformanceTest`'s channel view. The two WebSocket harnesses get it from the two looms that dial a hub, over loopback, against a `peerMesh` on the link that a `KtorConnectionSource` accepts. |
| `ResumableChannel` | `kuilt-core/src/commonMain/kotlin/us/tractat/kuilt/core/MuxClientLoom.kt` | `MuxClientLoomConformanceTest` | Minted only by `MuxClientLoom.weave`; `MuxClientLoomPair` returns two such looms over one shared `InMemoryLoom` base, so this handle is both ends of the pair. The harness was written for #2441 and left unlanded because it **red on the core** — `close()` delegates to a `NamedMux` channel view whose `state` kept reporting the live base's `Woven`, failing `closeDrivesStateTornNormal`, and nothing may excuse a core obligation. #2372 fixed the view; re-running the harness against the pre-fix `MuxBase` still reds 5 of its 31 rows, all naming the same `actual Woven`. |
| `RoomHubSeam` | `kuilt-core/src/commonMain/kotlin/us/tractat/kuilt/core/RoomHubSeam.kt` | `MuxServerLoomConformanceTest` | `MuxServerLoom.weave(Rendezvous.New)` resolves through `roomFor` to this hub, and the harness's `serverLoom` delegates there. Bound in #1937 — it is one of the two seams #1871 was filed about. |
| `TieredSeam` | `kuilt-core/src/commonMain/kotlin/us/tractat/kuilt/core/TieredSeam.kt` | `TieredSeamConformanceTest` | `tieredSeam(...)` returns it and `TieredLoomPair.hostLoom.weave` calls that over two `InMemoryLoom` tiers. Bound in #1937 — the other seam #1871 was filed about. |
| `ManagedSeam` | `kuilt-cluster/src/commonMain/kotlin/us/tractat/kuilt/cluster/ManagedSeam.kt` | `ManagedSeamSingleSeamConformanceTest` | `wrap` swaps the seam underneath in as the first backing seam. It declares that it never tears and drops what is refused. `ManagedSeamRosterTest` covers later swaps. |
| `PeerlessSeam` | `kuilt-cluster/src/jvmAndAndroidMain/kotlin/us/tractat/kuilt/cluster/ServerCluster.kt` | none | A file-private no-peer placeholder `localOverlay` builds for the single-server overlay. `close()` is a literal no-op, `state` a constant `Woven`, and `incoming` never completes — three suite obligations it would fail, none of them reachable because nothing weaves it. |
| `DelayedWovenSeam` | `kuilt-conformance/src/commonMain/kotlin/us/tractat/kuilt/conformance/DelayedWovenLoom.kt` | none | The one entry where `none` understates things: `SeamConformanceSuite.sendWhileWeavingDoesNotThrow` builds a `DelayedWovenLoom` inline, so every harness drives this seam through that one obligation. No harness returns it from `newLoomPair`, so the rest of the suite never touches it. Its close-once guard is pinned separately by the real-threaded `DelayedWovenSeamCloseOnceConcurrencyTest` (#2328), which is not a `newLoomPair` binding and so cannot appear in the harness column. |
| `RecordingSeam` | `kuilt-conformance/src/commonMain/kotlin/us/tractat/kuilt/conformance/RecordingLoom.kt` | `RecordingLoomConformanceTest` | `RecordingLoom.weave` wraps each seam its inner loom weaves; the harness returns one `RecordingLoom` over an `InMemoryLoom` as both ends. |
| `GamePerPeerSeam` | `kuilt-game/src/commonMain/kotlin/us/tractat/kuilt/game/GameNode.kt` | none | A sender-filtered view `VoterLivenessMonitor` mints per monitored voter over a shared heartbeat seam. A liveness-detector adapter, not something a `Loom` weaves. It is a copy of the `:kuilt-gossip` view, which has a harness, and should become the same class. |
| `GossipSeam` | `kuilt-gossip/src/commonMain/kotlin/us/tractat/kuilt/gossip/GossipSeam.kt` | `GossipSeamConformanceTest` | The harness returns two `GossipLoom`s, one per end of a single `connectionPair`; each `weave` builds a `peerMesh` over its own end and wraps it in a started `GossipSeam`. It used to return one loom over one `InMemoryLoom` twice — swapped in #2605 so each role owns its roster and the suite's joiner obligation can actually fail here (`joinerRosterOrigin` is now `TheJoinPath`). |
| `PerPeerSeam` | `kuilt-gossip/src/commonMain/kotlin/us/tractat/kuilt/gossip/GossipView.kt` | `GossipPerPeerSeamSingleSeamConformanceTest` | `wrap` builds the view over the seam underneath and a shared flow of its frames, as `GossipView.startDetector` does. It declares that `close` ends nothing. |
| `PerPeerLivenessSeam` | `kuilt-heddle/src/commonMain/kotlin/us/tractat/kuilt/heddle/HeddleBootstrap.kt` | none | A filtered per-peer detector link `HeddleNode` builds over its own seam. No `Loom` produces it. It is a copy of the `:kuilt-gossip` view, which has a harness, and should become the same class. |
| `NearbySeam` | `kuilt-nearby/src/commonMain/kotlin/us/tractat/kuilt/nearby/NearbySeam.kt` | `NearbyConformanceTest` | `NearbyLoom` builds it on both the host and the join path, and the harness returns one `NearbyLoom` over a fake API as both ends. |
| `NwSeam` | `kuilt-nw/src/commonMain/kotlin/us/tractat/kuilt/nw/NwSeam.kt` | `NwConformanceTest`, `NwLoopbackConformanceTest`, `NwBridgeLoopbackConformanceTest`, `SocketNwConformanceTest` | `NwLoom.weave` constructs it; all four harnesses return `NwLoom` pairs — over the in-memory fake, over a real Apple loopback link, over the macOS JVM bridge, and over ordinary TLS-PSK sockets on the JVM and Android respectively. |
| `TokenGatedSeam` | `kuilt-otel-tap/src/commonMain/kotlin/us/tractat/kuilt/otel/tap/admit/TokenGatedSeam.kt` | `TokenVerifierSingleSeamConformanceTest`, `TokenProverSingleSeamConformanceTest` | `wrapBoth` puts the verifier on one end and the prover on the other, once each way round. The verifier declares that it drops a send to a peer it has not admitted. |
| `MeteredSeam` | `kuilt-scale/src/main/kotlin/us/tractat/kuilt/scale/MeteredSeam.kt` | none | A counting decorator the scale-benchmark mesh builders apply. `:kuilt-scale` is an unpublished JVM bench harness with no conformance subclass of its own. |
| `PrincipalSeam` | `kuilt-session/src/commonMain/kotlin/us/tractat/kuilt/session/Principal.kt` | `PrincipalSeamSingleSeamConformanceTest` | `wrap` calls `withPrincipal` with a principal. The WebSocket harness has none to give, so it never reaches this class. |
| `RoomChannelSeam` | `kuilt-session/src/commonMain/kotlin/us/tractat/kuilt/session/RoomChannel.kt` | `RoomChannelSingleSeamConformance`, `RoomHostChannelSingleSeamConformanceTest`, `RoomJoinerChannelSingleSeamConformanceTest` | `wrapBoth` has a room on each end adopt the seam underneath, and takes the same channel from both. It declares that `close` ends nothing, and that a payload just over the published limit is still carried when it goes direct. |
| `PerPeerSeam` | `kuilt-session/src/commonMain/kotlin/us/tractat/kuilt/session/SeamRoom.kt` | `SessionPerPeerSeamSingleSeamConformanceTest` | `wrap` builds the view over the seam underneath and a shared flow of its frames, as `SeamRoom` does for each member. It declares that `close` ends nothing. |
| `FakeChannelSeam` | `kuilt-session-test/src/commonMain/kotlin/us/tractat/kuilt/session/test/FakeRoom.kt` | none | The channel view of the `FakeRoom` test double. A `Room`-level fake, driven by room-level tests, never by a `Loom`. |
| `ControllableSeam` | `kuilt-test/src/commonMain/kotlin/us/tractat/kuilt/test/ControllableLoom.kt` | `ControllableLoomConformanceTest` | `ControllableLoom.weave` mints it and the harness returns `loom to loom` (one shared in-process mesh, as with `InMemoryLoom`). Bound in #2441; the binding found #2443 — a torn seam still named every remaining remote and had dropped its own `selfId` — fixed with the same `LatchingStateFlow` that closed the identical defect on `InMemoryLoom` in #1849. |
| `FakeSeam` | `kuilt-test/src/commonMain/kotlin/us/tractat/kuilt/test/FakeSeam.kt` | none | The general-purpose test double, produced by `FakeLoom` and constructed directly in dozens of unit tests. No harness returns a `FakeLoom`, so the fake every other test leans on is itself unverified against the contract it imitates — it was fixed for a real violation of that contract in #1854. |
| `FaultySeam` | `kuilt-test/src/commonMain/kotlin/us/tractat/kuilt/test/FaultySeam.kt` | `FaultySeamSingleSeamConformanceTest` | `wrap` builds it with no fault set. What the faults do is in `FaultySeamTest`. |
| `FlakyLifecycleSeam` | `kuilt-test/src/commonMain/kotlin/us/tractat/kuilt/test/FlakyLifecycleSeam.kt` | `FlakyLifecycleSeamSingleSeamConformanceTest` | `wrap` builds it before any fault. It declares that a tear underneath is not passed on, because a test drives its state by hand. |
| `PerPeerSeam` | `kuilt-warp/src/commonMain/kotlin/us/tractat/kuilt/warp/WarpNode.kt` | none | A sender-filtered adapter `WarpNode` mints per peer for its heartbeat detector, over the node's own seam. Not a `Loom` product. It is a copy of the `:kuilt-gossip` view, which has a harness, and should become the same class. |
| `RawIncomingProxy` | `kuilt-warp/src/commonMain/kotlin/us/tractat/kuilt/warp/WarpNode.kt` | none | An internal proxy `WarpNode` wraps its seam in before muxing, so the raw frame flow stays observable. Constructed once during node setup. It could take a `SingleSeamConformanceSuite` subclass, but `:kuilt-warp` does not depend on that module; `RawIncomingProxyBudgetTest` checks its payload limit. |
| `ObservedCapabilitySeam` | `kuilt-websocket/src/commonMain/kotlin/us/tractat/kuilt/websocket/WebSocketSeam.kt` | `WebSocketConformance`, `WebSocketConformanceTest`, `CioClientWebSocketConformanceTest`, `WebSocketOnlyTheHostPacesConformanceTest`, `WebSocketOnlyTheJoinerPacesConformanceTest`, `MDNSConformanceTest` | `WebSocketSeam(...)` returns this wrapper around `greeted(...)`, built by both `KtorServerLoom` and `KtorClientLoom`; the mDNS harness reaches the same class because its peer-link factory delegates to those two looms. |

## What the build check enforces

`verifySeamHarnessCoverage` in the root `build.gradle.kts`, wired into `check` and run
in the `doc-citations` CI job so that editing this file alone is still covered. It:

- scans production source (`src/*Main/`, `src/main/`, plus `spike/src`) for every type
  whose supertype list reaches `Seam`, directly or through an intermediate;
- fails when one of them has no row here, naming the file, the line and the type;
- fails when a row names a seam that is no longer in the tree, or a harness that is no
  longer a `SeamConformanceSuite` subclass;
- fails when a `SeamConformanceSuite` subclass is cited by no row at all — every named
  subclass weaves *something*, so one attributed nowhere means the mapping has drifted;
- fails when a row's last column is too short to be a reason;
- fails on an anonymous `object : Seam` in production source, which could carry no row.

Two things it cannot see, stated so nobody mistakes a green for more than it is. It does
not check that a named harness really weaves the seam beside it — see the section at the
top. And it matches type names *lexically*, with no import or `typealias` resolution, so
a seam that reached `Seam` through an `import ... as` alias would be missed; nothing in
the tree does that today, and closing it properly needs a compiler front end rather than
a source scan.
