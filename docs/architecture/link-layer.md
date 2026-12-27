# One link layer: what a fabric brings, and what it gets

Six devices sit in a room. Two talk over Wi-Fi, one over Bluetooth, one through a browser. Somebody finds
a fault on one path: a slow phone gets dropped. It is fixed there, and the other paths keep it, because
each has its own copy of the code. This page ends that. A fabric brings a raw link and says what that link
can do. One shared layer does the rest, once (#4572).

> **Status: proposed, nothing built.** *Future* is what would be built. *Questions for @keddie* are the
> choices this page cannot make.

## Invariants

These are the proposed design's. Each names the enforcer it would get.

1. **A seam is built only on a link that has been greeted.** Enforcer: a type. `LinkSeam` and `MeshSeam`
   take a `FormedLink`, and only the greeting makes one. `identified` is the one exception, for a fabric
   that learns both ids some other way.
2. **There is one greeting.** Enforcer: `Hello` and `Open` are the only frames sent before data. The mesh
   and nw hellos are deleted.
3. **A feature is on for a link only when both ends offered it.** Enforcer: a type. The agreed set is made
   from two Hellos and nothing else.
4. **A feature cannot be added without its tests.** Enforcer: the compiler. The suite has a `when` over
   `LinkFeature` with no `else`.
5. **What a fabric says it can do is said once,** and running code and the tests read the same value.
   Enforcer: the suite has no declaration of its own to read.
6. **A link that says nothing claims nothing.** Enforcer: the default of `Connection.traits`. The shared
   layer then does all of it.

## Current design

Read in the code at `6f41006`.

**Five first frames.** Each was written for its own link. None is read by the others.

| Link | First frame | Refuses |
|---|---|---|
| TCP, two peers | `Hello`: magic, version, 16 flags, id | another version |
| mesh | `MeshHello`: version, id, nonce | any version but its own |
| `:kuilt-nw` | `NwHello`: version, id, nonce, drop count | any version but its own |
| WebRTC, Nearby | the bare id, as text | nothing. Any bytes make some id on WebRTC. |
| WebSocket, two peers | none | nothing |

**Three seams with their own lifecycle.** `WebRTCPeerLink` (246 lines), `NearbySeam` (504) and `NwSeam`
(3,263) implement `Seam` directly.

**A declaration that only tests can read.** `SeamCapabilities` is in `:kuilt-conformance`. It has nine flags.

- No test in the repository sets these five to `false` for a real seam: `terminatesIncomingOnClose`,
  `staysTornAfterClose`, `throwsOnSendToTorn`, `supportsSendTo` and `collapsesPeersOnTear`.
- `reportsPeerLoss` is `false` only for the two mux looms.
- `securesTransport`, `meshDelivery` and `reportsLiveCapability` are facts that differ between fabrics. An
  app might well ask the first.

**A fix that did not travel.** `:kuilt-nw` learned to let a woken phone back in (#4372). `MeshSeam` still picks
between two links by the nonce alone, which is the rule that kept the phone out. So a mesh over TCP or
WebSocket should have the same fault. That is read from the code and has not been run.

## Future

### The whole idea in three pieces

1. **A declaration.** The raw link says what it already does. What it leaves out, the shared layer supplies.
2. **A greeting.** Each end says who it is and what it offers. What both offer is on.
3. **Paired tests.** Each feature is tested between two ends that have it, and between one that has it and
   one that does not.

A new feature is then an entry in one list, one implementation in `:kuilt-core`, and its test cases.

### The declaration

```kotlin
public enum class LinkFeature { PACED, REPLACEABLE }

/** What a raw link does by itself. */
public class LinkTraits(val encrypted: Boolean, val native: Set<LinkFeature>)

public interface Connection {
    public val traits: LinkTraits get() = LinkTraits.NONE
    // … as today
}
```

- **`PACED`:** a slow reader is kept and a stopped one is let go. The rule is [`link-stall.md`](link-stall.md).
- **`REPLACEABLE`:** a second link may join the same two peers. Both ends keep the same one, and the other is
  drained. The rule is [`nw-rejoin.md`](nw-rejoin.md).

**The default is safe.** A link that forgets to declare a feature gets the shared one. That can cost
speed and cannot cost behaviour. The same goes for a wrapper that forgets to forward it.

**What a loom publishes.** `TransportCapability` gains one field, `fabric`. A loom gives it before a weave,
and a seam gives it live:

| Field | Meaning | Today |
|---|---|---|
| `encrypted` | every link is encrypted on the wire | `securesTransport` |
| `direct` | a frame reaches its peer with no relay | `meshDelivery` |
| `watchesPath` | `availability` follows a live observer | `reportsLiveCapability` |
| `features` | for each `LinkFeature`: `NATIVE`, `SHARED` or `NONE` | nothing |

- `features` is worked out and not written by hand. A link's native features are `NATIVE`. The rest are
  `SHARED` if the seam is on the shared layer, and `NONE` if not.
- It says what an end *offers*. Whether a feature is on with one peer depends on that peer's Hello.
- `encrypted` before a weave is a floor. A WebSocket loom says `false`, and a seam it wove over `wss://` may
  say `true`. The suite checks that a seam never says less than its loom did.
- A seam made of others says the least of what its parts say.
- The default claims nothing.

**What becomes of the nine flags.** Three move, as above. The five that nobody sets go, and their tests join
the ones that no fabric can switch off. `reportsPeerLoss` becomes an `ObligationDeclaration` of the two mux
harnesses. `SeamCapabilities` is deleted. `capabilityGaps` stays, so each `false` and each `NONE` still
needs an issue to point at.

### The greeting

It takes two frames from each end.

```
Ann                                Bob
 Hello: who I am, what I offer  →
                                ←  Hello: who I am, what I offer
 Open: I let you in, and my     →
   settings for what is on
                                ←  Open
 data                           ↔  data
```

**`Hello` is the one TCP already has,** byte for byte: [`docs/tcp-wire.md`](../tcp-wire.md). Its 16 flags are the
feature list. That page already says how they work. An end ignores a bit it does not know, and a feature is
on only when both Hellos carry it. So no published byte changes, and a program written against that page
still joins over TCP.

| Bit | Feature | Its settings in `Open` |
|---|---|---|
| `0x0001` | `PACED` | window, 4 bytes |
| `0x0002` | `REPLACEABLE` | nonce, 16 bytes; drop count, 8; highest count heard from you, 8 |

**`Open` is `0x11`, then the settings of each feature that is on, lowest bit first.** Every block has a fixed
size, so the agreed set gives the exact length. Any other length ends the link. There is no length field to
lie about and no version. The settings of a bit never change: a new layout is a new bit.

**When nothing is on, no `Open` is sent,** and each body is one message, as on a TCP link today.

**`Open` keeps its meaning from `link-stall.md`:** "I have let you in, and I read this link." A link is used
once both are through. That is what keeps a peer that freezes after its Hello out of `peers`.

**After the greeting,** if any feature is on, each frame has one leading byte:

| Byte | Frame | Belongs to |
|---|---|---|
| `0x12` | `Data` | any |
| `0x13`, `0x14` | `Report`, `More` | `PACED` |
| `0x15` | `Goodbye` | `REPLACEABLE` |

`MeshWire` and `NwWire` go, with `MESH_WIRE_VERSION` and `NW_WIRE_VERSION`.

**What a seam needs, and what it can do without.** A link between two peers needs no feature: it offers
`PACED` and runs without it. A mesh needs both features, and refuses a Hello that lacks one, by name. That
refusal takes the place of the version check.

**One time limit** covers the Hello and the `Open`: 10 s by default, or the accept pump's own
`handshakeTimeout`. When it passes, the link is closed.

**Some ends cannot send first.** A WebSocket server knows its own id only when the app weaves. So the
greeting comes apart in three calls: read the Hello, send ours, and open. `link-stall.md` has that case, and
the host that takes time to admit a link uses the same seam between the calls.

### The count moves from the hello to `Open`

`nw-rejoin.md` puts the nonce and the drop count in the first frame, and rejected a second frame that is
always waited for. This page uses one. The reason for rejecting it no longer holds:

- **The objection was the cost.** Every link waits for one more frame each way, and gains a state between
  "hello read" and "in use". Every mesh link gains both anyway, by the ruling on `Open`.
- **The design itself worked in the model** (`tellSecondOne`, `restartSecondOne`).
- **It removes a frame.** `Open` is written after the reader is known. So the highest count heard from that
  reader rides in it, and nw's `Echo` frame goes.

**The count is still the seam's, and it is read when the link opens,** with the nonce. `Open` may go out much
later, since a host can take seconds to decide. A count read then could put an old link above a newer one.

The model has this as `Tell = "late"`: the count of the open, sent in a second frame that carries the echo.

| Case | Settles | Ends agree | Dead link kept |
|---|---|---|---|
| a phone wakes with a dead link | yes | yes | never |
| the same, and an end drops a third peer | RESULT_THIRD | yes | never |
| an end starts again | RESULT_RESTART | yes | once at most |
| the same, and an end drops a third peer | not run | RESULT_RT_SPLIT | RESULT_RT_ROUND |

The model has two links and two peers. It assumes that an `Open` which can be written is written before the
next dial, so a slow host is argued here and not modelled.

**What it costs `:kuilt-nw`:** a new link carries data one crossing later than today.

### The settings, in one place

```kotlin
public class LinkSettings(
    val window: LinkWindow = LinkWindow.DEFAULT,
    val stallBound: Duration = 10.seconds,
    val greetingBound: Duration = 10.seconds,
    @LinkFeatureTestApi val offers: Set<LinkFeature> = LinkFeature.entries.toSet(),
)
```

Each loom takes one of these in place of separate parameters. `offers` is there so that a test can build an end
that lacks a feature. It needs an opt-in, because an app that switches off `PACED` gets the old fault back.

### The paired tests

A harness gives the suite a pair of looms for two `LinkSettings`. For each feature the suite reads what
the loom publishes, and runs:

| The loom says | Cases |
|---|---|
| `SHARED` | both ends have it; only the host; only the joiner |
| `NATIVE` | both ends have it. A native feature cannot be switched off. |
| `NONE` | none, and the harness must name an issue |

- **Both have it:** the feature's own cases. For `PACED` they are in `link-stall.md`. For `REPLACEABLE` they are
  the double dial and the dead link of #4543.
- **One lacks it, and the seam can do without:** the link forms, and each frame arrives once and in order,
  both ways.
- **One lacks it, and the seam needs it:** neither end ever lists the other, and the refusal names the feature.

**An end with a feature switched off is still today's code.** It is not an old build. So each release that
changes the greeting also leaves a *scripted end* behind: a test peer that plays that release's bytes from a
file. TCP has such a file already.

**The positive control:** a rig whose shared layer turns a feature on when one end lacks it must fail
each "one lacks it" case.

### The order to build it in

This replaces steps 2b to 5 of `link-stall.md`. Its rules, numbers and test lists stand.

| Step | What | Wire |
|---|---|---|
| 1 | `LinkFeature`, `LinkTraits`, `TransportCapability.fabric`. The suite reads it, and `SeamCapabilities` goes. | none |
| 2 | The greeting and `FormedLink` by themselves, with byte vectors, on top of `PacedConnection`. No seam uses them. | none |
| 3 | Every mesh link through it. `NwLinkRank` moves to `:kuilt-core` and the mesh uses it. The paired cases, #4543 and the large-frame case. | mesh links |
| 4 | TCP between two peers. | flag `0x0001`; version 1 programs still join |
| 5 | WebSocket between two peers (#4565). | that link |
| 6 | `WebRTCPeerLink` becomes a `Connection`, and the class goes. The template for the next two. | WebRTC links |
| 7 | `NwSeam` becomes a `Connection` for each link, over the mesh. | `:kuilt-nw` links |
| 8 | `NearbySeam` the same way. `ChunkCodec` goes, since `PACED` cuts frames up. | Nearby links |

Each step with a wire change takes one step of `ProtocolVersion`, as ruled. Steps 3 to 5 should reach a
release together, so that an app sees one break and not three.

**An older build at the other end.** An old mesh or nw end refuses the new Hello, and a new end refuses an
old one. An old WebRTC or Nearby end takes the new Hello for an id, and may list a peer with a garbled name
until the new end closes the link. That was read and not run.

**What `NwSeam` has that the mesh lacks.** Step 7 has to give each of these a place. It gets a page of its own
first, checked against [`nw-send.md`](nw-send.md).

| In `NwSeam` | Where it would go |
|---|---|
| `Weaving` while nobody is there, and again when the last peer leaves | the mesh, as a third answer to "what does empty mean", beside the hub's and the peer mesh's. Nearby's host needs the first half. |
| a queue for each link, so that a broadcast does not wait for the slowest | the mesh. All meshes gain it. |
| unsent frames move to the link that replaces theirs | the mesh, as part of `REPLACEABLE` |
| a stalled peer is refused for a while | the mesh |
| the clock stands still while the path is out | a signal on `Connection` |
| who was dialled, redials, the listener, the dumps | `NwLoom` |

## Questions for @keddie

1. **Is there a compatibility floor once this has shipped?** Recommended: yes, for links. From that release a
   newer build keeps opening links to an older one. Only two things may raise it: a mesh that starts to need
   another feature, or a second version of `Hello`. Each is a breaking release and your call. The scripted
   ends are what would catch a break. It buys nothing for rooms until `ProtocolVersion` has a range too:
   today it admits 22 and only 22.
2. **Does `:kuilt-nw` move before Nearby?** Recommended: WebRTC, then nw, then Nearby, as in the table. WebRTC
   is small and shows the way. nw is where the slow reader was measured being cut, 10 runs in 10. And Nearby's
   host needs the "empty means `Weaving`" that nw brings to the mesh. The cost is that the largest move
   comes second and not last.
3. **May the five unused flags go?** Recommended: yes. A fabric outside this repository that sets one to
   `false` would then fail the suite.

## Settled — don't reopen

Rejected in this proposal. They become settled when it is accepted.

- **A second version of `Hello`, with everything in one frame.** It saves nw one crossing. It turns away every
  program written against `docs/tcp-wire.md`, which `link-stall.md` ruled out.
- **A list of typed, sized fields in `Open`.** Each field would bring a length that a peer can lie about. The
  agreed set already says what is there.
- **A version number in `Open`, or for each feature.** Two ways to say one thing. A changed feature is a new bit.
- **A required declaration, with no default.** It breaks every `Connection` outside this repository, to prevent
  a mistake that costs nothing.
- **Leaving `SeamCapabilities` in place and adding a second declaration.** Then the two can disagree.
- **Taking the hub's Hello into the greeting.** #4572 counts it as a fourth greeting. It is said by the mux on top
  of a link and not by the link. A plain `NamedMux` on the same link cannot read a `RoomId`, and the link
  cannot know which of the two is above it. It stays as it is.
- **Pacing `NwSeam` where it stands, and moving it later** (step 5 of `link-stall.md`). It would build room for
  each link, and turns between links, inside a class that is about to go.
- **A count for each peer in `Open`,** now that its writer knows the reader. The seam's count is built, and nothing
  asks for more.

## Open

- **Which features are on with one peer** is not published. Nothing reads it yet.
- **Whether a mesh over TCP really has the fault of #4372.** Step 3's test shows it, red before the fix.
- **`flush` as a feature.** With `PACED`, a report says that the far end has a frame, so the shared layer could
  answer `Drained` where a transport cannot. It would be the first feature added after this.
