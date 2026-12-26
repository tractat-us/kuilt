# Two paths to one friend: what order frames arrive in

Two phones in a room can be joined twice, over Wi-Fi and over a radio link. If one path goes slow or dies,
the other carries on and nobody notices. To manage that, a phone sends the same message down both paths,
and the far end keeps the first copy and throws the second away. It tells copies apart by a number on each
message. This page says how messages are numbered, and when the far end stops waiting for one (#4518).

The seam that joins the paths is `CompositeSeam`, in `:kuilt-core`. Each path is a *ply*.

> **Status.** The design is settled (2026-12-25, #4518). The first of its four PRs is built (#4529), and is
> [§ Current design](#current-design). So is the handshake (`PlyLinkTable`, #4536), which [§ Future](#future) still
> describes, with the rest. #4521 had seven red tests, at commit
> `6b83bef8b2`. Three pass now and are in `CompositeSequenceTest`. The others come back with the change that mends them.

## Invariants

1. **A peer never hears a frame twice.** Enforcer: tests, `PlyInboundGateTest`.
2. **A peer hears one sender's frames in the order they were sent, `sendTo` and `broadcast` together.**
   Enforcer: tests, `CompositeStalledPlyTest`, `CompositeInboundOrderTest` and `CompositeSeamConcurrencyTest`.
3. **A frame that some ply delivered is heard.** Broken today. Not built: [§ Future](#future). The TLA+ model checks the
   rules. The exceptions are under *What it still loses*.
4. **No peer waits for a frame that was not meant for it.** Broken today. Not built: [§ Future](#future).
5. **What a hostile peer can make a composite remember is bounded per link.** Enforcer: tests,
   `PlyInboundGatePerSourceBudgetTest`.
6. **A stalled ply holds up nobody that another ply reaches,** until its queue is full. Enforcer: tests,
   `CompositeStalledPlyTest`.
7. **No ply relays broadcasts.** Enforcer: `CompositeLoom` and `CompositeSeam` refuse one that says it does, and the root
   guard `verifySeamRelayDecision` makes every `Seam` in the tree say.

## Current design

A *link* is one ply's connection to one peer. Each link has a queue and one writer, and both belong to the
composite.

**Every frame goes on every link to its peer, `sendTo` included.** A `broadcast` goes to every peer that a ply lists, and
the writers hand every frame over by the ply's `sendTo`. A call takes its number and its place in every queue under
one lock, and the writers call the plies outside it. So overlapping calls cannot swap, and a slow ply holds up only its
own writers. `flush` passes a barrier through each queue and then flushes the plies.

**A call returns once one ply has taken the frame for each recipient.** The other copies stay queued. A queue holds up to
4 MiB for a link, as in `:kuilt-nw`, and a call waits for room when one is full. `flush` waits for all of them. `sendTo`
throws `PeerNotConnected` once every link has refused the frame. When a caller is cancelled, the copies that no ply has
taken are withdrawn.

**The readers take turns.** Each ply has its own reader. A turn is one frame accepted, and all that it lets go of handed to
the app, so one reader cannot cut into what another is handing over. When the app is slow and its inbox is full, the
reader whose turn it is waits, and so does everyone: the inbox is shared, so a turn for each sender would not
help. With an overflow policy that drops or fails, a turn never waits. `close`, or detaching the ply, ends the wait, and what
was accepted and not yet handed over is lost.

### Where it still goes wrong

A seam has one count for everything it sends. The receiver (`PlyInboundGate`) starts from the first number it hears.
It holds later numbers until the missing one comes, or until it holds 16, and then skips ahead.

So a `sendTo` Ann leaves a hole in what Bob hears, and Bob waits 16 frames for a message that was never his.
A broadcast cancelled before any ply took it leaves the same hole for everyone. A frame overtaken by 16 others
is thrown away when it does arrive, and so is a first frame overtaken by one. A device that comes back under
its old id counts from 0 again, and is taken for an echo of itself: nobody hears it until it passes its old count.

A `sendTo` cannot use a link until the peer has said on it who it is, which takes one trip. Until then it goes on the
other plies alone. If those are slow, 17 broadcasts can overtake it, and it is lost.

### What a ply must do

- **End a link it cannot write to, in bounded time.** The composite has no timer. A frame that is on a stalled link
  alone holds later ones back until that link ends. `MeshSeam` and `:kuilt-nw` do this in about 10 s. These do not, or it
  is not known: `LinkSeam`, `:kuilt-webrtc`, `:kuilt-nearby` (#4526), `InMemoryLoom` (#4513), `:kuilt-websocket` (#4509,
  #4092).
- **Say so when it refuses a frame.** `RoomHubSeam.sendTo` does not (#4523). When a ply refuses a frame for a peer that
  it still lists, the composite reports it through `onPlyFailure` as `Phase.SEND`, once for each run of refusals.
- **Reach each peer it lists by `sendTo`, and list no other.** A composite reaches exactly what its plies' `sendTo`
  reaches. `:kuilt-webrtc` used to list a made-up id until it heard the real one (#2618).

**So a ply that relays is refused.** `GossipSeam` passes a broadcast from device to device, but its `sendTo` reaches only
direct links, and under `RelayPolicy.NewestPerAuthor` it always throws. `Seam.relaysBroadcasts` is `false` by default.
`GossipSeam` answers `true`, and a decorator passes on what it wraps. A composite reads it when a ply is attached.
`weave` throws `IllegalArgumentException`, and a ply added later is reported through `onPlyFailure`. Relay belongs above:
a `GossipSeam` over a composite works.

**A peer that no ply lists yet hears nothing.** A ply that is still `Weaving` may have an open channel, but a composite
does not send to a peer it cannot name.

**A composite is `Woven` once a broadcast reaches whoever is there.** That is when its first link comes into use, or when a
ply is up and no ply lists anybody. So somebody who is alone does not wait, and a joiner may broadcast as soon as it is
`Woven`. From then on it stays `Woven` when more peers come. Such a peer hears nothing until it has answered a hello, one
round trip after its ply lists it. That is when it appears in `peers`, so a caller with something for every newcomer watches
`peers`. Enforcer: tests, `CompositeWovenTest` and `CompositeWovenConcurrencyTest`.

If a ply lists a peer that never answers, and nobody else does, the composite stays `Weaving`. An old build is one. So a
caller that waits for `Woven` needs a deadline of its own, as `:kuilt-session` has for a joiner.

### What a slow ply costs

Suppose a peer is on two plies, and one has stalled. A mesh lets it go after about 10 s.

| | Before #4529 | Now |
|---|---|---|
| `sendTo` returns after | 10 s if the stalled ply is first in the list, or else at once | at once |
| `broadcast` returns after | 10 s | at once |
| the healthy ply has the frame after | 10 s if the stalled ply is first in the list, or else at once | at once |

A fast sender can still be held up for the rest of the 10 s, once the stalled link's queue is full. A returned call
cannot be withdrawn, and a caller is not told if the slow ply fails after that. The composite closes its plies without waiting for the queues,
so a caller that wants its last frames on every ply calls `flush` before `close`.

In bytes, a `sendTo` is sent once for each link, as a broadcast is. On a star, a spoke's one uplink frame becomes one
for each peer.

### Who relies on the order

`Seam.incoming` promises frames "in send order", and says nothing of an exception for `sendTo`. The conformance
suite tests broadcasts only. No fabric in the tree breaks the order between the two, and callers lean on it:

| Module | What it relies on | Without it |
|---|---|---|
| `:kuilt-session` | On a mesh, a joiner sends app frames by `broadcast`, and says `Goodbye` by `sendTo` | the `Goodbye` overtakes, and the host drops the joiner's last messages |
| `:kuilt-session` | The host sends `Welcome` by `sendTo`, and app frames by `broadcast` | the joiner drops the first app frames, as from a stranger |
| `:kuilt-session` | A reconnect's `Hello` goes by `sendTo`, and `PendingChallenges` counts on `Goodbye` coming after it | an old `Hello` is answered after its sender has left |
| `:kuilt-gossip` | `GossipSeam.sendTo` promises never to overtake a broadcast | the promise is false over a composite |
| `:kuilt-quilter` | nothing for correctness: it numbers its own deltas and asks again | more requests, and more full states sent |
| `:kuilt-raft` | nothing: it uses only `sendTo`, and offers entries again | – |

Protocol 20's lane of host statements is all `sendTo`, so any option that keeps `sendTo`s in order would do for
it. It is the first two rows that need the two kinds ordered together. **So the order is kept.**

## Future

### A count for each recipient (#4518)

User docs, once built: `Writerside/topics/multipath.md`.

A *run* is one life of a composite: a device that restarts under its old id is a new run.

**A link says hello both ways before it is used.**

| Frame | Sent | Fields |
|---|---|---|
| `Hello` | when a link appears, and in answer to a `Hello` | the seam's id; its run; its own name for this link; the other end's name for it, if it has heard one |
| `Start` | when a link comes into use, and after any number that will not come on it | the next number this link will carry |
| `Data` | | the number; the payload. 9 bytes of header, where today it is 13 and the id |

Runs and names are 8 random bytes. Each end makes up its own name for a link, and a new one for each new link. An
end uses the link, and lists the peer, once it hears its own name come back. So the peer is known to be
listening, and no answer from an earlier life can pass for a new one. This is also why no data frame says which run it
is for. It costs one round trip for each link.

**The rules of the handshake.** Each was needed to keep the model clean:

- An end answers a `Hello` whose name is new to it, or that does not carry its own.
- When a peer says `Hello` with a new name, the sender says `Start` again, even if it saw no change itself. One end
  often misses a redial that the other sees.
- A control frame that the ply refuses keeps its place at the head of the queue. The next send tries it again.
- Each send says `Hello` again on a link that has had no answer, unless one is already queued.

**The sender.** Each frame takes the *recipient's* next number. A broadcast is the same payload to each peer in `peers`,
each with its own number. So a peer never sees a number that was not meant for it. A count begins just above the
highest number the seam has used for anyone, so nothing is remembered about a peer that has gone.

The queues and the return rule stay as they are now. Control frames use the same queues. A broadcast is encoded once
for each peer.

**A withdrawn frame leaves a mark.** A `Start` for the next number takes the place of each withdrawn copy, and of each
copy that a ply refuses. Without the mark, a receiver
could wait for a number that the link has silently dropped.

**The receiver** delivers the next number and holds later ones. It gives up a missing number once **every link that
could still bring it has gone past it or has ended**. A link counts from the moment its `Hello` is read, since the
sender may be using it from the answer on. It stops counting when the ply no longer lists the peer. The receiver asks
the ply for that, because its own copy of `peers` can be late. It jumps to the lowest number it holds, and never
steps through a gap. The limit of 16 held frames for each run stays, and so does the skip when it is reached.

**A run ends when its last link ends,** and not because another run appeared. Until then an old run's last frames are
still heard. Each run's frames stay in order, but an old run's may arrive among the new one's.

**`sendTo(id)` goes to every run of that id that has a link,** each with its own number. An id has two runs for a while
after a restart, until the old one's links end. Picking the latest is not safe: a dead run's answer can arrive after
the live one's. It throws `PeerNotConnected` if no ply takes the frame for any of them.

**An ended link is remembered for a while.** The receiver may have its last frames still to read. If the sender never
saw the link go, it carries on with no new `Hello`, and only the old one says whose frames they are. So an entry stays
until another `Hello` comes on the same ply from the same transport id, or the ply itself ends, or the table is full.

### Limits (#4518, #1874)

- A composite keeps at most 256 link entries. When it is full, the ended link that is oldest makes room. If all are live,
  the new `Hello` is refused and reported.
- A `Hello` counts only from a transport id that is in the ply's `peers`. If it comes too early it is ignored, and the
  handshake asks again.
- The id and the run are fixed for as long as a link has one name. A transport id cannot change its composite id at all,
  as today.
- An id is at most 256 bytes. A number below 1, or one with no next number, is refused.

This closes the first half of #1874: entries now go. The second half stays open. A hostile device that has heard
a member's `Hello` can claim the same id and run. It then hears what is sent to that member, and can disturb the
member's count. Tying a link to an admitted member needs `:kuilt-session`.

### What it still loses

- **The last frames of a peer that leaves a ply others are still on,** if the composite sees that it has gone before
  reading them, and a later frame came first on another ply. `Seam` does not say which it will see first. A frame that no
  later one has passed is still heard. When a whole ply ends there is no loss, since the composite takes that from the
  end of `incoming`.
- **An old link's last frames, if the ply delivers them after the new link's first.** `MeshSeam` keeps them in order, up
  to its own limit.
- **Whatever is missing when 16 later frames are held.**

One more case waits, and loses nothing: a link that was replaced with neither end seeing it. What it lost holds later
frames back until the next send.

### Old and new builds

They do not mix. The new frames have new tags. Each side reports the other's as an unknown tag to `onPlyFailure`, and
neither appears in the other's `peers`, so a join times out. The wire break takes protocol number 21, after #4520's.

### The build

| PR | What | Wire |
|---|---|---|
| 1 (#4529, built) | A queue and a writer for each link, `flush` through them, `sendTo` on every link, and the refusal of relaying plies. Fixes #4516 and replaces #4517, whose tests moved over | as before |
| 2 | `Hello`, in place of the announcement | breaks |
| 3 | A number for each recipient, `Start`, and the give-up rule | breaks |
| 4 | The limits | as in 3 |

PRs 2 and 3 land together as one stack, so that the number goes up once. The refusal is in PR 1 because that is
where a relaying ply stopped working.

### What was checked

[A TLA+ model](../superpowers/formal/composite-order/README.md) tries every order of two or three sends over two plies, with
links lost and redialled, frames withdrawn, either device restarted, and either end late to see any of it. The design
holds in every scope, up to 4,074,653 states. Each rule above has a variant without it that fails.

The model leaves out the limits and a hostile sender. It checks the whole design, and not PR 1 alone.

## Settled — don't reopen

Settled 2026-12-25, on #4518. @keddie ruled the first four. The rest were decided in review of the design.

- **`sendTo` and `broadcast` to one peer stay in order.** Rejected: two unrelated counts. `:kuilt-session` would lose a
  leaving member's last messages.
- **Each `sendTo` goes on every ply.** Rejected: one ply. A slow path would hold up everything after the frame, and a
  dying one would lose it.
- **A count for each recipient, with runs.** Rejected:
  - a broadcast that names each peer's last direct number: about 45 bytes a peer more on each broadcast;
  - one count, telling the others to skip: an extra frame to every other peer for each `sendTo`;
  - a count for each recipient in today's frames: built and run in a throwaway branch. A ply attached late and a
    returning device still lost frames.
- **A call returns once one ply has taken the frame for each recipient.** Rejected:
  - waiting for every ply: a stalled second ply would make a `sendTo` wait 10 s, where today it returns at once;
  - never waiting, by dropping a full queue's oldest copy that another ply has taken: if that ply then dies, the frame is lost.
- **Losing a leaving peer's last frames is accepted,** in the case under *What it still loses*. Rejected: a rule in `Seam` that a
  peer leaves `peers` only after its frames have been read. Every fabric would have to keep it.
- **No data frame names the receiver's run.** Rejected: 8 bytes a frame for it. The model holds without it.
- **A handshake on each link.** Rejected: a list of the plies in use, with a change counter. It lost frames when a link was
  redialled, and when a ply refused one list.
- **No table of past numbers.** Rejected: the next number of the last 256 runs. A count that begins at the seam's highest
  number does the same job.
- **No timer in the composite.** Rejected: giving up after a time. The ply knows its link, and the composite would guess.
- **All readers share one turn** (#4533). Rejected: a turn for each sender. It waits in the same cases, and would need a table that
  a hostile peer can fill.
- **A relaying ply is refused.** Rejected: letting it lose reach in silence.
- **The protocol number is 21.** Rejected: shipping with protocol 20.

## Open

Nothing. The limits and the build order are above.
