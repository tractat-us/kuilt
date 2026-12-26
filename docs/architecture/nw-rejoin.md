# Coming back over `:kuilt-nw`: a link that only one phone knows is dead

A phone goes quiet for half a minute and then wakes. The others dropped it while it was away, and they
dial it again at once. The woken phone still believes in its old connection, so it turns the new one
away. It comes back and drops out again every few seconds, and messages are lost each time. This page
says why, and gives the rule that will let it back in at the first try (#4372).

> **Status: accepted 2026-12-26, then found unbuildable as written, the same day. Not built.** The rule
> stands. *Whose* count a hello carries is open again: see [§ Open](#open). How a seam sends, and what it does
> about a peer that stops reading, is in [`nw-send.md`](nw-send.md).

## Invariants

Accepted, for the rule below. None has an enforcer yet: each names the one in [§ Future](#future).

1. **Two peers that can reach each other end on one link, and stay on it.** Once either end has let a dead
   link go, both ends have each other in `peers` again in bounded time, and neither `peers` changes after
   that while the links are left alone. Enforcer: the conformance test of #4543, not built.
2. **Both ends choose the same link out of any two.** The choice uses only what both hellos on each link
   say. Enforcer: a type, not built: the rank of a link is a value made from its two hellos and nothing else.
3. **Two links dialled at the same moment are still settled by the nonce,** unless an end dropped some peer
   between writing its two hellos. Then both ends keep the later one. Enforcer: tests, the ones that call
   `FakeNwRadio.injectDoubleDial`, such as `NwPublishSwapWindowTest`.

## Current design

**What a person sees.** Two iPhones and a Mac in a room, 2026-12-25. One phone's process was frozen for 16
to 45 s and then woken. In three runs of six it then left the sender's `peers` and came back every 2 to 4 s.
In the worst run that happened six times in 14 s, and had not stopped when the run ended. One to four
broadcasts were missed each time. A phone that sent 12 bytes a second did it too, for about 3 s.

**The cause.** When two links join the same pair, both ends keep the one with the smaller *nonce*, a
random number that each link gets when it opens. That rule is for two links dialled at the same moment. It
never asks whether the older link still works.

1. The sender lets the frozen phone go. Its link is closed, and the frozen phone does not hear that.
2. The phone wakes. It still holds the old link as its live one.
3. The sender dials. To the woken phone that is a second link to a peer it already has. If the old link's
   nonce is the smaller, it keeps the old link and retires the new one: it says goodbye on it, waits
   2 s (`drainBound`) and closes it.
4. The sender sees its only link close, drops the phone from `peers`, and dials again. Back to step 3.

It ends when a new link happens to draw a smaller nonce, or when the woken phone finds the old link dead by
itself. Only a write can tell it: a link that carries nothing is never tested. The old link already won one
draw when the pair formed, so its nonce tends to be small. One in the lowest tenth takes ten dials on average.

## Future

### A count in the hello (#4372)

The rule is ruled. That the count is one for the whole seam is the recommendation, not yet ruled.

**The rule.** Each seam keeps one count: how many times it has dropped a peer from `peers`, whoever the peer
was. It writes the count in its hello on every link. A link's rank is the two counts in its hellos, added. Of
two links to one peer, both ends keep the one with the higher rank. If the ranks are equal, they keep the
smaller nonce, as today.

- **Why it works.** An end that has dropped the peer has given up every earlier link. Its next hello says
  so, with a higher count. The woken phone reads that hello and moves to the new link at once.
- **Both ends agree,** because each sees the same two hellos on each link.
- **A later link never ranks below an earlier one.** A seam's count only goes up, so each end's hello on the
  later link says at least what it said on the earlier one.
- **Two links dialled at the same moment have equal ranks,** if neither end dropped anyone between its two
  hellos. So the nonce decides, as it does today. If one did, both ends keep the later link.
- **A link opened before we last dropped the peer is still refused**, as it is today. Our hello on it has
  the old count. Without the refusal the rule fails: the model has the case.

**Why the count is the seam's, and not one for each peer.** The ruling of 2026-12-26 had a count for each
peer. That cannot be written. `NwSeam` writes its hello as soon as a link opens, and the end that accepted the
link does not know who dialled until it reads the dialler's hello. The dialler knows only a name, which can
turn out to be another peer. A count for the whole seam needs no reader. The other ways to close this gap,
and why each is worse, are under [§ Open](#open).

**An echo, for a restart.** The count starts at zero when an app starts again. The far end may still hold a
link from the earlier run, and may never find it dead. The restarted phone would then lose to that link once
for each drop of its earlier life. So each end remembers, for each peer, the highest count it has read from it.

- **An end that reads a hello with a lower count than that sends the higher one back,** in a small frame of
  its own, on that link. It cannot go in the hello, which is written before the reader is known.
- **A seam that reads an echo above its own count has forgotten something.** It sets its count to one more
  than the echo. Its next hello then outranks every link of its earlier life.
- **That costs one round, about 2 s.** The hello on the first link after the restart is already written. The
  far end may keep the dead link once. The next dial carries the new count and wins.
- **No clock is read, and no run is compared.** The far end is the memory: it says what it last heard.
- **The frame is rare.** It is sent only to a peer that seems to have started again.

**What a peer that lies can do.** An echo that is too low, or none, teaches nothing: the pair behaves as if
there were no echo. An echo that is too high raises the seam's one count, and that count is in the hello to
every peer. The count is 64 bits and stops at its top value. There the ranks are equal for every pair of
this seam, and the nonce decides again, as it does today. The other peers remember the top value and echo it
after a restart, so it lasts until they have gone too. With a count for each peer a lie touched only links to
the peer that lied. Here it can take the fix away from one seam. It cannot make things worse than today, and
a peer in the room can already claim any id in its hello. Not modelled.

**Two ends that both restart** hold no link to each other, so neither has a dead one to prefer. Both counts
start at zero and the first link stands. A hello of a dead run cannot arrive on a link of a new run: it
arrives on its own link, which the restarted end no longer has. If the far end reads it late, it only raises
what it echoes, and the restarted end moves its count past it. Argued, not modelled.

**What it costs.**

- **A wire change.** The hello grows by the count, 8 bytes. The echo is a new frame of 9 bytes, sent only to a
  peer that seems to have started again. `NW_WIRE_VERSION` goes from 1 to 2.
- **No waiting, at either end.** Each hello is written as the link opens, as today. No round trip is added,
  and no timer.
- **A flag day between builds.** A build reads only the hello version it knows, and closes a link that says
  another. So an old and a new build cannot form a room over `:kuilt-nw`. That is true of any change to the
  hello, #4481's included.
- **One more link change in a rare order.** If a dial made during a short gap arrives after both ends have
  settled on an older link, it outranks that link and both ends move to it. Nothing is lost by that: the
  queue moves with it, as for any replaced link.
- **The seam must remember** its one count, and for each peer the highest count read from it. The second is
  a bounded list, as `NwLossRecord` is. A peer that falls out of it gets no echo.
- **A drop of any peer makes the later of two dials win.** Two links dialled at the same moment were settled
  by the nonce. If an end drops some other peer between its two hellos, both ends keep the later link. They
  still agree, and nothing is lost by it.
- **One round after a restart,** when the far end still holds a link of the earlier run.

**What it loses, and what it no longer loses.**

- Still lost: what the sender had queued for the phone when it let it go, and what the woken phone finished
  writing into the dead link before the new one came. Both are losses `nw-send.md` already admits.
- No longer lost: the broadcasts sent while the phone was out of `peers` in each round, because there are no
  rounds. What the woken phone still had queued moves to the new link and is sent.
- **One round remains in one case.** Two links open as a pair forms. One dies before the second end has
  read a hello on it, and the first end has. Nobody has dropped anybody, so the ranks are equal and the dead
  link may win the nonce. The end without it is turned away once, drops its peer, and its next hello outranks
  the dead link. That is one round of about 2 s where today there is no limit.

- **Not covered: a dead link that both ends hold.** If a link dies while both ends have it as their live one, and
  neither writes on it, neither drops the other and nobody dials. That is so today. Only a write finds it.

**It also ends one of the two wrong orders in `nw-send.md`.** "An eviction that only the sender has made
can reorder" comes from the same choice: the receiver keeps the dead link and drains the new one. With the
count the receiver moves, and the order holds, at two links. The late hello stays, and is #4481's.

**Folds into:** `nw-send.md`, and the fabric page of the guide where it describes rejoining.

### What was checked

The TLA+ model in `docs/superpowers/formal/nw-link-loss` now lets an end hold a dead link for ever, and lets
a pair dial again without limit. Its `Rejoin` check says: in the end each end has the other on the same
link, and neither changes it again. Two peers, two links, one link that dies by itself.

| Rule | Settles (`Rejoin`) | Ends agree (`NoSplit`) | The phone case | Order, nothing lost twice or unexcused |
|---|---|---|---|---|
| The merged code | **no** | yes | reached in 9 steps | the order fails, as before |
| A number on every frame (#4481), nonce for the choice | **no** | yes | reached | holds |
| **The count in the hello** | **yes** | yes | never reached | holds |
| #4481 with the count | yes | yes | never reached | holds |
| No wire change: prefer the newer link if the older is silent | **no** | **no** | reached | the order fails |
| No wire change: let the kept link go too | yes | yes | reached once, then settles | the order fails, as before |

**A restart.** The model also lets the woken phone start again and forget everything, while the far end
holds its old link and never finds it dead. Each row asks whether the pair settles, and how many times the
far end keeps the dead link over a living one.

| Rule after a restart | Settles | Times the dead link is kept |
|---|---|---|
| The count alone | yes | once for each earlier drop of that peer: two in the model, which caps counts there |
| A run compared first, and the newer run has the higher number | yes | never |
| A run compared first, and the clock fell between the runs | **no** | every time, for ever |
| **The count and the echo** | **yes** | once |
| The count and the echo, and the far end lies in its echo | no verdict in 600 s; the ends still agree | as the count alone, at worst |

**When each end can know its reader.** The rows above let each end write a count for its reader as the link
opens. The model now withholds a count until its writer could know the reader. Phone case first, then the restart.

| How the count is told | Settles | Ends agree | Dead link kept | After a restart | Waiting |
|---|---|---|---|---|---|
| The ruled wire as the code could write it: the acceptor's hello has no count | **no** | yes | **yes** | never settles | none |
| A: the dialler at the open, the acceptor after reading it | yes | yes | never | no verdict; once at most | dialler: one round trip |
| A, and the dialler has the wrong peer | no verdict | **no** | **yes** | not run | |
| B: a second frame, always waited for | yes | yes | never | yes; once | both ends: one more frame each way |
| B2: waited for only between two links | **no** | yes | never | not run | |
| B2, a missing count read as lowest | yes | yes | **yes** | not run | |
| **C: one count for the seam** | **yes** | yes | never | yes; once | **none** |
| C, and a drop of a third peer | yes | yes | never | no verdict; once at most | none |

Not checked: three links with redials, two ends that both restart, a lying echo under C, a count at its top
value, a lost opened event under A, a third peer as more than one step that raises a count, frames from the
woken phone, and how long anything takes. The model's README has the list, and what it now assumes about timing.

### The one hello, for #4372, #4481 and #4546

Three proposals change `NwHello`. Together it would read, in this order:

| Field | Bytes | From | Meaning |
|---|---|---|---|
| version | 1 | today | the layout of what follows |
| id length, id | 4, then the id | today | who wrote the hello |
| nonce | 16 | today | settles two links of equal rank |
| count | 8 | #4372 | peers the writer has dropped, in this run of its seam |
| window | 4 | #4546 | bytes the writer will take before it reports, as `link-stall.md` says |
| run id | 16 | #4481 | random, fixed for the life of the seam; says only "same run or not" |

- **The run id is not used to choose a link.** #4481 needs one that never changes while a seam lives, so
  that frame numbers mean something. The count is the number that moves, and it has no such need. They are
  two fields, so the two do not clash.
- **Beside the hello:** #4372 adds the echo, a frame of one type byte and an 8-byte count. It takes type
  `0x05`, so that `0x04` stays free for the `Report` frame that `link-stall.md` gives #4546. #4481 adds a number to each data frame and
  a frame that marks a link going live.

**Built as separate changes.** Each one is its own step of `NW_WIRE_VERSION` and of `ProtocolVersion`, and
its own flag day. The fields are in the order above so that each step only adds to the end.

1. **#4372 first,** as protocol 22: the count in the hello, and the echo frame. It ends a fault seen on phones.
2. **#4546 next,** as protocol 23: the window and `Report`. Its report counts bytes.
3. **#4481 later,** if it is built: it changes every data frame, and it is put off until it has its own ruling. The report
   then names the highest frame number taken, as `link-stall.md` says, so that step changes `Report` too.

### The conformance test (#4543)

The test as the issue words it needs three things that no harness has today:

- **A way to kill a link at one end only.** A real socket that closes tells the far end. So a harness needs
  a link it can make silent: a fake binding, or a relay between the two ends that stops forwarding.
- **A way to fix the draw.** "Try both outcomes of any random choice" cannot be done from outside. Each
  harness has to offer the scenario twice: once with the dead link favoured and once with the new one.
  `NwLoom` takes a `Random`, so its harness can.
- **A clock it can move.** "In bounded time" is 2 s of drain and a redial with back-off for each round. On
  real time the test either waits too little or takes minutes.

Two of its wordings should change:

- **"It holds when the end that did not notice sends all the time"** is green on `main` already, given long
  enough: a write finds the dead link. Only the silent arm is red on `main`, and only with the dead link
  favoured.
- **"Neither `peers` changes again"** has to be asked after the pair has settled. One round is still
  allowed in the case above.

## Settled — don't reopen

Ruled by @keddie on 2026-12-26. Each line says whether it still holds after the gap found the same day.

- **The count in the hello chooses the link,** and the nonce decides only between equal ranks. Holds. Whose
  count it is, is open again.
- **The echo covers a restart. No clock is read.** Holds. Where the echo travels is open again: it cannot be
  a field of the hello.
- **One wire change each** for #4372 and #4546, in that order, each with a `ProtocolVersion` step. #4481
  waits. Holds.
- **No stopgap.** "Let the kept link go too" is not built first. Holds.

Rejected:

- **Prefer the newer link when the older one has been silent.** No wire change. Nothing on the wire keeps
  an idle link talking, so a healthy link is silent too. One end can judge the old link silent while the other
  does not. Then each retires the link the other lives on, and the model has them doing it for ever.
- **Probe the old link before turning the new one away.** A probe needs an answer, and protocol 1 has only
  hello, data and goodbye. So it is a wire change too, with a round trip and a timer that the count does
  not need.
- **Let the kept link go too, when the refused link ends with no goodbye from the far end.** No wire
  change, and it works with an old build at the other end. In a true double dial the far end retires the same
  link and says goodbye on it. If it never does, it is not on the link we kept. The model has this settling,
  in one round. Rejected as the fix because it always costs that round, about 2 s out of `peers`. It also
  drops what the woken phone had queued, and takes a far end that is merely slow for one that has gone.
- **Count every link let go, not only a dropped peer.** It also settles. But retiring the loser of a double
  dial raises the count too, so each later dial outranks a healthy link. The eviction count moves only
  when a peer was really lost. The seam's count shares a little of this: after a drop of any peer, a later dial
  outranks an earlier link. It differs in that settling a double dial does not itself raise it.
- **A run id that is compared before the counts.** An earlier draft of this page had it: the time the seam
  was made, with the newer run winning. If the phone's clock went back between two runs, the living run looks
  older than the dead one. Then the dead link wins every time. Today a new link can still draw a smaller
  nonce and end it. Here nothing would, until the far end found the old link dead. That is worse than
  today, and the model has it never settling.
- **A hello that also names the reader's newest run,** so that a living seam can move its run past a dead
  one. It works without a trusted clock. The echo does the same with one number in place of two, and leaves
  the run id still for #4481.
- **Correcting a link's rank in place from the echo,** to save the one round after a restart. Not checked. A
  hello read late could then outrank a newer link.
- **#4481's numbers alone.** They put frames in order whatever link they came on. They do not choose the
  link, so the phone still comes and goes.

## Open

1. **Whose count, and when is it told?** The ruling had a count for each peer, in the hello. The accepting
   end cannot write that. Recommended: **C, one count for the seam**, with the echo as a frame of its own. It is
   the only candidate with no wait and no new state for a link, and the model has it settling in every case run.
   Its costs are the last two under *What it costs*, and what a lying echo can now do.
   - **A: the dialler writes first, the acceptor answers.** The ruled wire, unchanged. The dialler waits a round
     trip on every link. It must guess whom it dials: with a wrong guess the model has the two ends choosing
     differently. If the first bytes come before the opened event, the dialler does not yet have even the guess.
     And a lost opened event at the dialler leaves a link on which nobody ever speaks, where today the
     acceptor's hello rescues it.
   - **B: the counts in a second frame, always waited for.** It works in the model. Every link waits for one
     more frame each way before it is published, and a link gains a state between "hello read" and "resolved".
   - **B2: wait only between two links.** It does not work. Each end can take a different link as its first.
     If one of those dies, its holder waits for ever for a count that cannot come. Reading a missing count as
     the lowest ends the wait and brings the phone case back.
2. **What a lying echo can do under C** is argued above, not modelled. With a count for each peer the model
   had the ends still choosing alike, and no verdict on settling.
3. Two ends that both restart are argued above, not modelled.
