# One link layer: what a fabric brings, and what it gets

Six devices sit in a room. Two talk over Wi-Fi, one over Bluetooth, one through a browser. Somebody finds
a fault on one path: a slow phone gets dropped. It is fixed there, and the other paths keep it, because
each has its own copy of the code. This page ends that. A fabric brings a raw link and says what that link
can do. One shared layer does the rest, once (#4572).

> **Status: proposed, nothing built.** *Future* is what would be built. *Questions for @keddie* are the
> choices this page cannot make.

## Invariants

These are the proposed design's. Each names the enforcer it would get, under *Future*.

1. **What a link can do is said once,** and running code and the tests read the same value. Enforcer: a type.
   `Connection`, `Loom` and `Seam` have one declaration each, with no default, and the suite has none.
2. **A shortfall always has a reason.** Enforcer: a type. `No` and `None` cannot be made without one.
3. **There is one greeting for a link.** Enforcer: a type. `LinkSeam` and `MeshSeam` take a `FormedLink`, and
   only the greeting makes one. `identified` is the one way round it, for tests and for fabrics outside this
   repository.
4. **A feature is on for a link only when both ends offered it.** Enforcer: a type. The agreed set is made
   from two Hellos and nothing else.
5. **A feature cannot be added without its tests.** Enforcer: the compiler. The suite has a `when` over
   `LinkFeature` with no `else`.

## Current design

Read in the code at `6f41006`.

**Five first words, and one link with none.** Each was written for its own link.

| Said on | First word | Refuses |
|---|---|---|
| TCP, two peers | `Hello`: magic, version, 16 flags, id | another version |
| a mesh link | `MeshHello`: version, id, nonce | any version but its own |
| `:kuilt-nw` | `NwHello`: version, id, nonce, drop count | any version but its own |
| WebRTC, Nearby | the bare id, as text | nothing by version |
| WebSocket, two peers | none | nothing |
| a hub's rooms | `HubControl.Hello`: feature bits | nothing. It is sent by the mux on top of a link. |

**Three seams with their own lifecycle:** `WebRTCPeerLink` (246 lines), `NearbySeam` (504) and `NwSeam` (3,263).

**The declaration is in five places:**

- `TransportCapability`: roles, availability, and two facts about ids.
- `Connection.maxFrameBytes`, `maxReceivedFrameBytes` and `flush`. Their defaults say "cannot tell".
- `Seam.relaysBroadcasts`. Its default is `false`, which is a claim. `verifySeamRelayDecision` scans the source
  for a seam that inherits it, and cannot see a consumer's.
- `Seam.flush`, with a scan of its own.
- `SeamCapabilities` and `capabilityGaps()`, which only tests can read. Of its nine flags, no real seam in the
  repository sets these five to `false`: `terminatesIncomingOnClose`, `staysTornAfterClose`,
  `throwsOnSendToTorn`, `supportsSendTo` and `collapsesPeersOnTear`.

**A fix that did not travel.** `:kuilt-nw` learned to let a woken phone back in (#4372). `MeshSeam` still picks
between two links by the nonce alone, which is the rule that kept the phone out. So a mesh over TCP or
WebSocket should have the same fault. That was read and not run.

## Future

### 1. The declaration

A raw link states facts about itself, and names any feature it already has.

```kotlin
public sealed interface Claim { object Yes : Claim; class No(val why: String) : Claim }

public class LinkTraits(
    val encrypted: Claim,
    val confirmsFlush: Claim,
    val watchesPath: Claim,
    val maxFrameBytes: Int?,          // null: cannot tell, as today
    val maxReceivedFrameBytes: Int?,
    val native: Set<LinkFeature> = emptySet(),
)

public enum class LinkFeature { PACED, REPLACEABLE }
```

- **A fact** concerns one end, and the shared layer cannot supply it. Nothing makes a plain socket encrypted.
- **A feature** takes both ends, and the shared layer supplies it where the link does not.
  - `PACED`: a slow reader is kept and a stopped one is let go ([`link-stall.md`](link-stall.md)).
  - `REPLACEABLE`: two links may join the same two peers. Both ends keep the same one
    ([`nw-rejoin.md`](nw-rejoin.md)).

`Connection.traits` is required. A new feature starts outside `native`, which is always safe: a link that
does not claim it gets the shared one.

**`TransportCapability` stays, and becomes the only declaration above the link.** It gains three required
fields:

| Field | Says | Takes the place of |
|---|---|---|
| `link: LinkTraits` | the least that any of its links claims | `securesTransport`, `reportsLiveCapability` |
| `reach` | `DIRECT`; `ROUTED`, where some frames go through another peer; or `FLOODED`, where a broadcast also gets further than a `sendTo` | `meshDelivery`, `relaysBroadcasts` |
| `features` | for each `LinkFeature`: `Native`, `Shared` or `None(why)` | nothing |

- `Shared` can be made only by the shared layer, so a fabric cannot claim it by hand.
- A loom's value is a floor. A WebSocket loom says "not encrypted", and a seam it wove over `wss://` may say
  yes. The suite checks that a seam never says less than its loom.
- `features` is worked out from `link.native` and the shared layer, never written by hand. It is what an end *offers*. Whether a feature is on with one peer depends on that peer too.
- A seam made of others says the least of what they say. `CompositeLoom` refuses `FLOODED`, as it refuses
  `relaysBroadcasts` now.

**What goes, and what stays:**

| Today | Then |
|---|---|
| `Connection.maxFrameBytes`, `maxReceivedFrameBytes` | in `traits` |
| `flush` on `Connection` and `Seam` | the *answer* moves to `confirmsFlush`. The *call* stays, since a declaration cannot wait for a queue. On a link that says `No`, the shared layer answers `Unsupported`. |
| `Seam.relaysBroadcasts` | `reach` |
| `Seam.maxPayloadBytes` | stays. It moves as links come and go, so it is a reading and not a declaration. |
| the five flags nobody sets | gone. Their tests join those that no fabric can switch off. |
| `reportsPeerLoss`, `false` for the two mux looms | an `ObligationDeclaration` in those two harnesses |
| `capabilityGaps()` | gone. The reason is in `No` or `None`. |
| `verifySeamRelayDecision`, `verifySeamFlushDecision` | gone. `Seam.capability`, `Seam.flush` and `Loom.capability()` lose their defaults, so the compiler asks. |

The relay guard's header rejects a required member, because it would break every consumer's `Seam` for one
rare answer. That reason is weaker now: one member answers for everything here, and the same release already
breaks `Connection`. It is still a break, so it is question 3.

### 2. The greeting

Two frames from each end.

```
Ann                                Bob
 Hello: who I am, what I offer  →
                                ←  Hello: who I am, what I offer
 Open: I let you in, and my     →
   settings for what is on
                                ←  Open
 data                           ↔  data
```

**`Hello` is the one TCP has, byte for byte** ([`docs/tcp-wire.md`](../tcp-wire.md)). Its 16 flags are the feature
list. That page already gives the rule: ignore a bit you do not know, and a capability is on only when both
Hellos carry it. **TCP wire version 1 does not break.** A native feature is not offered here, since the link
sees to it.

| Bit | Feature | Its settings in `Open` |
|---|---|---|
| `0x0001` | `PACED` | window, 4 bytes, at least 65,536 |
| `0x0002` | `REPLACEABLE` | nonce, 16 bytes; drop count, 8; highest count heard from you, 8 |

**`Open` is `0x11`, then the settings of each feature that is on, lowest bit first.** Blocks have a fixed size, so
the agreed set gives the exact length, and any other length ends the link. The version byte that
`link-stall.md` gave `Open` goes: a new layout is a new bit. With no feature on, there is no `Open` and each
body is one message, as over TCP today.

**`Open` keeps its meaning:** "I have let you in, and I read this link." A link is used once both are through.
One limit, 10 s, covers Hello and `Open`.

**After that each frame has one leading byte:** `Data` `0x12`, `Report` `0x13`, `More` `0x14`, `Goodbye` `0x15`.

**What a seam needs.** A two-peer link needs no feature: it offers `PACED` and runs without. A mesh needs both,
and refuses by name a Hello that lacks one. That takes the place of its version check.

**What the greeting replaces, and what each move breaks:**

| Replaced | What breaks |
|---|---|
| TCP `Hello` | Nothing. It becomes the greeting. |
| `MeshHello`, with `MeshWire` | Mesh links between old and new builds, refused at the first frame. The mesh wire is in v0.7.9, and no page describes it for others. |
| `NwHello`, with `NwWire` and the `Echo` frame | The same, on `:kuilt-nw` |
| nothing, on a WebSocket between two peers | Old kuilt clients and clients that are not kuilt, as ruled (#4565) |
| the bare id on WebRTC and Nearby | Old builds there. An old end may list a peer with a garbled name until the new end closes. Read, not run. |
| `HubControl.Hello` | **Not replaced.** Whoever is above the link says it. A plain `NamedMux` cannot read a `RoomId`, and the link cannot know which mux is on top. If the link's Hello said "I read `RoomId`", it would sometimes be false. |

**The count moves from nw's hello to `Open`.** `nw-rejoin.md` rejected a second frame that is always waited for,
as its option B, though it worked in the model. Its objection was that every link waits one more frame and
gains a state. Every mesh link has both now, by the ruling on `Open`. In return the `Echo` frame goes, and
every mesh gets the #4372 rule. The count is still one for the seam. It is read when the link opens, though
`Open` may be written seconds later: read late, it could rank an old link above a newer one.

Checked in the model as a new variant, with the count fixed at the open, sent late, and the echo in the same
frame:

| Case | Two ends agree | Dead link kept |
|---|---|---|
| a phone wakes with a dead link | yes | never |
| the same, and an end drops a third peer | yes | never |
| an end starts again | yes | once at most, as today |
| the same, and an end drops a third peer | yes | once at most |

The first three also settle with both ends in the room. The fourth was not asked that: `nw-rejoin.md` got no answer to
that question for today's design in 600 s. The model has two peers and two links, and does not cover a host that
is slow to admit. The variant was run outside this repository, and its files come with step 2.

### 3. The tests

Each feature has its own cases, and the suite reads from the loom which to run. A harness gives it a pair of
looms for any two `LinkSettings`: the window, the time limits, and which features to offer. The last needs
an opt-in, because an app that switches off `PACED` gets the old fault back.

| The loom says | Runs |
|---|---|
| `Shared` | both ends have it; only the host; only the joiner |
| `Native` | both ends have it, since it cannot be switched off |
| `None(why)` | nothing. The reason is printed in the capability matrix. |

Each case comes with a rig that must fail it:

| Case | The rig that must fail |
|---|---|
| `PACED`, both: a slow reader is kept | today's rule, a clock on each send |
| `PACED`, both: a stopped reader is let go | a layer that never lets go |
| `REPLACEABLE`, both: a double dial leaves one link, the same at both ends | each end keeps its own first link |
| `REPLACEABLE`, both: a link that only one end knows is dead (#4543) | the choice by nonce alone. That is `MeshSeam` today. |
| one end lacks it, and the seam can do without: every frame arrives once, in order, both ways | a layer that turns a feature on when only one end offers it |
| one end lacks it, and the seam needs it: neither lists the other, and the refusal names the feature | a layer that skips the check |
| a loom that says `Shared` or `Native` and does not do it | a link that claims `PACED` as native and has none |

**A feature switched off is still today's code, and not an old build.** So each release that changes the
greeting leaves behind its bytes as vectors, and a scripted peer that plays them. TCP has the vectors already.

**`encrypted` has no case.** The suite cannot tap the wire. As now, the proof is a harness over a real encrypted link.

### 4. The slow-reader rule goes first

The rule, its numbers, its model and its test lists in `link-stall.md` stand. `LinkPace`, `LinkPieces` and
`PacedConnection` are used as they are, but for the layout of `Open`. Only the steps change:

| Was | Now |
|---|---|
| 2b, the mesh | step 3. The same work, with this Hello in place of `MESH_WIRE_VERSION` 2. It also brings `REPLACEABLE`. |
| 3, TCP; 4, WebSocket | steps 5 and 6, as written there |
| 5, `NwSeam` on `LinkPace` | dropped. nw gets the rule by moving onto the mesh, in step 4. No window in `NwHello`, no `NW_WIRE_VERSION` 3. |
| 6, `docs/usage.md` | with the last step before a release |

### 5. The order, and moving the three fabrics

| Step | What | Wire |
|---|---|---|
| 1 | The declaration, and the suite reads it | none |
| 2 | The greeting by itself, with vectors and the model's new variant | none |
| 3 | Every mesh link through it | mesh |
| 4 | `:kuilt-nw` onto the mesh | nw |
| 5 | TCP between two peers | a flag |
| 6 | WebSocket between two peers (#4565) | that link |
| 7 | WebRTC | WebRTC |
| 8 | Nearby | Nearby |

Steps 5 to 7 need only step 2, so they can go beside 3 and 4. Every step with a wire change takes the next
`ProtocolVersion`. They should all reach one release, so that an app sees one break.

**WebRTC.** The data channel becomes a `Connection`, and `WebRTCPeerLink` goes. The id frame becomes the Hello.

**Nearby.** Each endpoint becomes a `Connection` under a mesh. `ChunkCodec` goes, since `PACED` cuts frames up.
Its host needs a mesh that starts as `Weaving`, which step 4 brings.

**nw, checked on paper against `NwSeam`.** The rejoin rule carries over: the count, the nonce, the echo, and
refusing a link opened before we last dropped its peer. These need a place in the mesh first:

| In `NwSeam` | Where it goes |
|---|---|
| `Weaving` while nobody is there, and again when the last peer leaves | the mesh, as a third answer to "what does empty mean" beside the hub's and the peer mesh's |
| a queue for each link, so that a broadcast does not wait for the slowest | the mesh, for every fabric |
| unsent frames move to the link that replaces theirs, for up to 30 s | the mesh, as part of `REPLACEABLE` |
| a stalled peer is refused for a while | the mesh |
| the clock stands still while the path is out | a signal on `Connection`, for a link that says `watchesPath` |
| dialling, redials, the listener, the dumps | `NwLoom` |

Nothing there contradicts the layer. The queue is the largest piece, and the riskiest for the other meshes. So
step 4 starts with a design PR of its own against [`nw-send.md`](nw-send.md). It costs nw one more crossing before
a new link carries data.

## Questions for @keddie

1. **Is there a compatibility floor once this ships?** Recommended: yes for links, from the first release with
   the greeting. A newer build keeps opening links to an older one. Two things may raise the floor: a mesh
   that starts to need another feature, and a second version of `Hello`. Each is a breaking release and your
   call.

   Rooms need their own design first. `ProtocolVersion` is 22, and so are its minimum and maximum. v0.7.9 speaks
   17, so it is below any floor. A joiner states one version and a host refuses one newer than its own, so an
   upgraded phone could not enter an older host's room. Admission has to change: the joiner states a range,
   and the host picks the room's version and signs it. An old host reads only the single number, so that change
   has to be in the same release as the floor.
2. **Does nw move before WebRTC and Nearby?** Recommended: yes, straight after the mesh. It needs nothing from
   the others, and it is where the slow reader was cut in 10 runs of 10. WebRTC would be a gentler first move,
   but it has two peers and no roster, so it teaches little about nw. The cost is that the hardest move
   comes first.
3. **May these published things break?** Recommended: yes, all in one minor release, on your go.
   - *Kotlin:* `Connection.traits` replaces two members and is required. `Seam.capability`, `Seam.flush` and
     `Loom.capability()` become required. `Seam.relaysBroadcasts` goes. `TransportCapability` gets three
     required fields. `SeamCapabilities` and `capabilityGaps()` leave `:kuilt-conformance`.
   - *Wire:* mesh, nw, WebRTC, Nearby, and WebSocket as already ruled. Not TCP.

   To keep consumers' own `Seam`s compiling, the three on `Seam` and `Loom` can keep their defaults. Then the
   two scans stay too.

## Settled — don't reopen

Rejected in this proposal. They become settled when it is accepted.

- **A second version of `Hello`, with everything in one frame.** It saves nw a crossing. It turns away every program
  written against `docs/tcp-wire.md`.
- **A list of typed, sized fields in `Open`.** Each brings a length that a peer can lie about. The agreed set
  already says what is there.
- **A version number in `Open`, or for each feature.** Two ways to say one thing. A changed feature is a new bit.
- **Keeping `SeamCapabilities` beside the new declaration.** The two can disagree.
- **An issue link for each shortfall, in a map beside the declaration.** The same. The reason may name an issue.
- **Taking the hub's Hello into the greeting.** The link would claim what only the mux above it knows.
- **Pacing `NwSeam` where it stands, and moving it later.** It builds room for each link, and turns between links,
  inside a class that is about to go.
- **A count for each peer,** now that its writer knows the reader. The seam's count is built and works.

## Open

- **Whether a mesh over TCP really has the fault of #4372.** Step 3's test shows it, red before the fix.
- **A shared flush.** With `PACED`, a report says that the far end has a frame. So the shared layer could answer
  `Drained` where a transport cannot. It would be the first feature added after this.
