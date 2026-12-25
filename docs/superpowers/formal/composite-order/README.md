# Two links to one friend, and which frames arrive

A composite sends each message down every path it has to a peer. The peer keeps the first copy and throws
the others away. This TLA+ model asks whether a message can be lost, repeated, put out of order or held back
when paths die, come back, stall, and learn of each other late (#4518).

The design is [`composite-order.md`](../../../architecture/composite-order.md).

## What is modelled

- **One sender and one receiver, with two plies.** The handshake runs both ways. Data goes one way.
- **Each end has its own name for a link,** and its own copy of whom the ply lists. It learns of a loss or a new
  link in its own time.
- **A lost link keeps any part of what was on it.** That part had been delivered and not yet read.
- **Anything may stay unread for ever.** That is a stalled ply, a slow handshake, or an answer that never comes.
- **A call may be withdrawn from some of its links,** by a cancelled caller or a ply that refused it.
- **Either device may restart** under the same id, on the same ply, while frames from before are still about.
- **Overlapping calls** are calls in turn, because each takes its number and its place on every link under one
  lock. `noLock` takes that away.

| Property | Says |
|---|---|
| `Once` | no message is heard twice |
| `InOrder` | one run's messages are heard in the order they were sent |
| `NothingDropped` | what a ply brings is heard, or held until it can be |
| `NothingStuck` | with every frame accounted for, nothing is held back |
| `NoWaitForTheSlow` | a ply that has carried everything holds nothing up, whatever the other does |
| `LinksComeUp` | a live link ends up in use |
| `LiveRunAddressed` | a send reaches the run that is alive, if there is a usable link to it |
| `Safe` | all seven |

## Results (2026-12-25, TLC 2.19 from tla2tools v1.7.4)

`design` holds in every scope. `expected.txt` has every verdict.

| Scope | Calls | Links lost, links made | Withdrawn | Restarts | States |
|---|---|---|---|---|---|
| `small` | 2 | 0, 2 | 1 | none | 5,581 |
| `redial` | 2 | 1, 3 | 1 | none | 612,149 |
| `threeCalls` | 3 | 0, 2 | 1 | none | 16,911 |
| `twoCancels` | 2 | 0, 2 | 2 | none | 7,847 |
| `senderRestarts` | 2 | 0, 3 | 0 | sender | 163,274 |
| `receiverRestarts` | 2 | 0, 3 | 0 | receiver | 131,000 |
| `bothRestart` | 2 | 0, 3 | 0 | both | 850,162 |
| `wide`, not in the matrix | 3 | 1, 3 | 2 | none | 4,061,445 |

Each variant takes out one rule, or lets a ply do worse. All but `noRunInData` break something:

| Variant | Breaks | What went wrong |
|---|---|---|
| `noEcho` | `NothingDropped` | a link is used before the receiver has heard of it |
| `nameIsPly` | `NothingStuck`, `LinksComeUp` | a redialled link has its old name, and an old answer passes for a new one |
| `noRetry` | `LinksComeUp`, `NothingStuck` | the ply refuses one control frame, and nothing sends it again |
| `waitFromStart` | `NothingDropped` | the receiver has answered a link and does not yet wait for it |
| `noStart` | `NothingStuck` | the receiver waits for numbers that a new link will never carry |
| `startOnce` | `NothingStuck` | only the receiver saw the link replaced, and the sender does not start it again |
| `noMark` | `NothingStuck` | a frame is withdrawn from one link, and the receiver waits for it there |
| `noHighWater` | `NothingDropped` | the count begins at 1 again, and the receiver takes new frames for old |
| `noLock` | `NothingDropped` | two calls reach two links in opposite orders |
| `onePly` | `NothingStuck` | today's `sendTo`: a frame on one ply only holds up what follows |
| `newRunEndsOld` | `NothingDropped` | a new run on one link throws away what the old one left on another |
| `latestRunOnly` | `LiveRunAddressed` | a dead run's late answer makes it the one that is sent to |
| `forgetGone` | `NothingDropped` | the receiver forgets whose the link was, and the sender never saw it go |
| `ownListOnly` | `NothingDropped` | the receiver goes by its own copy of `peers`, which is late |
| `noRunInData` | nothing | the handshake already does this job |
| `lateReads` | `NothingDropped` | the link's end is seen before its last frame is read |
| `unseenSwap` | `NothingStuckEver` | neither end saw the link replaced. The next message puts it right, so `Safe` holds |
| `swapOutOfOrder` | `NothingDropped` | the old link's last frames come after the new link's first |
| `swapOutOfOrderNamed` | `NothingDropped` | the same, and naming the link in each frame does not help |

`holds` means none within the scope, not a proof.

## Running it

```bash
gh release download v1.7.4 -R tlaplus/tlaplus -p tla2tools.jar -D "$SCRATCH"
shasum -a 256 "$SCRATCH/tla2tools.jar"
# 936a262061c914694dfd669a543be24573c45d5aa0ff20a8b96b23d01e050e88

export TLA2TOOLS=$SCRATCH/tla2tools.jar OUT=$SCRATCH/tlc JAVA_HOME=<a JDK 11 or later>
docs/superpowers/formal/composite-order/run-tlc.sh noEcho redial NothingDropped
docs/superpowers/formal/composite-order/run-tlc.sh --matrix
```

The matrix takes about two minutes with three runs at once (`JOBS=3`). Neither Gradle nor CI runs it. A
`VIOLATED` run leaves its trace in the log under `OUT`.

## What it leaves out

- **The limit of 16 held frames,** and the limits on links and lengths.
- **A hostile peer.**
- **Other peers.** Their traffic only raises the number that a new count begins at.
- **A ply that never ends a dead link.** The model lets a frame wait there for ever, and calls that no fault.
- **When a call returns.** Every rule here holds whichever way that is settled.
- **Today's counting.** `CompositeSequenceTest` measures that on the code itself.
