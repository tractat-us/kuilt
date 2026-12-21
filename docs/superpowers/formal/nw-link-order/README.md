# A model of the order of writes on a link (TLA+)

When two devices meet over Apple's networking, both may dial, so for a moment they share two links.
Each device says hello on both, keeps one, and says goodbye on the other. A message sent in that
moment used to vanish: it could reach the far end before our own hello, or after our goodbye, and the
far end throws both away (#4369). This model checks the candidate rules for whose turn it is to
write, before and after the fix.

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
docs/superpowers/formal/nw-link-order/run-tlc.sh helloFirst lastWriter one Delivered  # one property
docs/superpowers/formal/nw-link-order/run-tlc.sh --matrix                             # all of expected.txt
```

The script writes a config for each run into `OUT`, with its TLC log. The matrix makes 44 runs and
compares them with `expected.txt`. It took about three minutes with `JOBS=3` on a 16-core Mac.

## The scene

- **Two peers, two links between them, one message each way.** Link 1 always wins the dedup.
- **Three coroutines a peer**: the opened loop, the bytes loop that reads every link, and one app
  coroutine that sends its message and reads what arrives.
- **A bounded delivery stage of one frame**, so a loop can be stuck behind an app that is not reading.
- **Opened events may be lost** for the peers in `OpenedLossy`, because `RealNwApi` reports them with
  `tryEmit`. The model never loses both peers' events for the same link.

Each action stands for code in `NwSeam` or `NwLinkOrder`:

| Action | Code |
|---|---|
| `Open` | the binding reports the link open: `NwApi.connectionOpened`, or its loss |
| `OFill` | `reconcileStates`, where it ends a drain and waits for room on the delivery stage |
| `OTake`, `OSend` | `connectionOpenedLoop`: `NwLinkOrder.offerHello` claiming the hello, then `writeHello` |
| `DTake` | `demuxChunk` and `processFrame` classifying one frame; `theirGoodbye` and `endDrain` for a goodbye |
| `DHello`, `DOwnHello` | `processFrame` calling `NwLinkOrder.helloFirst` before it takes the lock |
| `DResolve` | `resolveIdentity`: publish the link, or pick the loser and start its drain |
| `DBye` | `startDrain`: `NwLinkOrder.retire`, then `sayGoodbye` unless a send is in flight |
| `DStage` | `deliver` into the bounded stage |
| `ARoute` | `routeLocked`: choose the link and `beginSend`, under the lock |
| `ASend` | `sendOn`: the write, then `endSend`, and `lastSendFinished` if the goodbye is owed |
| `ARead` | the app collecting `incoming` |

### The candidates

`HelloFix` says what must be true of our own hello before the link is published:

| Value | Rule |
|---|---|
| `asBuilt` | nothing: the code before #4369 |
| `gateSends` | nothing, but the app's send waits for the hello |
| `demuxWaits` | the bytes loop waits for the opened loop to have sent it |
| `claimNoWait` | the bytes loop sends it if nobody has claimed it, and does not wait if somebody has |
| `helloFirst` | the bytes loop sends it if nobody has claimed it, and otherwise waits for that write: **shipped** |

`ByeFix` says who writes the goodbye:

| Value | Rule |
|---|---|
| `asBuilt` | the bytes loop, at once: the code before #4369 |
| `noPreempt` | the same, supposing that choosing a link and writing on it are one step |
| `lastWriter` | the bytes loop, or the last send still in flight: **shipped** |

### The properties

| Property | Kind | Says |
|---|---|---|
| `HelloFirst` | invariant | nothing reaches a peer on a link before our hello |
| `NothingLost` | invariant | no message is dropped |
| `Delivered` | liveness | both messages arrive |
| `Settled` | liveness | both peers end on the same link, with no drain left open |

## Results (2026-12-21, TLC 2.19 from tla2tools v1.7.4)

| Hello | Goodbye | May lose opened events | `HelloFirst` | `NothingLost` | `Delivered` | `Settled` |
|---|---|---|---|---|---|---|
| `asBuilt` | `asBuilt` | none | **violated** | **violated** | **violated** | **violated** |
| `asBuilt` | `noPreempt` | none | **violated** | **violated** | **violated** | **violated** |
| `claimNoWait` | `lastWriter` | none | **violated** | **violated** | **violated** | **violated** |
| `demuxWaits` | `lastWriter` | none | holds | holds | holds | holds |
| `demuxWaits` | `lastWriter` | one peer | holds | holds | **violated** | **violated** |
| `gateSends` | `lastWriter` | none | holds | holds | **violated** | **violated** |
| `helloFirst` | `asBuilt` | none | holds | **violated** | **violated** | holds |
| `helloFirst` | `noPreempt` | none | holds | holds | holds | holds |
| `helloFirst` | `lastWriter` | none | holds | holds | holds | holds |
| `helloFirst` | `lastWriter` | one peer | holds | holds | holds | holds |
| `helloFirst` | `lastWriter` | either peer | holds | holds | holds | holds |

The shipped rows cover 351,494, 513,531 and 711,518 distinct states.

- **Both halves are needed.** `helloFirst` with the old goodbye still loses a message: the app chooses
  a link, the link is displaced, and the goodbye goes out first.
- **Waiting for the opened loop is not enough.** `demuxWaits` hangs as soon as one opened event is lost.
- **Claiming without waiting is not enough.** `claimNoWait` publishes while the other loop still has
  the hello in hand.
- **Making the app wait moves the hang.** Under `gateSends` a goodbye or a send can wait on an opened
  loop that is itself waiting for the app to read.

## What it leaves out

- **Failure.** No link fails, no write is refused or cancelled, and nothing redials. The rules for a
  refused hello, a refused send and a cancelled send are covered by `NwLinkWriteOrderTest` alone.
- **Both ends losing the opened event of one link.** Then neither says hello first, and that link never
  resolves, before the fix or after it.
- **The drain bound.** A send stuck for longer than the bound loses its message in the shipped code.
  The model has no clock, so its sends always finish.
- **The ordering hold.** Frames that arrive on the winner while the loser drains are held back in
  `NwSeam`. The model delivers them at once, and checks that a message arrives, not in what order.
- **What the transport does with a frame it has accepted.** The model's link is reliable until it is
  closed, and a close comes after everything written before it. Apple's cancel may discard a frame
  that was accepted and not yet sent.
- **More than one send at a time.** `NwLinkOrderLincheckTest` has two in flight on one link.
- **Learning a dialled endpoint** from an opened event that comes late.
