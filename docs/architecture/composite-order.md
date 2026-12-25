# Two paths to one friend: what order frames arrive in

Two phones in a room can be joined twice, over Wi-Fi and over a radio link. If one path goes slow or dies,
the other carries on and nobody notices. To manage that, a phone sends the same message down both paths,
and the far end keeps the first copy and throws the second away. It tells copies apart by a number on each
message. This page says how messages are numbered, and when the far end stops waiting for one (#4518).

The seam that joins the paths is `CompositeSeam`, in `:kuilt-core`. Each path is a *ply*.

> **Status.** [§ Future](#future) is a proposal and is not ruled. The questions are in [§ Open](#open).
> `CompositeSequenceTest` is red on `main`'s code, one test for each fault below.

## Invariants

1. **A peer never hears a frame twice.** Enforcer: tests, `PlyInboundGateTest`.
2. **A peer hears one sender's frames in the order they were sent, `sendTo` and `broadcast` together.**
   Enforcer: tests, for broadcasts. For the two together, not built: [§ Future](#future), `CompositeSequenceTest`.
3. **A frame that some ply delivered is heard.** Broken today. Enforcer, once built: `CompositeSequenceTest`,
   and `CompositeOrderModelTest` for the rules. The exceptions are under *What it still loses*.
4. **No peer waits for a frame that was not meant for it.** Broken today. Enforcer, once built: the same.
5. **What a hostile peer can make a composite remember is bounded per link.** Enforcer: tests,
   `PlyInboundGatePerSourceBudgetTest`.

## Current design

A seam has one count for everything it sends. A `broadcast` goes on every ply, and a `sendTo` on the first ply
that takes it. The receiver (`PlyInboundGate`) starts from the first number it hears. It holds later numbers
until the missing one comes, or until it holds 16, and then skips ahead.

So a `sendTo` Ann leaves a hole in what Bob hears, and Bob waits 16 frames for a message that was never his.
A broadcast cancelled before any ply took it leaves the same hole for everyone. A frame overtaken by 16 others
is thrown away when it does arrive, and so is a first frame overtaken by one. A device that comes back under
its old id counts from 0 again, and is taken for an echo of itself: nobody hears it until it passes its old count.

### Who relies on the order

`Seam.incoming` promises frames "in send order", and says nothing of an exception for `sendTo`. The conformance
suite tests broadcasts only. No fabric in the tree breaks the order between the two, and callers lean on it:

| Module | What it relies on | Without it |
|---|---|---|
| `:kuilt-session` | A joiner sends app frames by `sendTo` its host, and says `Goodbye` by `broadcast` | the `Goodbye` overtakes, and the host drops the joiner's last messages |
| `:kuilt-session` | The host sends `Welcome` by `sendTo`, and app frames by `broadcast` | the joiner drops the first app frames, as from a stranger |
| `:kuilt-session` | A reconnect's `Hello` goes by `sendTo`, and `PendingChallenges` counts on `Goodbye` coming after it | an old `Hello` is answered after its sender has left |
| `:kuilt-gossip` | `GossipSeam.sendTo` promises never to overtake a broadcast | the promise is false over a composite |
| `:kuilt-quilter` | nothing for correctness: it numbers its own deltas and asks again | more requests, and more full states sent |
| `:kuilt-raft` | nothing: it uses only `sendTo`, and offers entries again | – |

Protocol 20's lane of host statements is all `sendTo`, so any option that keeps `sendTo`s in order would do for
it. It is the first two rows that need the two kinds ordered together. **So the order is kept.**

## Future

### A count for each recipient (proposed; #4518)

User docs, once built: `Writerside/topics/multipath.md`.

**The sender.** Each frame takes the *recipient's* next number. A broadcast is the same payload sent to each
known peer, each with its own number. So a peer never sees a number that was not meant for it.

**Every frame goes on every ply that reaches the peer, at once, `sendTo` included.** All the copies have one
number, so it does not matter which arrives. The call takes its number and its place in each ply's queue for
that peer under one lock, so overlapping calls cannot swap. It returns when every ply has taken or refused its
copy. `sendTo` throws `PeerNotConnected` if all refused.

**The receiver** delivers the next number, and holds later ones. It gives up a missing number only when **every
ply that could still bring it has gone past it or has ended**. Those are the plies the sender says it is using,
and any link the receiver has heard from and not yet lost. There is no timer. The limit of 16 held frames stays.

**On the wire**, three frames replace today's two:

| Frame | Sent | Fields |
|---|---|---|
| `Hello` | first on each link | the seam's id; its *run*, 8 random bytes drawn when the seam is made |
| `Plies` | to a peer, before any data on a link, and on every link when the set changes | the receiver's run; a change counter; the first number this link will carry; the plies in use |
| `Data` | | the receiver's run; the number; the payload. 17 bytes of header, where today it is 13 and the id |

A new run is a new count, so a returning device is heard at once. A frame for a run that has ended is dropped,
and is not mistaken for a new one. `Data` needs no sender id, since the link's `Hello` gave it.

**Memory.** State belongs to a link that said `Hello`, one id each, so a hostile link can hold 16 frames where
today it can hold 16 for each of 16 ids. When a run's last link ends, only its next number is kept. The oldest of those
goes when there are 256, and a live run never goes. That closes #1874. A sender that has forgotten a peer starts
its count from the highest number it has used for anyone, so it never repeats one.

**Old and new builds do not mix.** The new frames have new tags. An old build reports "unknown ply frame tag" to
`onPlyFailure` and never learns the peer, and a new build does the same with an old one. Neither shows the other
in `peers`, so a join times out, and no message is lost in silence. It should ship with protocol 20,
which already makes a room upgrade together.

**A cancelled broadcast** leaves the copies already taken, which are delivered, and withdraws the rest. If one ply
had taken it, the peer hears it. If none had, its number is a hole, and is given up as soon as every ply passes it.

**What it costs.** A `sendTo` is sent once per ply, as a broadcast is. A broadcast is encoded once per peer, and
is one transmission per peer on a ply that could have sent it once for all. A frame that exists on a slow ply
alone, sent before the other was attached, holds later ones until that ply delivers it or is cut. That is the
price of order. For a mesh ply it is at most 10 s.

**What it still loses.** A frame on a link the sender has cut, if the receiver first hears of that link only
afterwards. It could not know to wait. And whatever is missing when 16 later frames are held.

### The options

| | Order | Loses or waits | Bytes per frame | Hostile peer | Late joiner | Redial, or a late first frame |
|---|---|---|---|---|---|---|
| **1. Two counts**, broadcast and direct, unrelated | **lost** between the two | a direct frame waits on its one ply | +1 | 2 streams per id | fine | as today, unless the plies are listed |
| **2. Two counts, joined**: a broadcast also names each peer's last direct number | kept | the next broadcast waits on the direct frame's one ply | about +45 a peer, on each broadcast, seen by all | 2 streams, and a table to check | needs the table | as today, unless the plies are listed |
| **3. One count, and tell the others to skip** each direct frame | kept | a cancelled frame is still a hole | a small extra frame to every other peer, per `sendTo` | as today | fine | as today |
| **4. A count for each recipient, in today's frames** | kept | fixed for a running room | none | as today | fine | **a ply attached late, or a device returning under its old id, still loses frames** |
| **5. A count for each recipient, with runs and plies** | kept | only *What it still loses* | 17, for 13 and the id | 1 stream per link | fine | fixed |

**5 is the pick. 4 is the fallback**, if the wire must not change: old and new builds can mix, and it should mend
five of the seven red tests (reasoned, not run).

### What was checked

`CompositeOrderModelTest` tries every way that two sends can go over two plies: any copy stalled for ever, a link lost
and dialled again, a ply attached late, a call cancelled at any point. The rules above break nothing, in 256,158
states. With three sends they break nothing in 2.3 million; that run takes 16 s and is not kept. Today's rules
fail in the same model. So do the proposed ones with two counts, with `sendTo` on one ply, or without the list of plies.

The model has one receiver. It leaves out the limit of 16, overlapping calls, a returning device, forgetting old
runs, and a hostile sender. No production code exists.

## Settled — don't reopen

Nothing yet. The options not chosen go here once this is ruled.

## Open

All on #4518, each with the pick.

1. **Keep `sendTo` and `broadcast` in order together?** Yes. Two callers lose messages without it.
2. **Send each `sendTo` on every ply?** Yes. It doubles those bytes on two plies. On one ply, a slow path holds
   up everything after it, and a dying one loses the frame.
3. **Change the wire, in the same release as protocol 20?** Yes. Otherwise option 4.
4. **Drop the sender id from each data frame?** Yes. It is smaller, and nobody can write another's id into a frame.
   It rules out one composite relaying another's frames, which nothing does.
5. **Accept what it still loses?** Yes. Closing it needs the receiver to answer before a ply is used.
