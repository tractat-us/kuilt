# A model of the order of writes on a link (TLA+)

> **History since #4572.** `NwSeam` runs on the shared mesh, and the code that this model follows is gone, with the tests named below. The mesh keeps the
> order by construction: data goes only on a link that is open at both ends, and choosing a link and marking it in use are one step.

When two devices meet over Apple's networking, both may dial, so for a moment they share two links.
Each device says hello on both, keeps one, and says goodbye on the other. A message sent in that
moment used to vanish: it could reach the far end before our own hello, or after our goodbye, and the
far end throws both away (#4369). This model checks the candidate rules for whose turn it is to
write, and for which end closes the link afterwards.

`NwLinkOrder.tla` is checked by TLC. It is not a gate: Gradle never builds it and CI never runs it. It
searches every interleaving of the small scene below and proves nothing beyond it. The gates are
`NwLinkWriteOrderTest`, which runs the shipped seam, and `NwLinkOrderLincheckTest`, which runs the
shipped `NwLinkOrder` class.

## Running it

Nothing is installed. Download the pinned TLA+ tools into scratch and run the script:

```bash
gh release download v1.7.4 -R tlaplus/tlaplus -p tla2tools.jar -D "$SCRATCH"
shasum -a 256 "$SCRATCH/tla2tools.jar"
# 936a262061c914694dfd669a543be24573c45d5aa0ff20a8b96b23d01e050e88

export TLA2TOOLS=$SCRATCH/tla2tools.jar OUT=$SCRATCH/tlc JAVA_HOME=<a JDK 11 or later>
docs/superpowers/formal/nw-link-order/run-tlc.sh helloFirst firstCloses one Delivered # one property
docs/superpowers/formal/nw-link-order/run-tlc.sh --matrix                             # all of expected.txt
```

The script writes a config for each run into `OUT`, with its TLC log. The matrix makes 62 runs and
compares them with `expected.txt`. It took 16 minutes with `JOBS=4` on a 16-core Mac.

## The scene

- **Two peers, two links between them, one message each way.** Link 1 always wins the dedup.
- **Three coroutines a peer**: the opened loop, the bytes loop that reads every link, and one app
  coroutine that sends its message and reads what arrives. A goodbye that had to wait for that message
  gets a coroutine of its own.
- **A bounded delivery stage of one frame**, so a loop can be stuck behind an app that is not reading.
- **Opened events may be lost** for the peers in `OpenedLossy`, because `RealNwApi` reports them with
  `tryEmit`. The model never loses both peers' events for the same link.

Each action stands for code in `NwSeam` or `NwLinkOrder`:

| Action | Code |
|---|---|
| `Open` | the binding reports the link open: `NwApi.connectionOpened`, or its loss |
| `OFill` | `reconcileStates`, where it ends a drain and waits for room on the delivery stage |
| `OTake`, `OSend` | `connectionOpenedLoop`: `NwLinkOrder.offerHello` claiming the hello, then `writeHello`, which starts the link's writer |
| `DTake` | `demuxChunk` and `processFrame` classifying one frame; for a goodbye, `theirGoodbye` and perhaps `endDrain` |
| `DHello`, `DOwnHello` | `processFrame` calling `NwLinkOrder.helloFirst` before it takes the lock |
| `DResolve` | `resolveIdentity`: publish the link, or pick the loser and start its drain |
| `DRetire` | `startDrain`: `NwLinkOrder.retire` |
| `DByeWrite`, `DByeRecord` | `writeGoodbye` on the link's writer, told by the bytes loop: the write, then `goodbyeWritten` and perhaps `endDrain` |
| `GWrite`, `GRecord` | the same `writeGoodbye`, told by the last send |
| `DStage` | `stageInboundData`, putting a frame on the bounded stage |
| `ARoute` | `takeWorkLocked`: take the frame off the link's queue and `beginSend`, under the lock |
| `AWrite`, `AEnd` | `writeFrame`: the write, then `NwLinkOrder` counting the send as finished |
| `ARead` | the app collecting `incoming` |

### Steps the model takes as one

Two actions are one step in the code too, because each is one critical section: `ARoute` and `DResolve`.
These are not, so the model never tries another coroutine in the middle of one:

- **Writing our hello and recording it as written** (`OSend`, `DOwnHello`), and waking whoever waits.
- **Reading a frame and acting on it** (`DTake`): the classification, `theirGoodbye`, and the disconnect.
- **Recording our goodbye and closing the link** (`DByeRecord`, `GRecord`).
- **Finishing a send and taking on the goodbye** (`AEnd`), and claiming a hello (`OTake`, `DHello`). Each is
  one compare-and-set in `NwLinkOrder`. `NwLinkOrderLincheckTest` switches threads between the read and the
  set.
- **A disconnect**, which takes the link away here and puts the close behind everything already sent.

### The candidates

`HelloFix` says what must be true of our own hello before the link is published:

| Value | Rule |
|---|---|
| `asBuilt` | nothing: the code before #4369 |
| `gateSends` | nothing, but the app's send waits for the hello |
| `demuxWaits` | the bytes loop waits for the opened loop to have sent it |
| `claimNoWait` | the bytes loop sends it if nobody has claimed it, and does not wait if somebody has |
| `helloFirst` | the bytes loop sends it if nobody has claimed it, and otherwise waits for that write: **shipped** |

`ByeFix` says who writes the goodbye, and which end closes the link once both have:

| Value | Who writes it | Who closes |
|---|---|---|
| `asBuilt` | the bytes loop, at once | an end that has retired the link and reads the other's goodbye: the code before #4369 |
| `noPreempt` | the same, supposing that choosing a link and writing on it are one step | the same |
| `laterCloses` | the bytes loop, or the last send still in flight | whoever completes the pair, by reading or by writing |
| `neverOnWriting` | the same | only an end that reads the other's goodbye after writing its own |
| `firstCloses` | the same | that end, and both ends if the goodbyes crossed: **shipped** |

Two goodbyes *cross* at an end when the other's is read while this end is still writing its own.

### The properties

| Property | Kind | Says |
|---|---|---|
| `HelloFirst` | invariant | nothing reaches a peer on a link before our hello |
| `NothingLost` | invariant | no message is dropped |
| `LastWordKept` | invariant | an end that read the other's goodbye before writing its own never closes over its own unread message |
| `NoneCutOff` | invariant | no end ever closes over its own unread message |
| `Delivered` | liveness | both messages arrive |
| `Settled` | liveness | both peers end on the same link, with no drain left open |

## Results (2026-12-21, TLC 2.19 from tla2tools v1.7.4)

| Hello | Goodbye | May lose opened events | `HelloFirst` | `NothingLost` | `LastWordKept` | `NoneCutOff` | `Delivered` | `Settled` |
|---|---|---|---|---|---|---|---|---|
| `asBuilt` | `asBuilt` | none | **violated** | **violated** | not run | not run | **violated** | **violated** |
| `asBuilt` | `noPreempt` | none | **violated** | **violated** | not run | not run | **violated** | **violated** |
| `claimNoWait` | `firstCloses` | none | **violated** | **violated** | not run | not run | **violated** | **violated** |
| `demuxWaits` | `firstCloses` | none | holds | holds | not run | not run | holds | holds |
| `demuxWaits` | `firstCloses` | one peer | holds | holds | not run | not run | **violated** | **violated** |
| `gateSends` | `firstCloses` | none | holds | holds | not run | not run | **violated** | **violated** |
| `helloFirst` | `asBuilt` | none | holds | **violated** | not run | not run | **violated** | holds |
| `helloFirst` | `noPreempt` | none | holds | holds | not run | not run | holds | holds |
| `helloFirst` | `laterCloses` | none | holds | holds | **violated** | **violated** | holds | holds |
| `helloFirst` | `neverOnWriting` | none | holds | holds | holds | **violated** | holds | **violated** |
| `helloFirst` | `firstCloses` | none | holds | holds | holds | **violated** | holds | holds |
| `helloFirst` | `firstCloses` | one peer | holds | holds | holds | **violated** | holds | holds |
| `helloFirst` | `firstCloses` | either peer | holds | holds | holds | **violated** | holds | holds |

The shipped rows cover 1,619,675, 2,382,543 and 3,316,943 distinct states.

- **Both halves are needed.** `helloFirst` with the old goodbye still loses a message: the app chooses
  a link, the link is displaced, and the goodbye goes out first.
- **Waiting for the opened loop is not enough.** `demuxWaits` hangs as soon as one opened event is lost.
- **Claiming without waiting is not enough.** `claimNoWait` publishes while the other loop still has
  the hello in hand.
- **Making the app wait moves the hang.** Under `gateSends` a goodbye or a send can wait on an opened
  loop that is itself waiting for the app to read.
- **Somebody always closes.** `Settled` holds for `firstCloses`, so in no order does each end leave the
  close to the other. Acting only on reading is not enough: under `neverOnWriting` two goodbyes can cross at
  both ends, and neither closes.
- **The end that says goodbye second must not close.** Under `laterCloses` it closes right behind its own
  message and goodbye. `firstCloses` never does that.
- **Goodbyes that cross are still exposed.** `NoneCutOff` is violated under all three rules it was run
  against: an end that reads a goodbye written before the far end had read its own closes while its message
  may be on its way. To rule that out, the far end would have to say that it has read ours.

## What it leaves out

- **The queues, and the one writer for each link (#4368).** The model came first. Its app coroutine and its bytes
  loop each write for themselves, where the shipped code gives those writes to one coroutine. A frame is still
  counted before it is written, in the critical section that takes it. The model says nothing about a queue
  moving to the winner. `NwStalledPeerTest` and `NwOutboxConcurrencyTest` do.
- **Failure.** No link fails, no write is refused or cancelled, and nothing redials. The rules for a
  refused hello, a refused send and a cancelled send are covered by `NwLinkWriteOrderTest` alone.
- **Both ends losing the opened event of one link.** Then neither says hello first, and that link never
  resolves, before the fix or after it.
- **The drain bound.** A send stuck for longer than the bound loses its message in the shipped code.
  The model has no clock, so its sends always finish.
- **The ordering hold.** Frames that arrive on the winner are held back in `NwSeam` until the loser's tail
  is in. The model delivers them at once, and checks that a message arrives, not in what order.
- **What a close does to a frame the transport has accepted.** The model's link delivers it, so
  `NothingLost` holds. Apple's cancel may discard it. `LastWordKept` and `NoneCutOff` mark where that could
  happen: a close by an end whose own message is still unread.
- **How long a close takes to be noticed.** `Settled` says that the far end's close does arrive. Apple's
  binding can take longer than the drain bound to report one (#4363).
- **More than one send at a time.** `NwLinkOrderLincheckTest` has two in flight on one link.
- **Learning a dialled endpoint** from an opened event that comes late.
