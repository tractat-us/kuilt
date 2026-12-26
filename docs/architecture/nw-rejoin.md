# Coming back over `:kuilt-nw`: a link that only one phone knows is dead

A phone goes quiet for half a minute and then wakes. The others dropped it while it was away, and they
dial it again at once. The woken phone still believes in its old connection, so it turns the new one
away. It comes back and drops out again every few seconds, and messages are lost each time. This page
says why, and proposes a rule that lets it back in at the first try (#4372).

> **Status: proposed, 2026-12-26.** Nothing here is built. The decisions are under [§ Open](#open). How a seam
> sends, and what it does about a peer that stops reading, is in [`nw-send.md`](nw-send.md).

## Invariants

Proposed. None has an enforcer yet: each names the one in [§ Future](#future).

1. **Two peers that can reach each other end on one link, and stay on it.** Once either end has let a dead
   link go, both ends have each other in `peers` again in bounded time, and neither `peers` changes after
   that while the links are left alone. Enforcer: the conformance test of #4543, not built.
2. **Both ends choose the same link out of any two.** The choice uses only what both hellos on each link
   say. Enforcer: a type, not built: the rank of a link is a value made from its two hellos and nothing else.
3. **Two links dialled at the same moment are still settled by the nonce.** Enforcer: tests, the ones
   that call `FakeNwRadio.injectDoubleDial`, such as `NwPublishSwapWindowTest`.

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

**The rule.** Each end keeps a count for each peer: how many times it has dropped that peer from `peers`.
It writes the count in its hello on every link to that peer. A link's rank is the two counts in its hellos,
added. Of two links to one peer, both ends keep the one with the higher rank. If the ranks are equal, they
keep the smaller nonce, as today.

- **Why it works.** An end that has dropped the peer has given up every earlier link. Its next hello says
  so, with a count one higher. The woken phone reads that hello and moves to the new link at once.
- **Both ends agree,** because each sees the same two hellos on each link.
- **Two links dialled at the same moment have equal ranks,** since neither end dropped the other in between.
  So the nonce decides, as it does today.
- **A link opened before we last dropped the peer is still refused**, as it is today. Our hello on it has
  the old count. Without the refusal the rule fails: the model has the case.

**A run id beside it.** The count starts at zero when an app restarts. A restarted phone would then lose
to the dead link that the other end still holds, once for each time the phone had dropped that peer in its
earlier life. So the hello also says which run of the seam wrote it, and a link from a newer run wins
before the counts are looked at. "Newer" needs an order, so the run id is the time the seam was made. #4481
wants a run id in the hello as well, to know when a sender's frame numbers start again.

**What it costs.**

- **A wire change.** The hello grows by a run id and a count, about 12 bytes, and `NW_WIRE_VERSION` goes
  from 1 to 2. No round trip is added, and no timer.
- **A flag day between builds.** A build reads only the hello version it knows, and closes a link that says
  another. So an old and a new build cannot form a room over `:kuilt-nw`. That is true of any change to the
  hello, #4481's included.
- **One more link change in a rare order.** If a dial made during a short gap arrives after both ends have
  settled on an older link, it outranks that link and both ends move to it. Nothing is lost by that: the
  queue moves with it, as for any replaced link.
- **The seam must remember a count for each peer it has dropped.** It already remembers the last 1024
  (`NwLossRecord`). A peer forgotten there starts again at zero, with the cost of a restart with no run id.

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

Not checked: three links with redials, a restart, frames from the woken phone, and how long anything takes.
The model's README has the list.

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

Nothing yet. The options below are rejected in this proposal, and move here when it is ruled on.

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
  drops what the woken phone had queued, and takes a far end that is merely slow for one that has gone. It
  remains the fallback if no wire change is wanted: see [§ Open](#open).
- **Count every link let go, not only a dropped peer.** It also settles. But retiring the loser of a double
  dial raises the count too, so each later dial outranks a healthy link. The eviction count moves only
  when a peer was really lost.
- **#4481's numbers alone.** They put frames in order whatever link they came on. They do not choose the
  link, so the phone still comes and goes.

## Open

1. **The rule: the count in the hello?** Recommended. The fallback with no wire change is "let the kept link
   go too", at one round each time.
2. **One wire change for #4372 and #4481?** Recommended: one new hello, with the run id and the count, built
   and shipped with #4481's frame numbers if #4481 is to be built. Both change the same hello, and each is a
   flag day by itself. If #4481 is not built, this hello ships alone.
3. **Is the run id a clock reading?** Recommended: the time the seam was made, in milliseconds, with random
   bits after it. #4481 needs only "same run or not". This rule needs "which is newer". A phone whose clock
   went backwards between runs falls back to today's behaviour until its old link is found dead.
4. **Which protocol number.** The hello has its own version, `NW_WIRE_VERSION`. Whether this also takes a
   `ProtocolVersion`, as every wire change has so far, and which one, since 21 is taken.
5. **Build the fallback first?** "Let the kept link go too" could ship now, with no flag day, and be
   removed when the count lands. Not recommended: it is a second rule to keep right for a short time, and a
   phone in the count's one remaining case is already bounded.
