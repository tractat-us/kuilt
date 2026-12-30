# Module kuilt-nw

Lets nearby iPhones and Macs talk to each other directly — no server, and no
shared Wi-Fi network needed. Put a few devices in the same room and they find
each other and start exchanging messages on their own.

Under the hood it is a full-mesh `Loom`/`Seam` fabric built on Apple's
Network.framework: every peer advertises, browses, and dials, so each pair forms
a direct point-to-point link and the redundant double-dial is deduplicated into
one connection. It replaces Multipeer Connectivity, which on iOS 26 drops most
sessions before they finish connecting when there is no shared Wi-Fi. The radio
is not to blame: AirDrop works between the same phones in the same state. This
fabric uses that same radio, so it avoids Multipeer's bug, but a fault in the
radio itself would stop it too.

## Starting a session

One device hosts, the others join. Everyone shares a short **code** ahead of
time — through a QR image, a spoken word, a chat message, anything outside this
fabric. That code is the session's password.

```kotlin
// Host device:
val seam = nwHost(Pattern(sessionName = "kitchen-game", roomKey = code), "_kuilt._tcp")

// Joining device (given the same code out of band):
val seam = nwJoin(NwTag("kitchen-game", peerKey = myId, roomKey = code), "_kuilt._tcp")
```

Both calls return a `Seam` that is already connected to the other peers, ready
to exchange frames.

## Seeing who is nearby first

An app can list the devices around it before anyone hosts or joins.
`appleNwDiscoverySource(serviceType)` only browses: it does not advertise, does
not connect, and needs no room code. It can run beside a live session.

<!-- verbatim from kuilt-nw/src/commonSamples/kotlin/us/tractat/kuilt/nw/samples/NwLoomSamples.kt#whoIsNearby -->
```kotlin
val nearby = discoveryRoster(listOf(appleNwDiscoverySource("_kuilt._tcp")), scope)
// A device that is advertising sees itself, so leave it out of its own list.
return nearby.map { peers -> peers.filter { it.peerKey != selfId.value } }
```

The list is for display. Choose a host from `Seam.peers`, never from here. It
exists on the Apple targets only: the desktop bridge does not yet report a device
that has gone away. `:kuilt-nw-sockets` gives the same list on a Windows or Linux desktop, with
`desktopNwDiscoverySource`, and on Android, with `androidNwDiscoverySource`. An empty list can also mean that the person refused the iOS
Local Network prompt, which browsing can raise.

## One session per loom

A device has one connection to the radio, and that connection carries one
conversation. So an `NwLoom` holds one live seam at a time, and what a second
weave gets depends on what it asks for:

- **The same rendezvous while the seam is live** gets that seam back, once it has
  a peer. This is how a joiner built with `SeamRoomFactory.join` keeps its seat
  when its host link drops: the seam re-forms by itself, and the room resumes on it.
- **A different rendezvous while the seam is live** gets an `IllegalStateException`
  at once. Sharing the seam would merge two sessions without telling either. Close
  it first.
- **After the seam is closed**, a weave starts fresh, once the old seam has let go
  of the radio.

To start another session from a room, wait for `leave` to return. Do not react to
`MembershipEvent.HostLost`: a room emits it before its `leave` closes the seam, so
in that window the seam is still live.

## Security — the code encrypts the link

The code you share is never sent over the air. It is run through HKDF to derive
a TLS pre-shared key, and every link is a TLS PSK connection. So the code is
a **bearer secret**: anyone who has it can join and read the session's traffic,
and anyone who doesn't cannot connect at all. It is therefore *required* —
`nwHost`/`nwJoin` throw if `roomKey` is null rather than quietly opening an
unencrypted session — and it doubles as the session boundary: two groups using
the same Bonjour service type but different codes derive different keys, so their
meshes can never merge.

This fabric says `encrypted` in its `TransportCapability`, proven by the
Apple nightly lane's loopback TLS-PSK conformance run (a scheduled macOS build —
out of band, **not** the per-PR `ci-required` check, which is Linux-only and
cannot execute the Apple test binaries). Use a **high-entropy** code (≥128-bit
random, carried via QR/link) where you can: a short human-typed code is guessable
offline from a single captured handshake — a proper fix (a PAKE) is future work.

## When the app computes on every core

