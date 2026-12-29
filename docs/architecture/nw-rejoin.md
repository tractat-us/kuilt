# Coming back over `:kuilt-nw`: a link that only one phone knows is dead

A phone goes quiet for half a minute and then wakes. The others dropped it while it was away, and they
dial it again at once. The woken phone still believes in its old connection. It used to turn the new one
away, so it came back and dropped out again every few seconds, and messages were lost each time. This page
gives the rule that lets it back in at the first try (#4372), and says why it was needed.

> **Status: built, as protocol 22.** Two iPhones have [run it](#on-real-iphones-measured). What was ruled is under
> [§ Settled](#settled--dont-reopen). How a seam sends, and what it does about a peer that stops reading, is in
> [`nw-send.md`](nw-send.md).

## Invariants

1. **Two peers that can reach each other end on one link, and stay on it.** Once either end has let a dead
   link go, both ends have each other in `peers` again in bounded time, and neither `peers` changes after
   that while the links are left alone. Enforcers: `NwDeadLinkChoiceTest`, and
   `MeshConformanceSuite.aLinkThatOneEndKnowsIsDead`, which asks it of every mesh (#4543). On nw both run on virtual time.
2. **Both ends choose the same link out of any two.** The choice uses only what both hellos on each link
   say. Enforcer: a type, `NwLinkRank`, which is made from the two hellos and nothing else.
3. **Two links dialled at the same moment are still settled by the nonce,** unless an end dropped some peer
   between writing its two hellos. Then both ends keep the later one. Enforcer: tests, `NwDeadLinkChoiceTest` for
   both halves, and the others that call `FakeNwRadio.injectDoubleDial`.
4. **A seam's count never goes down, and never wraps.** Enforcer: a type, `NwDropCount`, for the sums and the top
   value. That only a drop or an echo raises it is review: `evictPeerLocked` and the echo's arm in `processFrame`.

## Current design

**The rule.** Each seam keeps one count: how many times it has dropped a peer from `peers`, whoever the peer
was. It writes the count in its hello on every link. A link's rank is the two counts in its hellos, added. Of
two links to one peer, both ends keep the one with the higher rank. If the ranks are equal, they keep the
smaller nonce. `NwLinkRank` is that choice, and `NwDropCount` is the count.

- **Why it works.** An end that has dropped the peer has given up every earlier link. Its next hello says
  so, with a higher count. The woken phone reads that hello and moves to the new link at once.
- **Both ends agree,** because each sees the same two hellos on each link.
- **A later link never ranks below an earlier one.** A seam's count only goes up, so each end's hello on the
  later link says at least what it said on the earlier one.
- **Two links dialled at the same moment have equal ranks,** if neither end dropped anyone between its two
  hellos. So the nonce decides. If one did, both ends keep the later link.
- **A link opened before we last dropped the peer is still refused**, as before (`NwLossRecord`). Our hello on it has
  the old count. Without the refusal the rule fails: the model has the case.

**Why the count is the seam's, and not one for each peer.** The ruling of 2026-12-26 had a count for each
peer. That cannot be written, and it was ruled again the same day. `NwSeam` writes its hello as soon as a link opens, and the end that accepted the
link does not know who dialled until it reads the dialler's hello. The dialler knows only a name, which can
turn out to be another peer. A count for the whole seam needs no reader. The other ways to close this gap,
and why each is worse, are under [§ Settled](#settled--dont-reopen).

**An echo, for a restart.** The count starts at zero when an app starts again. The far end may still hold a
link from the earlier run, and may never find it dead. The restarted phone would then lose to that link once
for each drop of its earlier life. So each end remembers, for each peer, the highest count it has read from it.

- **An end that reads a hello with a lower count than that sends the higher one back,** in a small frame of
  its own, on that link. It cannot go in the hello, which is written before the reader is known. The link's writer
  sends it next, so it is ahead of the goodbye if the link is turned away.
- **Not on a link that is refused outright.** One opened before we last dropped the peer, or by a peer let go for a
  stall, is disconnected with nothing more written. We have just dropped that peer, so it has no older link here to
  lose to. It hears the count on its next link.
- **A seam that reads an echo above its own count has forgotten something.** It sets its count to one more
  than the echo. Its next hello then outranks every link of its earlier life.
- **That costs one round, about 2 s.** The hello on the first link after the restart is already written. The
  far end may keep the dead link once. The next dial carries the new count and wins.
- **No clock is read, and no run is compared.** The far end is the memory: it says what it last heard.
- **The frame is rare.** It is sent only to a peer that seems to have started again.

**An echo that makes no sense costs nothing.** One before any hello is passed over. One that is not above our count, or
comes twice, or comes on a link that is draining, changes nothing or says what is true. The link stays up. An echo of
the wrong width, or with a negative count, is a bad frame, and closes the link as any other does.

**What a peer that lies can do.** An echo that is too low, or none, teaches nothing: the pair behaves as if
there were no echo. An echo that is too high raises the seam's one count, and that count is in the hello to
every peer. The count is 64 bits and stops at its top value. There the ranks are equal for every pair of
this seam, and the nonce decides again, as it did before the count. The other peers remember the top value and echo it
after a restart, so it lasts until they have gone too. With a count for each peer a lie touched only links to
the peer that lied. Here it can take the fix away from one seam. It cannot make things worse than they were, and
a peer in the room can already claim any id in its hello. Not modelled:
`NwDeadLinkChoiceTest.anEchoOfTheTopValueLeavesTheNonceToDecide` is the evidence.

**Two ends that both restart** hold no link to each other, so neither has a dead one to prefer. Both counts
start at zero and the first link stands. A hello of a dead run cannot arrive on a link of a new run: it
arrives on its own link, which the restarted end no longer has. If the far end reads it late, that dead link has the
higher count, so the far end moves to it and the living link is let go. The echo behind that hello puts the far end
past the dead link, so the next dial wins. If the link died before the echo came, it takes two dials. Not modelled:
the tests of a peer that starts again in `NwDeadLinkChoiceTest` are the evidence.

**What it costs.**

- **A wire change.** The hello grows by the count, 8 bytes. The echo is a new frame of 9 bytes, sent only to a
  peer that seems to have started again. `NW_WIRE_VERSION` went from 1 to 2.
- **No waiting, at either end.** Each hello is written as the link opens, as today. No round trip is added,
  and no timer.
- **A flag day between builds.** A build reads only the hello version it knows, and closes a link that says
  another. So an old and a new build cannot form a room over `:kuilt-nw`. That is true of any change to the
  hello, #4481's included.
- **One more link change in a rare order.** If a dial made during a short gap arrives after both ends have
  settled on an older link, it outranks that link and both ends move to it. Nothing is lost by that: the
  queue moves with it, as for any replaced link.
- **The seam remembers** its one count, and for each peer the highest count read from it. The second is
  `NwCountsRead`, which holds the last 1024 peers heard from. A peer that falls out of it gets no echo.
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
  the dead link. That is one round of about 2 s where there used to be no limit.
- **And in one more, seen once on a phone (#4563).** A phone that is refused after a stall may have read our hello before
  we closed the link. It then holds a link that we have given up, with the same count as our next one. If the nonce
  favours the refused link, that costs one round.
- **Not covered: a dead link that both ends hold.** If a link dies while both ends have it as their live one, and
  neither writes on it, neither drops the other and nobody dials. That was so before too. Only a write finds it.
- **If an end dials all the same, the ranks are equal,** and the dead link may win the nonce, time and again. `NwLoom` does so in one case, and once: a phone
  that was only dialled does not know the other's endpoint yet, and dials it although it lists the peer. **On the shared mesh an end that dials a peer it
  still lists says that it doubts the old link** (`Mesh.addLink`, `redialOf`), so that the new link wins. `:kuilt-nw` has it once it is on that mesh.
  [`nw-send.md`](nw-send.md#4572-step-5-kuilt-nw-moves-onto-the-shared-mesh) has the rule and what it costs.

**It also ended one of two wrong orders.** When only the sender had dropped the peer, the receiver used to keep the
dead link and drain the new one, so newer frames came first. Now it moves, and holds the new link's frames for the
old one's tail (`theOrderHoldsWhenOnlyTheSenderHasNoticed`). The other wrong order, a late hello, is still there: `nw-send.md`
has it, and it is #4481's.

### What was checked

The TLA+ model in `docs/superpowers/formal/nw-link-loss` now lets an end hold a dead link for ever, and lets
a pair dial again without limit. Its `Rejoin` check says: in the end each end has the other on the same
link, and neither changes it again. Two peers, two links, one link that dies by itself.

| Rule | Settles (`Rejoin`) | Ends agree (`NoSplit`) | The phone case | Order, nothing lost twice or unexcused |
|---|---|---|---|---|
| The nonce alone, as it was | **no** | yes | reached in 9 steps | the order fails, as before |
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

Not checked in the model: three links with redials, two ends that both restart, a lying echo under C, a count at its top
value, a lost opened event under A, a third peer as more than one step that raises a count, frames from the
woken phone, and how long anything takes. The model's README has the list, and what it now assumes about timing.

### On real iPhones, measured

An iPhone XS (iOS 18.7) and an iPhone 17 Pro, with a Mac as the third peer, all on one Wi-Fi network, 2026-12-26.
One phone broadcast 64 KiB ten times a second. The other's process was frozen for 16 s and then woken, 13 times.
`spike/stalled-reader.sh` runs it again.

| What the woken phone did about its dead link | Runs | Back in the sender's `peers` |
|---|---|---|
| Still held it when the new link came, and the nonce favoured the dead one | 4 | at once, and stayed |
| Still held it, and the nonce favoured the new one | 4 | at once, and stayed |
| Had found it dead by itself | 5 | at once. In four it stayed, and in one it left once more, for less than 0.1 s, and missed one broadcast (#4563) |

The first row is the fault this page is about: before the count, each of those would have gone round again. "At once" is from
when the sender's back-off for the stall ended, so the phone was back between 4 and 11 s after it woke. While the back-off
ran, a phone that dialled first came and went in its own `peers`, as [`nw-send.md`](nw-send.md) says. The Mac missed no
broadcast in any run. No phone restarted its app in these runs, so the echo has not been seen on a phone.

### What it was like before

**What a person saw.** Two iPhones and a Mac in a room, 2026-12-25. One phone's process was frozen for 16
to 45 s and then woken. In three runs of six it then left the sender's `peers` and came back every 2 to 4 s.
In the worst run that happened six times in 14 s, and had not stopped when the run ended. One to four
broadcasts were missed each time. A phone that sent 12 bytes a second did it too, for about 3 s.

**The cause.** When two links joined the same pair, both ends kept the one with the smaller *nonce*, a
random number that each link gets when it opens. That rule is for two links dialled at the same moment. It
never asked whether the older link still worked.

1. The sender lets the frozen phone go. Its link is closed, and the frozen phone does not hear that.
2. The phone wakes. It still holds the old link as its live one.
3. The sender dials. To the woken phone that is a second link to a peer it already has. If the old link's
   nonce is the smaller, it keeps the old link and retires the new one: it says goodbye on it, waits
   2 s (`drainBound`) and closes it.
4. The sender sees its only link close, drops the phone from `peers`, and dials again. Back to step 3.

It ends when a new link happens to draw a smaller nonce, or when the woken phone finds the old link dead by
itself. Only a write can tell it: a link that carries nothing is never tested. The old link already won one
draw when the pair formed, so its nonce tends to be small. One in the lowest tenth takes ten dials on average.

### The conformance test (#4543)

`MeshConformanceSuite.aLinkThatOneEndKnowsIsDead` asks every mesh for invariant 1. The answers of the other fabrics are in
[`link-layer.md`](link-layer.md#current-design). It differs from the issue's wording in two places:

- **"It holds when the end that did not notice sends all the time"** was green before #4372 too, given long
  enough: a write finds the dead link. In the suite the dead link swallows what is written to it, so both arms are red
  for a fabric that has the fault, and only with the dead link favoured.
- **"Neither `peers` changes again"** is asked after the pair has settled. One round is still
  allowed in the case above.

## Future

### The rest of the hello, for #4546 and #4481

> **Changed 2026-12-27 (#4572):** [`link-layer.md`](link-layer.md) moves the choice into a second frame, for every
> mesh. There an end says how it stands with the one peer that it has reached, so the count and the echo go. Every other mesh is built that way, and `:kuilt-nw` is still to move. It says why option B's reason for rejection, under *Settled*, no longer holds.

Two more proposals change `NwHello`. With both it would read, in this order:

| Field | Bytes | From | Meaning |
|---|---|---|---|
| version | 1 | built | the layout of what follows |
| id length, id | 4, then the id | built | who wrote the hello |
| nonce | 16 | built | settles two links of equal rank |
| count | 8 | #4372, built | peers the writer has dropped, in this run of its seam |
| window | 4 | #4546 | bytes the writer will take before it reports, as [`link-stall.md`](link-stall.md) says |
| run id | 16 | #4481 | random, fixed for the life of the seam; says only "same run or not" |

- **The run id is not used to choose a link.** #4481 needs one that never changes while a seam lives, so
  that frame numbers mean something. The count is the number that moves, and it has no such need. They are
  two fields, so the two do not clash.
- **Beside the hello:** the echo of #4372 is type `0x05`, and `0x04` is free for the `Report` frame that `link-stall.md` gives #4546. #4481 adds a number to each data frame and
  a frame that marks a link going live.

**Built as separate changes.** Each one is its own step of `NW_WIRE_VERSION` and of `ProtocolVersion`, and
its own flag day. The fields are in the order above so that each step only adds to the end.

1. **#4372 is built,** as protocol 22: the count in the hello, and the echo frame.
2. **#4546 next,** as protocol 23: the window and `Report`. Its report counts bytes.
3. **#4481 later,** if it is built: it changes every data frame, and it is put off until it has its own ruling. The report
   then names the highest frame number taken, as `link-stall.md` says, so that step changes `Report` too.

## Settled — don't reopen

Ruled by @keddie on 2026-12-26:

- **The count in the hello chooses the link,** and the nonce decides only between equal ranks.
- **The count is one for the whole seam,** and not one for each peer.
- **The echo covers a restart. No clock is read.** It is a frame of its own, sent only to a peer that seems to
  have started again.
- **One wire change each** for #4372 and #4546, in that order, each with a `ProtocolVersion` step. #4481
  waits.
- **No stopgap.** "Let the kept link go too" is not built first: it would be a second rule to keep right for
  a short time.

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
- **A count for each peer.** The end that accepts a link writes its hello before it can know whose count to write.
  Three ways round that were tried:
  - **A: the dialler writes first, the acceptor answers.** The wire as first ruled, unchanged. The dialler waits a round
    trip on every link. It must guess whom it dials: with a wrong guess the model has the two ends choosing
    differently. If the first bytes come before the opened event, the dialler does not yet have even the guess.
    And a lost opened event at the dialler leaves a link on which nobody ever speaks, where today the
    acceptor's hello rescues it.
  - **B: the counts in a second frame, always waited for.** It works in the model. Every link waits for one
    more frame each way before it is published, and a link gains a state between "hello read" and "resolved".
  - **B2: wait only between two links.** It does not work. Each end can take a different link as its first.
    If one of those dies, its holder waits for ever for a count that cannot come. Reading a missing count as
    the lowest ends the wait and brings the phone case back.

## Open

- **A restart together with a drop of a third peer** has no verdict from the model on settling in 600 s. With three real
  seams the dead link is kept once at most, whichever end drops the third peer, and before, during or after the restart
  (`NwDeadLinkChoiceTest`).
