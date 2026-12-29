# A model of links that fail, and the order of frames (TLA+)

Two phones are talking over two links, because both dialled. They agree to keep one. A message is
half-way out on the other, so that link is left to finish it. Then the link they kept dies. One phone
notices and dials again. The other has not noticed yet.

Which link is the live one now, and in what order do the frames on three links belong? The code answers
with a queue for each link, a hand-over of the queue, a hold at the receiver and four timers (#4368). A
review of the first version found three orders of events that it got wrong. This model tries every order. It
was used to choose the fixes, and it now has the merged code as a variant. It also has the design that comes next,
with one queue for each peer, and there it [found a late frame, which a new rule ends](#one-queue-for-each-peer-4572-2026-12-28).

`NwLinkLoss.tla` is a TLA+ model checked by TLC. Gradle never builds it and CI never runs it. It
searches everything within the limits below and proves nothing beyond them. The gates are
`MeshPeerQueueTest`, `MeshReplacedLinkTest`, `MeshLinkOrderTest` and `MeshOpeningLinkTest`, which run the shipped code.

It is a sibling of `nw-link-order`, not an extension. That model follows each coroutine through the
hello and the goodbye, and two links with no failure already cost it three million states. This one
takes the hello and the writer's turn as given, and spends its states on failure, redial and three
links.

## The code from 2026-12-25 until the shared mesh

`:kuilt-nw` had this from #4456 until it moved onto the shared mesh (#4572), and the test classes named `Nw…` here went with it. The variants are `mergedTwo`, `mergedLateTwo` and `mergedBoth`. It is
`liveWaits` with F1, the 30 s limit and `RefuseStale`:

- the live link's frames wait for every link that is draining, and the nonce orders only the draining links;
- only our own writer, or a frame in progress, extends the drain bound;
- an end refuses a link that was open when it last evicted the peer.

**What holds, at two links:** the two ends agree on one live link, every drain ends, every frame is delivered or
excused, none comes twice, and none is lost without an excuse.

**What fails:** two orders. `main` had both before #4368 too, and #4481 would end them with a number on every frame.

- **An eviction only the sender made** (`mergedTwo NoReorder`, 23 steps). It is the sequence under F2, below.
- **A hello read late** (`mergedLateTwo NoReorder`, 20 steps). No link has to fail for it.

With both left out, the order holds at two links and at three (`mergedBothTwo`, `mergedBoth`).

**That code and the model differ in two places.** The code keeps the place in the order of a live link it has lost,
which matters only once there is a fourth link. And after a first stall whose path broke, the code lets the peer back
at once, where the model refuses it after every stall. `NwReplacedLinkTest` has tests for both.

## One queue for each peer (#4572, 2026-12-28)

This is what runs now, as [`nw-send.md`](../../../architecture/nw-send.md#how-a-mesh-sends)
says. The `peer…` variants are that design, before any code. The queue belongs to the peer (`Queue = "peer"`). One writer
takes a frame and sends it on the link that is live by then. A replaced link is cut by the new rule. A link is used once
both `Open`s are through, and they carry what the link's rank is made of. In this model that is the drop count, which the code had at first.
[`link-rank/`](../link-rank/README.md) has the rule that took its place.

**What holds, at two links and at three (`peerTwo`, `peer`):** the order, no frame twice, and none lost without an excuse. At
two links, nothing follows a goodbye, no frame from before a drop is sent on after it, both ends agree on a link, and
every drain ends. A dead link that only one end knows of still keeps nobody out (`peerDeadOne`, `peerDeadTwo`), and a restart costs one
round as before (`peerRestartOne`).

### What had arrived on an older link comes first

A frame can have arrived on a link that is gone while the app has not read it yet. The mesh still delivers it (`Leftover`).
**The rule (`TailWaits`): newer links' frames from that peer wait until the app has the last frame that had arrived on the older
link,** however that link ended, and whether or not the peer left `peers` meanwhile. Only the receiver has to know it.

Without the rule two orders fail. The first was known; the model found the second, and the design had nothing for it:

- **A replaced link is cut** (`peerLeftCutTwo`, 24 steps). `MeshSeam.endDrain` describes it.
- **A live link is lost** (`peerLeftLiveTwo`, 25 steps):
  1. `a` sends all of `m1` on link 1, and `m2` is still queued. `m1` has arrived at `b`, whose app has not read it yet.
  2. Link 1 dies. `b` notices first and lets `a` go. `m1` stays in the buffer.
  3. Link 2 opens, and `a` sends `m2` on it.
  4. To `b`, link 2 is the only link, so `m2` waits for nothing. `b` delivers `[m2, m1]`.

The mesh does the second today, over any transport: in a throwaway test of `MeshSeam`, 1 to 5 went on a link that then failed and 6
to 8 on the next, and a slow app got 1, 2, 6, 3, 7, 4, 8, 5. `NwSeam` does not, as far as its code shows: one loop there reads
the bytes of every link in the order they came.

**With the rule** both orders hold, and nothing waits for ever if the app keeps reading (`NothingHeld`, two links). The model's hold has
no limit.

**One late frame was left: an `Open` read late** (`peerLateTwo`, 24 steps), the late hello of the merged code. The rows above leave it out:
`b` reads no frame while the `Open` of a link that `a` already uses is unread. That goes
for a lost link's frames too. Three links showed it: until `ReadTail` had that condition, `peer NoReorder` failed in 29 steps.

### A link that is still opening may have been first (#4572, 2026-12-29)

`a` has link 2 open first and writes `m1` there. Then it has link 1, which wins, and writes `m2`. `b` reads the `Open` of link 1 first, and its app gets
`[m2, m1]`. **The rule (`OpenWaits`): as `b` has the first frame of a link, its frames wait for every link on which `b` has written its `Open` and has not
read `a`'s.** The set is fixed at that moment. `peerOpenWaits…` have the rule, and the rank that the code has since #4842 (`Dedup = "trust"`).

| Variant | What it is | `NoReorder` |
|---|---|---|
| `peerTrustTwo` | the new rank, and no `Open` is read late | holds |
| `peerTrustLateTwo` | an `Open` may be read late, and nothing waits | **fails** |
| `peerOpenWaitsTwo` | the same, with the rule | holds |
| `peerOpenWaitsTimedTwo` | `b` may give up waiting at any time | **fails**: what is left after the 2 s |
| `peerOpenWaitsCountTwo` | the rule with the drop count in place of the rank | holds |
| `peerTrustLateDoubtTwo` | both ends dial over a healthy link, and nothing waits | **fails**, 24 steps |

**The rule does not need the rank.** With the set fixed as the link opened, `peerOpenWaitsCountTwo` failed in 24 steps.

Nothing waits for ever if every opening link opens or fails (`NothingHeld`), nor if `b` gives up. Nothing is lost or repeated by the wait.

**With three links the set must not be fixed as the link opens,** as #4875 had it at first (`OpenWaits = "opening"`). `a` has link 3. Link 1 opens at `b`, and
`b` writes its `Open` on link 2 after that. `a` says there that it trusts link 3, so link 2 gets no higher number than link 1, and may still have been before it.
A review of #4875 found this, by pruning the search towards it. The search of `peerOpenWaits` had seen 70 million states and nothing wrong, and had not got that deep:
TLC goes breadth first, and this needs 30 steps.

So these rows prune (`Prune`). They leave states out and add none. In all of them `b` has link 1 open before it writes on link 2. With `later`, `a` also has link 3 open before
it does, and link 2 open before link 1 and before its first frame. Each search below ran to its end.

| Variant | What it is | `NoReorder` |
|---|---|---|
| `peerOpenWaitsAtOpenThree` | the set fixed as the link opens, `later` | **fails**, 31 steps |
| `peerOpenWaitsThree` | the rule, pruned less (`late`) | holds, 16.4 million states |
| `peerOpenWaitsFailThree` | the rule, `later`, and any one link may fail | holds, 11.8 million states |
| `peerOpenWaitsCountThree` | the same with the drop count in place of the rank | holds, 2.4 million states |

The pruning fixes which of the three links is `a`'s first, its later one and the winner. The nonce follows a link's number, so the six orders are not alike. The
review of #4875 ran the other five in the same way, with one link that may fail: the rule holds in each, in 5.9 to 11.6 million states. They are not
in the matrix.

Outside of what these leave, there is no verdict with three links. `MeshCrossingDialsTest` runs two dials over a healthy link against the code.

### The rigs

Each breaks one rule of the design, and has to fail.

| Variant | The rule it breaks | What fails |
|---|---|---|
| `peerLinkQueueTwo` | The queue is the peer's. Here it goes with its link. | `NothingLost` |
| `peerNoResendTwo` | A frame whose last piece was not offered is sent again. | `NothingLost` |
| `peerResendLastTwo` | A frame whose last piece was offered is not. | `NoDup` |
| `peerNoWaitTwo` | The writer finishes the frame in hand before it takes the next. | `NoReorder` |
| `peerOldFramesTwo` | The queue ends with the peer's place in `peers`. | `NoOldFrames` |
| `peerEarlyByeTwo` | The goodbye waits for the frame in hand. | `ByeLast`, `NoReorder`, `NothingLost` |
| `peerSplitChoiceTwo` | Choosing a link and marking it in use are one step. | `ByeLast`, `NoReorder`, `NothingLost` |
| `peerCutAtSwapTwo` | The 2 s start once everything is reported. Here they start at the swap, as in a mesh today. | `NothingLost` |
| `peerCloseNowTwo` | A link with both goodbyes through still waits for the reports. Here it closes at once, as in a mesh today. | `NothingLost` |
| `peerDrainsFree` | Of two draining links, the newer waits for the older. Here it does not, as in a mesh today. Three links. | `NoReorder` |
| `peerTailStuckTwo` | The last frame of an older link lets the newer ones go. Here it does not. | `NothingHeld`, `Accounted` |
| `peerDeadNonceOne` | The drop count chooses the link. Here only the nonce does. | `Rejoin`, `NoDeadKept` |
| `peerDeadFirstOne` | Every link waits for its `Open`. Here a first link does not. | `Rejoin` |

**Two rigs show less than they seem to.** `peerCutAtSwapTwo` and `peerCloseNowTwo` fail because they end a link as if nothing could be lost by it, when
something can. The same cut is allowed at any moment if it is called `window`, and with that name both rows hold (tried in the review of #4757). So
they show that the quiet cut and the close need their conditions. They do not show that the design loses fewer frames than a mesh today. That takes
time, and so tests on virtual time.

**`peerCloseNowTwo` decides how to read one sentence.** The design gives a replaced link its own clock while something on it is
unreported, and says nothing of a goodbye that is already in. The variants take that to mean that the link stays. If it is closed on the
two goodbyes alone, and the close drops what is on its way, as it can on Apple's binding, a whole frame is lost.
The goodbyes need not even cross. With the wait, `byeClose` is no longer reached at all.

**What these variants add to the picture:**

| In the model | In the design |
|---|---|
| `WriterTake` | the writer takes a frame, chooses the live link and marks it in use |
| `PeerForget` | a link ends. The frame in hand goes back to the front, or the peer's queue and writer end |
| `Unread` | something of `a`'s is unreported. The model lets `a` know the moment `b` has read it, which only makes a cut come sooner |
| `CutQuiet` | 2 s with everything reported and no goodbye |
| `CutLate` | 10 s without a report or a piece, or 30 s in all |
| `CloseA` | both goodbyes are through, and everything is reported |
| `ReadTail` | the app gets a frame that had arrived on a link `b` has let go |

A frame that a link is in the middle of when its peer is let go is finished by the link itself, as `PacedConnection` does. It
is excused as `lastLink`, and may still arrive.

### An end that dials although it lists the peer (#4572, 2026-12-28)

A link dies and neither end notices. Then one of them dials all the same: a phone that wakes, say, or an app that comes back to the front. Until
now no variant had that. `Open` waits until an end has no live link, and `Rejoin` is content with two ends that sit on one dead link. So `Doubt` lets an
end dial while it lists the peer, and `OnLive` asks that both ends end on a link that is alive.

**The rule (`DoubtCounts`): such an end counts a drop before it dials.** It does not let the peer go.

| Variant | What it is | `OnLive` |
|---|---|---|
| `peerDoubtNeverOne` | nobody dials, as on nw | **fails**: both sit on the dead link. Only a write finds it |
| `peerDoubtTieOne` | it dials and counts nothing | **fails**, 26 steps |
| `peerDoubtOne` | it dials and counts a drop | holds |
| `peerDoubtWrongOne` | the same, and each end also dials over a healthy link once | holds |

**Without the rule** (`peerDoubtTieOne`) the counts are equal. If the dead link has the smaller nonce, both ends drain the healthy new one and close it. The next dial
goes the same way. The model draws from two nonces, so it shows that nothing bounds the rounds. A real dial draws a new one each time.

**What was tried against the rule:**

- **An end that is wrong,** and dials over a healthy link. The pair settles, the order holds and nothing is lost without an excuse (`peerDoubtWrongOne`, `peerDoubtTwo`).
  The old link is replaced, so what was unread there can be cut with it, as with any replaced link (`lost:window`).
- **Both ends dial at once,** each with a drop counted. That takes three links: the old one and two new ones. The two new ones tie, the nonce
  chooses, and both ends choose alike, over a healthy link (`peerDoubtBoth`) and over a dead one (`peerDoubtBothDead`).
  What is asked there is `Agree`: if any link is alive in the end, both are on it. `OnLive` asks for more than three links can give. Each opens
  once, so all three can be used up while the pair still forms, before anybody has a dead link to doubt. TLC finds that end in 26 steps.
- **An end that dials over a healthy link time and again** never settles (`peerDoubtStormOne`), since each new link wins. Without the rule the smallest nonce ends that
  (`peerDoubtStormTieOne`). **So the rule needs its second half: such a dial has a reason, and there is one for each reason.** That cannot come from the mesh. It is
  for the fabric to keep, and `nw-send.md` says how.

The 2 s for the drained link are a matter of time, and not modelled, as below. With three links the order was run
with nothing dead (`peerDoubtBothTwo`). With a dead link they were run with one frame, so not for the order.

**Not modelled here:**

- **Which clock cut a link.** Time is abstract, so 2 s, 10 s and 30 s are steps that may happen whenever their condition
  holds. That a slow link is not cut in the middle of a frame needs a test on virtual time.
- **The 2 s for a link that is probably dead** (`nw-send.md`, *When a replaced link is cut*). It needs no variant of its own. In `CutLate`, `a` may
  cut a replaced link at any moment while something on it is unreported, and nothing there asks how long that has been or what the far end
  said. So every cut that the rule makes is one that these rows have already tried. `MeshReplacedLinkTest` has the 2 s, and what a cut
  can lose when the far end doubts a link that is healthy (`aHealthyLinkWhoseAppPausesLosesOneWindowAtMost`).
- **How much a cut loses.** `window` excuses any frame not yet read. That it is 256 KiB at most is `PACED`'s to keep.
- **`sendTo` beside `broadcast`:** the wait for the transport, the cancelled frame that leaves the queue, and the turns of
  senders that wait for room. Nor `flush`, `close` and the 4 MiB.
- **The hold's 256 frames.** Here it has no limit. What a full one does is in
  [`nw-send.md`](../../../architecture/nw-send.md#what-had-arrived-on-an-older-link-comes-first). It is a matter of time, so tests of the mesh on virtual
  time are to cover it, in the PR that builds the rule: a slow app with frames of 1 KiB and of 100 bytes, where nobody is cut and the order holds; an app that stops with the hold
  full, where the far end does cut; and the most the hold can keep.
- **The back-off at the second stall.** An end may refuse its peer after any stall, which covers it for safety. How soon a
  phone is back is not checked.
- **Data from `b` to `a`,** more than one peer, a third frame, and a second failure. `ByeLast`, agreement and the dead link at three
  links. `NothingHeld` at three links.

## A link that only one end knows is dead (#4372, 2026-12-26)

Two iPhones did what the model could not show. One was frozen, the other let its link go and dialled again, and
the woken phone kept the dead link and turned each new one away. Two things hid it here. Every end was sure to
learn of a dead link, and each link opened once, so a pair that cut and redialled for ever ran out of links and
read as agreement. The `silent…` variants take both away:

- **`Silent`: an end may never learn of a link that died by itself.** It is sure to learn only if it still has
  something to write there, as the stall timer would find. A link that the far end cut is still heard of.
- **`Redial`: a link that both ends have forgotten may open again**, any number of times, with the same nonce.
- **`Prompt`: no end loses a race for ever.** A hello is read before a drain bound or the 30 s limit runs out, a
  close that the far end made is heard before the next dial, and a hello or a drain bound that is possible time
  and again happens. Without these the checker finds pairs that redial for ever only because one end is always
  a moment late. Those are not #4372, and no rule tried here ends them.

**`Rejoin`, in plain words: in the end each end has the other on the same link, and neither changes it again.**
A pair that cuts and redials for ever fails it. So does one end left on a link that the other has given up.

**The merged code fails it** (`silentMergedOne Rejoin`). `NoDeadKept` shows the cause in 9 steps:

1. Link 1 opens, and both ends take it as their live link. It dies. `a` notices, and drops `b`. `b` does not.
2. Link 2 opens. `a` has no other link and takes it.
3. `b` compares link 2 with link 1, keeps link 1 for its smaller nonce, and retires link 2.

From there `b` says goodbye on link 2 and closes it when the drain bound runs out. `a` drops `b`, dials, and
the pair is at step 2 again. The model tries every draw of nonces, so it shows that nothing bounds the rounds.
It cannot say how likely each round is.

**What each rule does:**

| Rule | Variant | `Rejoin` | `NoDeadKept` | `NoSplit` | Order and losses, two frames |
|---|---|---|---|---|---|
| The merged code | `silentMerged` | **fails** | reached | holds | `NoReorder` fails, as in `mergedTwo` |
| (a) Counts in the hello, `f1wire` | `silentF1wire` | holds | never | holds | all hold |
| Counts for the dedup, merged hold | `silentCount` | holds | never | holds | all hold |
| Counts of every link let go | `silentLinks` | holds | never | holds | all hold |
| (b) #4481, nonce for the dedup | `silentNumMark` | **fails** | reached | holds | all hold |
| #4481 with the counts | `silentNumCount` | holds | never | holds | all hold |
| (c) The newer link if the older is silent | `silentQuiet` | **fails** | reached | **fails** | `NoReorder` fails |
| (c) Let the kept link go too | `silentCutBoth` | holds | reached once | holds | `NoReorder` fails, as merged |

- **The counts end it with no round at all.** `a`'s hello on link 2 has a count one higher, so `b` moves to
  link 2. They also end the reorder after an eviction that only the sender made (`silentCountTwo NoReorder`),
  which is that same choice of link.
- **The counts need the refusal of a stale link.** Without it an end takes a link whose hello it wrote before
  it dropped the peer, with the old count, and the dead link may win once more (`silentNumCountNoRefuseOne`).
  #4481 as first modelled had dropped that refusal.
- **One round stays under every rule** (`NoDeadFirst`). Two links open as the pair forms, and one dies when
  only one end has read a hello on it. Nobody has dropped anybody, so the counts are equal and the nonce may
  keep the dead link. The other end is turned away once, drops its peer, and its next hello has the higher count.
- **#4481's numbers do not choose a link.** The order holds, and the pair still never settles.
- **"Silent" cannot be agreed on.** Nothing keeps an idle link talking, so one end may judge a healthy link
  silent while the other does not. Each then retires the link the other lives on (`NoSplit`, 7 steps).
- **"Let the kept link go too" settles, after one round.** In a true double dial the far end retires the same
  link and says goodbye on it. A refused link that ends with no goodbye means the far end is not on the link we
  kept. It costs a frame unread on the kept link if the far end was only slow (`lost:suspect`).

### A restart, and the echo (2026-12-26)

The `restart…` variants let `b` start again: it forgets every link, its counts and what it had read. `a` keeps
`b`'s old link and never learns that it died. The restart is the only failure in these rows (`MaxFail = 0`), so
that a second dead link does not hide what the restart does. Two checks count the damage: `NoRound` says `a`
never keeps a link of the dead run over an open link of the living one, and `OneRound` says it does so at most
once.

| Rule | Variant | `Rejoin` | `NoRound` | `OneRound` |
|---|---|---|---|---|
| The counts alone | `restartCountOne` | holds | reached, 7 steps | **fails**, 13 steps |
| A run number ranked first, the new run higher | `restartRisesOne` | holds | holds | holds |
| A run number ranked first, the new run lower | `restartFellOne` | **fails** | reached | **fails** |
| The counts and the echo | `restartEchoOne` | holds | reached | holds |
| The echo, and `a` may echo a wrong number | `restartEchoLieOne` | no verdict | reached | **fails** |

- **The counts alone lose once for each earlier drop.** `b`'s old hello had a count of up to two, the most the
  model keeps apart, and `b` now says zero. `a` keeps the dead link until `b` has dropped `a` that often again.
- **A run number that fell never settles.** The dead link outranks every new one, whatever the counts and the
  nonces. Only finding the old link dead would end it, and here nothing does. A wall clock that went back
  between two runs gives this row. It is worse than the merged code, where a new nonce can still win.
- **The echo: each hello also says the highest count its writer has read from its reader** (`Echo`). `b` reads
  an echo above its own count and sets its count one past it. The hello on that link was written before, so
  `a` may keep the dead link once. `b`'s next hello outranks it. No clock is read.
- **A hello of the dead run that `a` reads late** only raises what `a` echoes. `OneRound` still holds.
- **Without a restart the echo changes nothing** (`silentEchoOne`: the same 25 187 states as `silentCountOne`).
- **A lying echo** (`Lie`: zero, the truth, or one more than any count) can bring back the rounds of the
  counts alone, by echoing too low. The ends still never choose differently (`NoSplit`). Whether the
  pair always settles under a lie got no verdict in 600 s, with or without the restart (`silentEchoLieOne`).

### When each end can know its reader (2026-12-26, later)

**The rows above take for granted something the code does not have.** `Open` gives each end its count for the
other peer at the step the link opens. In `NwSeam` a hello is written as soon as a link opens, and the end
that accepted the link does not know who dialled until it reads the dialler's hello. So it cannot write a
count, or an echo, for that peer. What the model gives an end at `Open`, and where the code has it:

| The model at `Open` | The code |
|---|---|
| Both ends have the link | Each end has it from its own opened event, or from the first bytes. See *What it leaves out* |
| The link's nonce, the same at both ends | Each end draws its own. The shared value exists once the other's hello is read, and the model compares it only then |
| `mgen`, for the stale refusal | Not needed at the open: `NwLossRecord.wasOpen` asks at resolve time, by link |
| `mgen`, as **the count in the hello** | **Missing at the acceptor.** `NwConnectionOpened.endpoint` is null there |
| `mecho`, the echo | **Missing at the acceptor**, the same way |
| The dialler knows whom it dials | A guess. `NwEndpoint.id` is the peer's id only when the TXT record resolved, and a name can resolve to another peer. If the first bytes come before the opened event, the hello is written before the dialler has the endpoint at all |
| `lrun`, a run number | Known: it belongs to the seam. Used only by the rejected `Run` rows |

`Tell` says when a count is written, and so who can know it. `open` is the rows above. A count that an end has
not read is below every count (`Low`).

| `Tell` | What it is | Phone case: `Rejoin`, `NoDeadKept`, `NoSplit` | Restart: `Rejoin`, `OneRound` |
|---|---|---|---|
| `blind` | the accepted wire, as the code could write it: the acceptor's hello has no count | **fails**, reached, holds | **fails**, **fails** |
| `dialFirst` | A: the dialler at the open, the acceptor after reading it | holds, never, holds | no verdict, holds |
| `dialFirst`, `Guess` | A, and the dialler is wrong about whom it dials | no verdict, reached, **fails** | not run |
| `second`, `wait` | B: counts in a second frame, always waited for | holds, never, holds | holds, holds |
| `second`, `first` | B2: waited for only between two links | **fails**, never, holds | not run |
| `second`, `low` | B2, and a count not read is the lowest | holds, reached, holds | not run |
| `seam` | C: one count for the seam, at the open | holds, never, holds | holds, holds |
| `seam`, `Third` | C, and one drop of a third peer | holds, never, holds | no verdict, holds |
| `late` | D: C's count, read at the open and sent in a second frame with the echo, always waited for | holds, never, holds | holds, holds |
| `late`, `Third` | D, and one drop of a third peer | holds, never, holds | not run, holds |

- **The accepted page's wire fails as the code could build it** (`tellBlindOne`, 9 steps). The phone dialled
  the old link, so only the phone's count is on it. The sender dials the new one, so only the sender's count is
  on that. The two ranks are counts of different ends and say nothing about which link is newer. The model
  reads a missing count as below every count, which is a pair with some drops behind it, as the frozen phones
  had. After a restart the echo is never told, because the restarted end is the one that dials.
- **A works when the dialler knows its reader, and not when it guesses wrong.** With a wrong count the two ends
  choose differently (`tellDialFirstGuessOne NoSplit`, 15 steps). A lost opened event at the dialler is not
  modelled here: `nw-link-order` has it (`OpenedLossy`). Under A nobody then writes a hello, for ever.
- **B works, and costs every link a wait.** A link resolves only when the far end's second frame is read.
- **B2 does not work.** Two links open. Each end reads a different hello first and takes that link at once, as
  its only one. One of them dies. The end on the dead link now waits for a count on it that cannot come, and
  never resolves the living link (`tellSecondFirstOne Rejoin`, 17 steps). Reading a missing count as the lowest
  ends the wait, and brings the phone case back for a round (`tellSecondLowOne NoDeadKept`).
- **C works, with nothing to wait for.** The count is the seam's: how many peers it has dropped, whoever they
  were. A hello can say that before its writer knows the reader. A count never falls while a seam lives, so a
  link opened later never ranks below an earlier one.
- **A drop of a third peer** makes the later of two dials win at both ends alike, where the nonce chose before.
  The pair still settles, and both ends still choose alike (`tellSeamThirdOne`).
- **C's echo is a frame of its own,** since the hello is written before the reader is known. An end that reads
  a hello with a count below one it has read from that peer before sends the higher count back. The peer moves
  its count past it. One round after a restart, as before (`restartSeamOne`). Without the echo it is one round
  for each earlier drop (`restartSeamNoEchoOne`).

- **D works too** (2026-12-27). It is for [`link-layer.md`](../../../architecture/link-layer.md), a proposal, where every link has a
  second frame anyway. The echo needs no frame of its own there. With `Prompt` off the second frame may be written at
  any time after the open, as when a host takes seconds to admit a link. The dead link is then still never
  kept, and the ends still choose alike (`tellLateSlowOne`). Settling was not asked without `Prompt`: pairs that are
  always a moment late redial for ever there under every rule.

**New assumptions in these rows.** With `Prompt`, a count that can be written is written before the next dial,
refusal, resolve or noticed death (`WriteDue`), and `a` reads no drain bound out while its echo is unread.
Without the first, A and B redial for ever only because each count is written just after its link was refused.
A dead link that can never resolve is let go: the code has no timer for that, but there a new dial takes a
new link, and the model has only two.

## What it found on the way (2026-12-24, TLC 2.19 from tla2tools v1.7.4)

"As first reviewed" is the code before the review's findings were fixed. The variants are `reviewed`, `reviewedTwo` and
`reviewedCapTwo`. F1 and F2 are the two fixes proposed then: F1 for the drain bound, F2 for the order.

- **Each of the review's three findings turns a check red in the code as first reviewed.** H1, a retired link that hears
  heartbeats is never closed: `Agree` and `DrainsEnd`, 12 steps. H2, the nonce order is false after an
  eviction: `NoReorder`, 24 steps with three links. H3, a mutant that does not re-point the hand-over
  chain: `NothingLost`, 12 steps.
- **F1 is sound here.** With the drain bound extended only by our own writer or by a frame the far end is
  part-way through, every drain ends and the two ends agree on one live link, at two links.
- **F2 is not, when it counts each end's own evictions.** Only the sender may have evicted. Then the
  receiver still holds the dead link as its live one, and ranks the new link by nonce alone:
  1. `a` sends `m1` on link 1, all of it. Link 1 dies. `a` notices, and evicts `b`.
  2. `b` has not noticed. It is still reading `m1` out of its buffers.
  3. Link 2 opens, with the larger nonce. `a` has no other link, publishes `b` on it, and sends `m2`.
  4. `b` compares link 2 with link 1, keeps link 1, and drains link 2. To `b` both are of one generation,
     so link 2 is the older, and `m2` is delivered at once. `m1` waits for link 2's tail.
  5. `b` delivers `[m2, m1]`.

  No rule that `b` applies by itself can tell this from the ordinary case, a sender that used link 2
  first and then moved to link 1: `b` sees the same hellos and the same frames on the same links in both.
- **The smallest rule that holds: carry the count in the hello.** Each end writes its eviction count in
  its hello. A link's rank is the sum of the two counts, then the nonce, for the dedup and for the hold.
  Both ends see both numbers, so they agree. An end refuses a link whose own hello it wrote before it last
  evicted the peer. `f1wire` holds at two links, and at three for `NoReorder` and `NothingLost`. Without the refusal it does not
  (`f1wireNoRefuse`). It changes the hello, so it costs a `ProtocolVersion`.
- **A reorder with no failure at all.** The code as first reviewed has it, and so does the merged code. The receiver arms its hold when *it* deduplicates. The
  sender may have moved on before that (`lateHello`, 20 steps):
  1. `a` reads `b`'s hello on link 2 first, publishes `b` there, and starts `m1` on it.
  2. `a` reads the hello on link 1, moves to it, finishes `m1` on link 2 and sends `m2` on link 1.
  3. `b` has read `a`'s hello on link 1 only. It reads `m2` and delivers it: it knows of no other link.
  4. `b` reads the hello on link 2, then `m1`. It delivers `[m2, m1]`.

  It needs link 2's first bytes to reach `b` after link 1's later ones, so a retransmission on one link.
  The same happens across an eviction, with the dead link's frames still in `b`'s buffers. One fix was
  tried and fails: a link's writer waits for the far end's goodbye on the link it replaced, or for that
  link to go (`WaitBye`). The drain bound can cut the old link first, and `b` still reads what it had
  buffered. Nothing tried here closes it. It is in the model only where `LateHello` is on, so that the
  other rows are not all red for this one reason.
- **F1 turns a frame held for ever into a reorder.** As first reviewed, with two links, the F2 sequence above ends
  with `m1` held behind a drain that never ends (`reviewedCapTwo Accounted`). F1 ends the drain, and the
  hold lets `m1` go, behind `m2` (`f1Two NoReorder`).

## The last two candidates (2026-12-25)

Both were run with F1 and the 30 s limit on. The first was merged. The second is the proposal in #4481.

### `liveWaits`: no wire change (merged)

The live link's frames wait for every draining link, as before #4368, and the nonce orders only the
draining links among themselves.

- **It removes H2 only together with one local rule: an end refuses a link it created before it last
  evicted the peer** (`RefuseStale`). With both, and no eviction that only one end has made, `NoReorder`
  holds at three links (`mergedBoth`). The nonce order with the same rule does not
  (`nonceBothRefuse`, 25 steps), so the change of hold is needed too.
- **Without the refusal a third order stays** (`liveWaitsBothTwo`, 24 steps), and the order before
  #4368 has it too (`mainBothTwo`):
  1. Links 1 and 2 are open. `b` reads `a`'s hello on both, keeps link 1, drains link 2 and says goodbye
     on it. `a` has read `b`'s hello on link 1 only, and sent `m1` there.
  2. Link 1 dies. Both ends notice and evict. `b` still holds `m1` behind link 2's tail.
  3. `a` now reads `b`'s hello on link 2. It has no other link, publishes `b` there and sends `m2`.
  4. To `b`, link 2 is a draining link, so `m2` is delivered at once. `b` delivers `[m2, m1]`.
- **Cutting the draining links at an eviction is not a substitute** (`liveWaitsBothCuts`, `nonceBothCuts`).
- **It adds nothing new.** `DrainsEnd`, `Agree`, `Accounted`, `NoDup` and `NothingLost` hold at two links
  (`mergedTwo`). The case the nonce rule was made for, a winner replaced while an older link
  drains, stays right. The order before #4368 (`main`) gets it wrong (`mainBoth`, 22 steps, no failure).
- **It leaves the two orders that `main` got wrong before #4368 as well**: an eviction only the sender has made
  (`mergedTwo NoReorder`, 23 steps), and a hello read late (`mergedLateTwo NoReorder`).

The `…Both…` rows leave out every state where one end has evicted more often than the other. That
filter can block a redial for ever, so those rows are safety checks only.

### `numbered`: a number on every frame (proposed in #4481)

`a` numbers each frame for this peer, and keeps counting across links and evictions. A frame sent again
keeps its number. `b` delivers in number order and drops a number at or below the last one delivered.
A frame above a gap is held while some link might still bring the gap.

- **It holds at two links, late hellos included**: `NoReorder`, `NoDup`, `NothingLost`, `DrainsEnd`,
  `Agree` and `Accounted` (`numMarkLateTwo`). Both open reorders go.
- **At three links it did not finish.** `numMark NoReorder` and `numMarkLate NoReorder` had found nothing
  in 14 million states, to depth 26, when they were stopped. That is no verdict, and they are not in
  `expected.txt`.
- **When a gap counts as lost.** A link's numbers only rise. So a link can no longer bring the gap once
  `b` has forgotten it, has read its goodbye, or has read a number on it at or above the gap. The gap is
  lost when that is true of every link `b` knows. A dead link that `b` has not noticed keeps the frame
  held until `b` does notice.
- **An idle link needs a word from the sender, or a timer.** A live link that has carried nothing could
  still bring anything. `StartMark`: as a link becomes `a`'s live one, `a` first writes the lowest number
  that may still come on it. `GapBound`: `b` lets the held frame go after a time. The timer costs a new
  loss, `gapLost`: a frame that was only late is dropped when it arrives (`numBoundTwo`, 21 steps). It
  can never reorder or duplicate.
- **Evictions do not strand a gap.** The numbers `a` dropped at its eviction never come, and `b` gives
  them up by the rule above. `b` keeps its count for the sender's run of the seam, not for the
  membership, so its own eviction of `a` changes nothing.
- **A frame whose last piece was handed over can be sent again** (`ResendLast`): the copy is dropped.
  `lost:lastPiece` is no longer reached (`numMarkResendTwo`). The other losses stay, because they are of
  frames the sender has finished with: `lastLink`, `linkDied`, `byeClose`, `drainBound`, `cap`.
- **What it replaces.** `OrderingHold` and the nonce as an order of frames. Not the nonce as the dedup's
  choice of link, and not the hand-over's wait for the old link: the gap rule leans on each link's
  numbers rising, and a frame sent again behind newer ones would break that.

### The two beside each other

| | `liveWaits` + `RefuseStale` (merged) | `f1wire` (counts in the hello) | `numbered` + `StartMark` |
|---|---|---|---|
| H2, both ends evicted | closed | closed | closed |
| A link one end retired, taken up by the other after an eviction | closed | closed | closed |
| An eviction only the sender made | open, as before #4368 | closed | closed |
| A hello read late | open, as before #4368 | open | closed |
| `lastPiece` | stays | stays | goes, with `ResendLast` |
| On the wire | nothing | a count in each hello | an id in each hello, a number on each data frame, one small frame as a link goes live |

## The checks

| Check | Kind | Says |
|---|---|---|
| `NoReorder` | invariant | `b` never delivers a later frame before an earlier one |
| `NoDup` | invariant | `b` never delivers a frame twice |
| `NothingLost` | invariant | a frame that is gone and not delivered has one of the excuses below |
| `lost:<excuse>` | invariant | no frame is lost with that excuse. **VIOLATED is the wanted result**: the loss is reached |
| `DrainsEnd` | liveness | in the end no link is being drained |
| `Agree` | liveness | in the end, if any link is up, both ends have it as their live link |
| `Accounted` | liveness | in the end every frame `a` queued is delivered or excused: no sender waits for ever |
| `ByeLast` | invariant | nothing follows `a`'s goodbye on a link (`peer…`) |
| `NoOldFrames` | invariant | no frame from before `a` let `b` go is sent on after it (`peer…`) |
| `NothingHeld` | liveness | in the end no frame that arrived is still waiting for the app (`peer…`) |
| `Rejoin` | liveness | in the end each end has the other on the same link, and neither changes it again |
| `OnLive` | liveness | the same, and that link is alive |
| `NoDeadKept` | invariant | no end retires the link the other lives on, to keep a dead link both once lived on |
| `NoDeadFirst` | invariant | the same, where the dead link is one that only this end ever read a hello on |
| `NoSplit` | invariant | the ends never choose differently between the same two open links |
| `NoRound` | invariant | after a restart, `a` never keeps a link of the dead run over an open link of the living one |
| `OneRound` | invariant | it does so at most once |

The excuses are the losses `docs/architecture/nw-send.md` admits, one tag each:

| Excuse | The admitted loss |
|---|---|
| `lastLink` | queued, or part-written, when the peer's last link went |
| `lastPiece` | its last piece had been handed to a replaced link that then died |
| `linkDied` | handed to a link that had failed, or unread when the far end learnt of the failure |
| `byeClose` | unread when the far end closed after the goodbyes: goodbyes that cross |
| `drainBound` | unread on a retired link that was cut after a silent pause |
| `cap` | a finished frame unread on a link cut off at the 30 s limit |
| `refused` | handed to a link that the far end then refused, having let the peer go while it was opening. The merged code has it too |
| `window` | `peer…` only: unread on a replaced link that was cut. It takes the place of `drainBound` and `cap` |
| `gapLost` | `numbered` with `GapBound` only: it arrived after `b` had given its number up. **Not in `nw-send.md`** |
| `orphanDrain` | part-written on a draining link that outlived its peer's eviction, and then went. **Not in `nw-send.md`** |
| `suspect` | `cutBoth` only: unread on the kept link when it was let go for the refused link's missing goodbye. **Not in `nw-send.md`** |

**Fairness.** The liveness checks assume that every step but a link's failure happens if it stays
possible. So each end does learn that a dead link is dead, timers that may run out do, and the loom
redials while a peer is missing. The `silent…` variants take the first of those away, and add what `Prompt`
says above.

## Running it

Nothing is installed. Download the pinned TLA+ tools into scratch and run the script:

```bash
gh release download v1.7.4 -R tlaplus/tlaplus -p tla2tools.jar -D "$SCRATCH"
shasum -a 256 "$SCRATCH/tla2tools.jar"
# 936a262061c914694dfd669a543be24573c45d5aa0ff20a8b96b23d01e050e88

export TLA2TOOLS=$SCRATCH/tla2tools.jar OUT=$SCRATCH/tlc JAVA_HOME=<a JDK 11 or later>
docs/superpowers/formal/nw-link-loss/run-tlc.sh mergedTwo Agree    # one check of one variant
docs/superpowers/formal/nw-link-loss/run-tlc.sh --matrix           # every row of expected.txt
```

The matrix compares each verdict with `expected.txt`, and exits 1 if one differs. A failure that stops
failing is a difference too. `VARIANTS="mergedTwo f1wireTwo"` limits it to those variants. Each run has
two workers, and its log, with any counterexample, is in `$OUT/<variant>-<check>/log`. The 103 two-link
rows, H2 and H3 took about 4 minutes with `JOBS=3` on a loaded 16-core laptop. A three-link row that
holds takes several minutes: see `expected.txt`. `TIMEOUT`, in seconds, fences one run, and a run that does
not finish prints `ERROR`. The 75 `silent…` rows took about 20 minutes with `JOBS=2`, and those 193 rows about 40. With
the `peer…` rows there were 330. They took 36 minutes with `JOBS=6`, on a machine busy with other work. The `peerDoubt…` rows came after that.
Those with three links took up to 50 minutes on the same machine, and need a `TIMEOUT` to match.

The new constants leave the older variants as they were: `mergedTwo`, `f1wireTwo`, `numMarkTwo` and `reviewedCapTwo`
reach the same number of states as before them. After the first three of the four of #4572, the 40 rows that hold in ten older variants do too. After `Doubt` and `DoubtCounts`, 69 rows of older two-link variants gave the verdicts that they gave before.
After `OpenWaits` and `trust`, all 296 rows with one or two links outside `silent…One` were as expected, in 40 minutes with `JOBS=6`.

## The scene

- **Two peers and up to three links.** A link's number is its nonce. Links open in any order, while
  either end is missing the other. Only `peerDoubt…` has dials at other times. `…Two` variants have two links.
- **`a` sends two frames of two pieces each. `b` only reads.** So the hand-over and the stall are `a`'s,
  and the hold is `b`'s. Both ends deduplicate, drain and say goodbye.
- **Heartbeats are not frames.** An end hears them on a link for as long as the link is up and is the
  far end's live one.
- **One link may fail by itself.** Each end learns of it in its own step, or never reads what was in
  flight. Cutting a link is a failure the other end learns of in the same way.
- **Time is abstract.** A timer is a step that may happen whenever its condition holds.

| Action | Code |
|---|---|
| `Open`, `LinkDie` | `NwLoom`'s dial and redial; the network |
| `Redoubt` | none yet: a dial to a peer that is still listed (#4572) |
| `Notice` | `connectionClosedLoop`, a `Closed` state, the path grace, or `letGoStalled`, which also refuses the peer |
| `ResolveOk`, `ResolveRefuse`, `MoveTo` | `resolveIdentity`, and `NwOutbox.moveTo` on its replace arm |
| `Remove` | `forgetConnLocked` and `NwOutbox.end`, `evictPeerLocked`, `settleDrain` and `releaseOrderingHold` |
| `Offer`, `Take`, `Piece`, `Finish` | `sendTo`; `NwOutbox.next`, `startPiece` with `handOver`, and `finished` |
| `CapCut` | `limitHoldBack` and `letGoOverdue` |
| `ByeA`, `ByeB`, `ReadByeA`, `ReadBye` | `writeGoodbye`, and `processFrame`'s goodbye arm with `endDrain` |
| `ReadData` | `demuxChunk` and `stageInboundData`, with `OrderingHold.mustWait` |
| `DrainExpire` | `awaitDrainBound` running out |
| `BackOffOver` | `refuseLocked`'s timer |

### The variants

| Constant | Values |
|---|---|
| `Drain` | `anyHeard`, as first reviewed: anything heard restarts the drain bound. `f1`, merged: only our writer, or a frame in progress |
| `Hold` | `nonce`: as first reviewed. `genLocal`: F2, each end's own eviction count, then the nonce. `genWire`: both ends' counts from the hellos |
| | `ranked`: #4572. As `liveWaits`, but the counts and then the nonce order the draining links |
| | `liveWaits`: merged. `main`: before #4368. `numbered`: #4481. See *The last two candidates* |
| `StartMark`, `GapBound`, `ResendLast` | options of `numbered` |
| `OneSided` | `FALSE` leaves out states where one end has evicted more often than the other |
| `Cap` | the 30 s limit on a replaced link. `reviewed` is a38d9adab9, without it; `reviewedCapTwo` is 8d49f2c36e |
| `Mutant` | `dropChain`: H3. The others are under *The rigs* |
| `RefuseStale` | merged: refuse a link whose own hello predates the eviction |
| `EvictCuts` | not merged: an end that evicts the peer cuts its draining links before it takes a new one |
| `LateHello` | `b` may read data on one link before the hello on another that `a` has used |
| `WaitBye` | a link's writer waits for the far end's goodbye on each link it replaced |
| `Stalls` | a dead live link may be found by the stall timer, with its back-off |
| `Silent`, `Redial`, `Prompt` | #4372: see *A link that only one end knows is dead* |
| `Restarts` | `b` may start again once, and forget everything. `a` never learns that `b`'s old links died |
| `Run` | a run number ranked before the counts. `rises`: the new run has the higher one. `fell`: the lower |
| `Tell`, `Late`, `Guess`, `Third` | when a count is written, and who can know it: see *When each end can know its reader* |
| `Echo`, `Lie` | each hello says the highest count read from its reader; `Lie`: `a` may say another number |
| `Queue`, `CloseWaits`, `Leftover`, `TailWaits` | #4572: see *One queue for each peer*. `run-tlc.sh` gives them to the variants that do not name them |
| `OpenWaits` | whether a link's frames wait for the links that are still opening. `data`: as its first frame comes. `opening`: as it opens. `timed`: as `data`, and `b` may give up at any time |
| `Prune` | what a search with three links leaves out, to get deep: see [above](#a-link-that-is-still-opening-may-have-been-first-4572-2026-12-29) |
| `Doubt`, `DoubtCounts` | whether an end may dial while it lists the peer: `dead`, over a dead link it has not noticed; `once`, and over a healthy one once for each end; `always`. And whether it counts a drop first |
| `Dedup` | which link the duplicate-dial rule keeps. `asHold`: the nonce, or the counts under `genWire`. `count`: the counts, whatever the hold. `links`: counts of every link let go. `quiet`, `cutBoth`: the two rules with no wire change. `trust`: `LinkRank`, as in the code since #4842 |

## What it leaves out

- **The hello and the writer's turn.** `nw-link-order` has those. Here a link is published in one step.
- **Data from `b` to `a`.** So no case where both ends hand a queue over at once, and "cutting off an old
  link also ends the other direction" is not checked.
- **A peer that stops reading on a live link.** The stall timer fires only on a dead link, and only in
  the two-link variants. The doubling of the back-off is not modelled.
- **The 256-frame limit of the hold**, a seam that closes, and a sender that gives up waiting for room.
- **How long anything takes.** "The last piece is not begun in the final `stallBound`" and "a cut-off can
  come from 20 s on" are one step here: a replaced link that holds back its winner may be cut at any
  moment before its last piece is handed over.
- **A fourth link, a second failure, a third frame.** The three-link rows run without the stall timer.
- **Liveness at three links,** outside `peerDoubtBoth…`. `Agree`, `DrainsEnd` and `Accounted` were run at two.
- **`b` learning of a link late.** A link is known to both ends from the step it opens. With `numbered`,
  a frame on a link `b` has not heard of yet could be given up as a gap, and dropped when it comes.
- **Whether a redial ever succeeds, outside the `silent…` variants.** There, with every link spent the model
  stops, so a pair that cuts and redials for ever would read as agreement.
- **In the `silent…` variants:** three links, the stall timer and its back-off, and any liveness check with two
  frames. The 600 s fence did not allow them. A redial draws a nonce it has had before.
- **Counts far apart.** With redials the counts would grow for ever, so a count more than two behind is
  treated as two behind.
- **In the `restart…` variants:** a restart of `a`, so two ends that both restart; a second failure; two
  frames; and a count at its top value. Only `b` acts on an echo.
- **In the `tell…` variants:** a third peer as a peer. Its drop is one step that raises a count, once in a run.
  A lying echo, which under `seam` would raise the count for every peer. A lost opened event. Three links.
  Whether a wrong guess under A ever settles, whether A settles after a restart, and the restart with a third
  peer's drop, got no verdict in 600 s.
- **A dead link that both ends hold and neither writes on,** outside the `peerDoubt…` variants. `Rejoin` passes it: nobody is missing anybody.
  Only a write finds it, or a dial.
- **How likely a round is.** The model tries every draw of nonces and has no odds.