A seam runs on the dispatcher from which you call `host` or `join`. If that is `Dispatchers.Default`, it keeps its links alive then,
as long as the app's work suspends or yields now and then.
A dispatcher of your own gets no such help, and neither does a view such as `Dispatchers.Default.limitedParallelism(n)`.
Check that `delay(100)` on it resumes within 1.1 s under your heaviest load. Otherwise the others may let this device go.

## Consuming apps must declare (iOS/macOS)

Network.framework's local-network and Bonjour access is gated by Info.plist keys
the host app supplies:

- `NSLocalNetworkUsageDescription` — a human-readable reason string (shown in the
  iOS Local Network permission prompt).
- `NSBonjourServices` — an array listing every service type you advertise/browse,
  e.g. `<string>_kuilt._tcp</string>`.

Without these the OS silently blocks discovery.

## Running it from a macOS desktop JVM

A Mac app on the JVM can join the same rooms as an iPhone. `appleNwLoom(serviceType, roomKey)` exists
on the JVM too, with the same parameters, so a desktop build and a phone build wire the fabric with the
same line and run the same host election over it:

<!-- verbatim from kuilt-nw/src/commonSamples/kotlin/us/tractat/kuilt/nw/samples/NwLoomSamples.kt#electOneLobbyOnDesktopAndPhone -->
```kotlin
val loom = appleNwLoom("_kuilt._tcp", roomCode)
if (loom.availability() is FabricAvailability.Unavailable) return null
return roomFactoryOver(loom).electLobby(Pattern("quick-play", roomKey = roomCode), priority = 0)
```

