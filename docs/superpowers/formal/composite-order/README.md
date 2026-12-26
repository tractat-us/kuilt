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
- **A ply may take a `Hello` and lose it,** when nobody is listening at the far end yet.
- **A ply may refuse the sender's `Hello` or `Start`, and the sender may hear of that late.** Whatever it queues in between waits
  behind the refused frame, and asks for another try (#4557). Until something asks, the link waits, and the model calls that no fault.
- **Traffic to somebody else** raises the number that a new count begins at, and the sender may forget a link that has gone.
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
| `SafeButForLoss` | `Safe` without `NothingDropped` and `NothingStuck` |

## Results (2026-12-26, TLC 2.19 from tla2tools v1.7.4)

`design` holds in every scope of the first table, and fails in two others below it. `expected.txt` has every verdict.

| Scope | Calls | Links lost, links made | Withdrawn | Restarts | States |
|---|---|---|---|---|---|
| `small` | 2 | 0, 2 | 1 | none | 5,581 |
| `redial` | 2 | 1, 3 | 1 | none | 613,357 |
| `threeCalls` | 3 | 0, 2 | 1 | none | 16,911 |
| `twoCancels` | 2 | 0, 2 | 2 | none | 7,847 |
| `senderRestarts` | 2 | 0, 3 | 0 | sender | 163,274 |
| `receiverRestarts` | 2 | 0, 3 | 0 | receiver | 132,381 |
| `bothRestart` | 2 | 0, 3 | 0 | both | 854,683 |
| `others` | 2 | 0, 2 | 0 | none, and 2 frames to others | 17,805 |
| `asks` | 2 | 0, 3 | 0 | none, and 2 extra questions, from either end | 116,854 |
| `forgets` | 2 | 1, 3 | 0 | none, 1 frame to others, 1 link forgotten | 1,487,505 |
| `asksRedial` | 2 | 1, 3 | 0 | none, 1 extra question | 2,355,670 |
| `asksCancel` | 2 | 0, 3 | 1 | none, 2 extra questions | 349,350 |
| `asksARestart` | 2 | 0, 3 | 0 | sender, 1 extra question | 1,161,355 |
| `asksBRestart` | 2 | 0, 3 | 0 | receiver, 1 extra question | 1,230,696 |
| `othersARestart` | 2 | 0, 3 | 0 | sender, 1 frame to others | 652,546 |
| `othersBRestart` | 2 | 0, 3 | 0 | receiver, 1 frame to others | 512,429 |
| `restartsForgets` | 2 | 0, 3 | 0 | receiver, 1 frame to others, 1 link forgotten | 752,218 |
| `lostHello` | 2 | 0, 2 | 0 | none, 1 `Hello` lost, 2 extra questions | 634,623 |
| `lossBRestart` | 2 | 1, 3 | 0 | receiver | 3,169,210 |
| `refusedSlowly` | 2 | 0, 2 | 1 | none, 1 slow refusal | 39,529 |
| `refusedAsks` | 2 | 0, 2 | 0 | none, 2 slow refusals, 2 extra questions | 4,775,330 |
| `refusedRedial` | 2 | 1, 3 | 0 | none, 1 slow refusal | 1,800,244 |
| `wide` | 3 | 1, 3 | 2 | none | 4,074,653 |

**Two links lost in one run, or one and a restart of the sender, are too many (#4545).** `NothingDropped` and `NothingStuck` fail:

| Scope | Calls | Links lost, links made | Withdrawn | Restarts | `SafeButForLoss` holds over |
|---|---|---|---|---|---|
| `twoLosses` | 2 | 2, 3 | 0 | none | 4,619,472 states |
| `lossARestart` | 2 | 1, 3 | 0 | sender | 3,241,505 states |

The peer leaves a ply, comes back and leaves again, or restarts, before the composite hears of it. What it sent in between
is lost, and later frames may wait. `composite-order.md` admits both under *What it still loses*.

`run-tlc.sh --matrix` fails if a scope has no row for the design. `restartsForgets` was once in the script, unrun and with no
row, and the design of that day failed in it: `noRunInData` below.

Each variant takes out one rule, or lets a ply do worse. Each breaks something:

| Variant | Breaks | What went wrong |
|---|---|---|
| `noEcho` | `NothingDropped` | a link is used before the receiver has heard of it |
| `nameIsPly` | `NothingStuck`, `LinksComeUp` | a redialled link has its old name, and an old answer passes for a new one |
| `noRetry` | `LinksComeUp`, `NothingStuck` | the ply refuses one control frame, and nothing sends it again |
| `retryLost` | `LinksComeUp` | something asks for another try while the ply is still refusing, and that is forgotten (#4557) |
| `waitFromStart` | `NothingDropped` | the receiver has answered a link and does not yet wait for it |
| `noStart` | `NothingStuck` | the receiver waits for numbers that a new link will never carry |
| `startOnce` | `NothingStuck` | only the receiver saw the link replaced, and the sender does not start it again |
| `noMark` | `NothingStuck` | a frame is withdrawn from one link, and the receiver waits for it there |
| `noHighWater` | `NothingDropped` | the sender forgot the count and begins at 1 again, and the receiver takes new frames for old |
| `noFirst` | `NoWaitForTheSlow` | the count begins above 1, and the receiver waits on a link that has only said hello |
| `alwaysFirst` | `NothingDropped` | the sender forgot that it had sent before, and says that it had not |
| `askDrops` | `LinksComeUp` | a question from the far end takes the link out of use, and nothing brings it back |
| `noRunInData` | `Once`, `InOrder` | the receiver restarted, and hears one call twice: once as its dead run's, once as its own |
| `neverAsks` | `LinksComeUp` | the first `Hello` was lost, and nobody says another |
| `firstForAnyone` | `NothingDropped` | a `Start` for the old run is read by the new one |
| `noLock` | `NothingDropped` | two calls reach two links in opposite orders |
| `onePly` | `NothingStuck` | today's `sendTo`: a frame on one ply only holds up what follows |
| `newRunEndsOld` | `NothingDropped` | a new run on one link throws away what the old one left on another |
| `latestRunOnly` | `LiveRunAddressed` | a dead run's late answer makes it the one that is sent to |
| `forgetGone` | `NothingDropped` | the receiver forgets whose the link was, and the sender never saw it go |
| `ownListOnly` | `NothingDropped` | the receiver goes by its own copy of `peers`, which is late |
| `lateReads` | `NothingDropped` | the link's end is seen before its last frame is read |
| `unseenSwap` | `NothingStuckEver` | neither end saw the link replaced. The next message puts it right, so `Safe` holds |
| `swapOutOfOrder` | `NothingDropped` | the old link's last frames come after the new link's first |
| `swapOutOfOrderNamed` | `NothingDropped` | the same, and naming the link in each frame does not help |

### An old link's frames come late, and the sender has restarted (#4544)

The design hears a call twice then (`swapOutOfOrder senderRestarts`). One late frame is enough, and it may be a `Hello` or a
`Data` of the dead run. Three ways to hold it off, none of them in the design:

| Variant | The rule | Only a `Hello` comes late | Any frame comes late |
|---|---|---|---|
| `RefuseGone` | a run that was replaced on a link may not come back on it | `Once` and `LinksComeUp` fail | not run |
| `Challenge` | a link changes hands once the new run has said a name that we made after its first `Hello` | all four hold | `Once` fails |
| `OnlyNamed` | `Start` and `Data` name the link they were sent on, and any other link's are ignored | not run | all four hold |

The four are `Once`, `InOrder`, `NothingStuck` and `LinksComeUp`. `RefuseGone` is worse than the fault: if the dead run's
`Hello` comes second and was never heard before, it replaces the living run, which is then refused for good.

**What ran.** The table is `senderRestarts`, and the matrix has its rows. Run once and not in the matrix: `bothRestart`, for
`Challenge` with a late `Hello` (`Once`, `NothingStuck` and `LinksComeUp` hold) and for `OnlyNamed` with any frame late (`Once` and
`NothingStuck` hold). On a ply that keeps its order, `Safe` held for `Challenge` in nine scopes and for `OnlyNamed` in eight. **Not
run:** the scopes marked so in the table, and late frames with a lost link and a restart. Under all three rules `NothingDropped` still
fails on such a ply, since the late frame itself can come too late.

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

The matrix takes about six minutes with four runs at once (`JOBS=4 LIMIT=2400`). Neither Gradle nor CI runs it. A
`VIOLATED` run leaves its trace in the log under `OUT`.

## What it leaves out

- **A slow refusal at the receiver,** and one of a payload. The code is the same at both ends. A refused payload leaves its mark, as a
  withdrawn one does.
- **Another try for a link whose question already waits.** The code then queues nothing and only tries again. The model
  queues the question a second time. `PlyLinkTest` has both.
- **More than two lost links in one run,** and two with a restart.
- **An old link's frames late, together with a lost link and a restart.** They were run with a restart alone (#4544).
- **The limit of 16 held frames,** and the limits on links and lengths.
- **A hostile peer.**
- **Other peers,** but for their traffic.
- **A ply that never ends a dead link.** The model lets a frame wait there for ever, and calls that no fault.
- **When a call returns.** The rules here do not depend on it.
- **Today's counting.** That is measured on the code itself.
