# Coming back over `:kuilt-nw`: a link that only one phone knows is dead

A phone goes quiet for half a minute and then wakes. The others dropped it while it was away, and they
dial it again at once. The woken phone still believes in its old connection. It used to turn the new one
away, so it came back and dropped out again every few seconds, and messages were lost each time. This page
gives the rule that lets it back in at the first try (#4372), and says why it was needed.

> **Status: built, and the shared mesh has the rule now (#4572).** `:kuilt-nw` had one of its own from protocol 22 until it moved onto that mesh.
> What was ruled then is under [§ Settled](#settled--dont-reopen). How a seam sends, and what it does about a peer that stops reading, is in
> [`nw-send.md`](nw-send.md).

## Invariants

1. **Two peers that can reach each other end on one link, and stay on it.** Once either end has let a dead
   link go, both ends have each other in `peers` again in bounded time, and neither `peers` changes after
   that while the links are left alone. Enforcer: `MeshConformanceSuite.aLinkThatOneEndKnowsIsDead`, which asks it of every mesh (#4543).
2. **Both ends choose the same link out of any two.** The choice uses only what both ends said on each link. Enforcer: a type, `LinkRank`, which is
   made from the two `Hello`s and the two `Open`s and nothing else.
3. **Two links dialled at the same moment are settled by the nonce,** if no end had lost or doubted a link to the other. Enforcer: tests, `LinkRankTest` and
   those that call `FakeNwRadio.injectDoubleDial`.

## Current design

**The rule.** Before a link carries data, each end says in its `Open` how it stands with the one peer that it has reached: the number of its link to that
peer, and whether it trusts it. The new link gets the later of the two numbers, and one more if either end has no link that it trusts. Of two links to one
peer both ends keep the one with the higher number, and of two equal ones the one with the smaller nonce.
[`link-layer.md`](link-layer.md#current-design) has the whole rule, and `LinkRank` is that choice.

- **Why it works.** An end that has dropped the peer has no link to it, and says so. So the new link outranks the dead one, and the woken phone moves to it at once.
- **An app that starts again has no link either.** Nothing has to be remembered for it, and nobody has to remind it.
- **It costs one crossing.** An end can say how it stands with a peer only after it has read who that is.
- **A link that began to open before we last dropped the peer is refused,** unless it outranks the one that was lost. The answer is `AddedLink.Stale`, and
  `NwLoom` dials again at once.

**What it loses, and what it does not.**

- Lost: what the sender had queued for the phone when it let it go, and what the woken phone finished
  writing into the dead link before the new one came. Both are losses that [`nw-send.md`](nw-send.md#what-it-does-not-promise) admits.
- Not lost: what the woken phone still has queued. It goes out on the new link.
- **Two cases need one more dial.** [The model](../superpowers/formal/link-rank/README.md#what-one-more-dial-is-left-for) has them.
- **Not covered by itself: a dead link that both ends hold.** If neither end writes on it, neither drops the other and nobody dials. An end that has a reason to
  doubt a link can say so as it dials (`Mesh.addLink`, `redialOf`), and the new link wins. [`nw-send.md`](nw-send.md#a-dead-link-that-both-ends-hold) has the rule and what it costs.

### How it was from protocol 22 until the move

`NwSeam` wrote its hello as soon as a link opened, before it knew who was there. So it could not say how it stood with that peer. Each seam counted instead how many
times it had dropped any peer, whoever that was, and wrote the count in every hello. The link with the higher sum of the two counts stayed. The count started at zero when an app started
again, so each end remembered the highest count that it had read from each peer, and sent it back in an `Echo` frame to one that named less. The next hello then
outranked every link of the earlier run.

What the shared rule does better:

- **One peer's loss says nothing about the others.** With one count for all, a drop of any peer made the later of two dials to somebody else win.
- **A restart costs no round.** The echo cost one, about 2 s.
- **A peer that names a very high number touches only its own links.** An echo that was too high raised the seam's one count towards everybody.
- **A new seam gets in too.** `aLinkThatOneEndKnowsIsDead` asks for it, and `:kuilt-nw` could not claim it before.

### What was checked, for the count

These runs chose the count and the echo of protocol 22. The runs for `LinkRank` are in [`link-rank/`](../superpowers/formal/link-rank/README.md).

The TLA+ model in `docs/superpowers/formal/nw-link-loss` lets an end hold a dead link for ever, and lets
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
woken phone, and how long anything takes. The model's README has the list, and what it assumes about timing.

### On real iPhones, measured

These runs were made with the count, before the move. An iPhone XS (iOS 18.7) and an iPhone 17 Pro, with a Mac as the third peer, all on one Wi-Fi network, 2026-12-26.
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

## Settled — don't reopen

**Overturned by the move (#4572),** as [`link-layer.md`](link-layer.md#settled--dont-reopen) rules: the count, that it is one for the whole seam, and the echo. The choice
now rests on `Open`. That is option B below. It was rejected because every link would wait for one more frame and gain a state. Every mesh link has
both now, for another reason. The other rejections stand.

Ruled by @keddie on 2026-12-26:

- **The count in the hello chooses the link,** and the nonce decides only between equal ranks.
- **The count is one for the whole seam,** and not one for each peer.
- **The echo covers a restart. No clock is read.** It is a frame of its own, sent only to a peer that seems to
  have started again.
- **#4481 waits.** #4546 came with the shared mesh, in one `ProtocolVersion` step.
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

- **How long is a woken phone away now?** `spike/stalled-reader.sh` measures it, and has not been run since the move.