On the JVM the loom drives a bundled `libkuilt.dylib` (the module's own `macosArm64` shared library)
over JNA, and the dylib runs the same Network.framework code the phone does. The key derivation (HKDF)
runs JVM-side; only the derived key bytes cross into the native library. The loom advertises its
`selfId` as its Bonjour name, and the dylib publishes that name as the TXT id, so a phone browsing for
the desktop sees one id. `nwHost`/`nwJoin` are the one-shot forms, one line over the loom.

This is **macOS-arm64 only**. On any other JVM (Linux, Windows, Intel Macs) the dylib does not load.
`appleNwLoom` still returns a loom, whose `availability()` reports `Unavailable` with the reason, and a
weave on it throws `IllegalStateException` before anything listens, as `nwHost`/`nwJoin` do. Check the
availability, and offer `desktopNwLoom` from `:kuilt-nw-sockets` there instead: it joins the same mesh
over plain sockets.

Close the loom when the app is done with it. `NwLoom.close()` releases the dylib's native runtime at
once, or, if a call into the dylib is still running, as soon as that call returns. Close the room or the
seam first, because a seam left open loses its links when the runtime goes. A closed loom reports
`Unavailable` and refuses to weave, and a weave still waiting for its first peer fails at once. A loom you drop without closing is
released later, once the garbage collector finds it. `close()` releases only what the factory opened, so
a loom built over an `NwApi` of your own never closes that binding.

On JDK 24 or later, the JVM prints a warning when the bridge first loads: *"A restricted method in
java.lang.System has been called"*, naming JNA as the caller. Today it is only a warning, and the
bridge loads anyway. A future JDK may refuse to load the library instead. So launch your app with
`--enable-native-access=ALL-UNNAMED` — or, if JNA sits on the module path rather than the class path,
name its module: `--enable-native-access=com.sun.jna`.

## When two devices see each other but never connect

Both phones are in the lobby, the signal is strong, and no session ever forms. Nothing crashes and
nothing is logged as an error, because from each device's point of view it is simply still trying.

**Start with `nw.loom.formation-stuck`.** A device that can see somebody and has not connected writes
one `WARN` line carrying its whole formation state. The line says what the device is advertising and
what the OS renamed that to, which endpoints it has stopped dialling and *why* each one settled, and
which it is still dialling and how hard. It lists every connection with the endpoint it was dialled on
and who answered, every link of the mesh, and the network path. It fires halfway to the weave timeout, again on the timeout itself, and thereafter on
a geometric schedule capped at five minutes for as long as the seam stays unwoven — so a device wedged
for an hour writes about a dozen of them, and an idle device with nobody around writes none at all.
That last part is the point: without it a wedged device and an idle one produce identical logs.

```text
nw.loom.formation-stuck reason=weave-timeout after=4s self=alice serviceType=_kuilt._tcp
  advertised=alice→alice renamed=false state=Weaving peers=[alice] refused=[] visible=[bob(name=bob resolved=false)]
  settled=[] redialers=[bob(name=bob backoff=4000ms attempts=4 parked=false)] deferrals=[]
  name-owners=[alice→alice] connections=[nw-1(dialled=bob answer=OPENING state=Viable)] links=[]
  roles=[Data, Discovery] availability=Unknown path=unknown listener=Ready
```

(It is one line on the wire; wrapped here to fit.) Read it as: *we can see `bob` and have dialled it
four times; nothing has settled, so no redialer is starved; a connection opened, and nobody has answered on it.* A
`settled=[bob(self)]` on an endpoint that is really another device would be the #2416 failure, and a
`parked=true` redialer next to it says which peer that has starved.

`NwLoom.dumpFormationState()` returns the same body on demand — useful from a consumer's "still
connecting…" timeout or a crash reporter.

Then pull the log off **both** devices and read these lines, in this order. Every one of them is `INFO` or
above, so they survive a normal on-device capture — but only if the app's logging backend is left at
`INFO`; a backend pinned to `WARN` drops most of the trail. Note that the fabric identifies peers by
the `PeerId` in the Bonjour TXT record while it *dials* a Bonjour **name**, and mDNS re-resolves that
name at connect time — so "who we meant to reach" and "who answered" are separate facts, and the log
prints both.

| Line | What it settles |
|---|---|
| `nw.loom.name-collision` | Two devices are advertising the same Bonjour name — possibly including this one, possibly two others. This is the root condition of #2416: every dial to that name is a coin flip. If it appears, stop here; the rest is consequence. Per-peer instance names ([ADR-005](../docs/adr-005-per-peer-bonjour-instance-name.md)) *remove* the collision rather than reporting it, so on a fully-upgraded fleet this line should never appear; seeing it means some peer is still advertising a shared name. |
| `nw.api.browse-result` | What discovery actually saw: the advertised `name`, the TXT id (`txt=ABSENT` means identity has not resolved yet), and the id the endpoint was keyed under. |
| `nw.loom.self-skip` / `nw.loom.discovered` / `nw.loom.identity-deferred` | The verdict per sighting — filtered as self, armed for a dial, or held back until identity resolves. |
| `nw.api.retain-start` | The dial itself: which connection id (`nw-N`) was minted **for which endpoint**. This is the join key between a dial and every later line about that connection. |
| `nw.seam.link` | What became of each connection, by its `nw-N`: `Live`, or one that lost to another (`Duplicate`), from before the peer was last let go (`Stale`), refused after a stall and for how long (`Refused`), or this very device (`Itself`). |
| `nw.seam.link-not-opened` | The connection was there, and no link came of it. The far end said nothing for 10 s, or its first frame was not one that this build reads. A kuilt from before `:kuilt-nw` moved onto the shared mesh shows up here, as a **warning**: update that device. |
| `nw.seam.self-connection` | The dial led back to this device. The endpoint stays to be dialled if its id is another peer's. |
| `nw.seam.dialled-mismatch` | The dialled endpoint has one peer's id, and another peer answered. The dial goes by a Bonjour name, and that name led to another device (#2416). The endpoint is dialled again as soon as that device has been seen under its own id. |
| `nw.seam.closed` / `nw.seam.link-lost` / `nw.seam.link-cut` | How a link ended: the connection was closed, the mesh gave the link up, or the far end sent what it must not. |
| `nw.seam.stalled` / `nw.seam.frames-lost` | A peer was let go because it had stopped reading, and what was sent to it and may not have arrived. |
| `nw.loom.redial-parked` | This endpoint's dials have stopped. Its `settled=` lists the endpoints that need no dial. The formation-stuck dump says why each is settled, so the two say which peer is starved. A `redial-parked` with no matching `redial-resumed` is a peer that will never be dialled again for the seam's lifetime. |
| `nw.loom.redial-ceiling` | The opposite failure: this endpoint is being dialled *forever* and never connecting. One line per campaign, carrying the attempt count at which the back-off hit its ceiling. Its absence alongside a live redialer means the campaign is still ramping, not stuck. |
| `nw.api.advertised-name` | What this device is **actually** called on the network. `renamed=true` means mDNS resolved an instance-name collision by renaming *us*, so a peer dialling the name it discovered earlier now reaches somebody else. The `at=` field is a monotonic in-process stamp, so it orders against the dial even when two records share a write time. |

`nw.loom.weave-timeout` is the *symptom*, not the diagnosis — by the time it fires the decisive
evidence is already minutes earlier in the trail above, which is why the timeout path also emits a
`nw.loom.formation-stuck` dump before it throws.

Two related notes. If you are extracting these logs with `:kuilt-otel-tap`, host the tap on a
**different** fabric from the one you are debugging (`installLogTapJoining` over a WebSocket loom,
say) — tapping a broken fabric over itself cannot work. And a capture only contains what the app's
logging backend admitted: turn the level down *before* reproducing, not after. Both, and the rest of
the capture procedure, are in [`docs/log-capture-and-extraction.md`](../docs/log-capture-and-extraction.md).

---

**Source-set wiring note (maintainers).** This module hand-wires the
`appleMain`/`macosMain` (and `appleTest`) source-set intermediates manually —
required up front so the first real Apple-only
source added later doesn't trip the Dokka "no source module for appleMain"
gotcha that hits modules relying on the default hierarchy template's auto-wiring.

**What CI proves — and what it doesn't (maintainers).** `NwLoopbackConformanceTest`
runs the full `SeamConformanceSuite` against the real `RealNwApi` over a
`127.0.0.1` link with **TLS-PSK enabled**. It runs on the **scheduled Apple
nightly lane** (`apple-nightly.yml`, a macOS runner) — *not* the per-PR
`ci-required` check, which is Linux-only and skips the Apple test executions. So
a regression here surfaces out of band, not as a blocked PR. That run covers the
whole connection surface: the `sec_protocol_options` PSK handshake, send/receive,
framing, cancel/close plumbing, and the strong-ref registry (whose drain-to-empty
is separately asserted by `NwConnectionDrainTest`). It deliberately does **not**
cover — and nothing below real hardware does — `NWBrowser`/Bonjour discovery,
`includePeerToPeer`, AWDL routing, TLS over a real peer-to-peer path, the
Local-Network-Privacy denial path, or IPv6-required behaviour. Those are proven
only by the Phase-0 on-device spike and the hardware-validation pass.

Two opt-in tests do use real Bonjour, on one Mac. `NwDiscoverySourceRealnetTest`
lists a peer and sees it leave, and `NwBridgeBonjourTest` joins two desktop looms.
Both run only with `-Pnw.realnet.tests=true`, and never in CI.

**The JVM bridge — coverage layers (maintainers).** The macOS-desktop JVM path
(`BridgeNwApi` over JNA → `libkuilt.dylib` → `RealNwApi`) is proven in three
layers, none of which alone is enough: (1) `BridgeNwApiTest` runs on **every**
runner including Linux `ci-required`, over an in-JVM `FakeNwNativeLib` — it covers
the JVM-side wiring (callback → staging-channel → `SharedFlow` FIFO, result-code
mapping, availability gating, exactly-once teardown) but touches no dylib.
(2) `NwNativeLibTest` gates on `assumeTrue(isMacOs())`, so on a macOS runner it
loads the **real** dylib and exercises the cdecl surface end-to-end — protocol
version, the `StableRef` runtime create/destroy lifecycle, callback registration,
local browse start/stop, and `BridgeNwApi.close()` disposing the real native
handle — while no-opping on Linux. (3) The K/N `NwLoopbackConformanceTest` proves
`RealNwApi` itself over real `127.0.0.1` TLS-PSK. (4) On a Mac, `NwBridgeLoopbackConformanceTest`
runs the whole `SeamConformanceSuite` over two `BridgeNwApi`s *through* the JNA boundary, on the
loopback ABI (`nw_runtime_create_loopback`), and `NwBridgeTlsPskTest` proves a matching room key
connects and a different one is refused there. Both open their bridges with `openBridge`, the path
`appleNwLoom` ships, so the PSK they prove is the one derived from the room key. Bonjour through the
dylib, including the agreement of the advertised name and the TXT id, is `NwBridgeBonjourTest`, which
runs only with `-Pnw.realnet.tests=true`. The phone half is the hardware pass.
