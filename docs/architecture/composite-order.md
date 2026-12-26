# Two paths to one friend: what order frames arrive in

Two phones in a room can be joined twice, over Wi-Fi and over a radio link. If one path goes slow or dies,
the other carries on and nobody notices. To manage that, a phone sends the same message down both paths,
and the far end keeps the first copy and throws the second away. It tells copies apart by a number on each
message. This page says how messages are numbered, and when the far end stops waiting for one (#4518).

The seam that joins the paths is `CompositeSeam`, in `:kuilt-core`. Each path is a *ply*.

> **Status.** Built, on #4518: queues for each link (#4529), readers that keep the order (#4535), the handshake (#4536),
> a count for each recipient (#4537), and limits in bytes for what waits.

## Invariants

1. **A peer never hears a frame twice.** Enforcer: tests, `PlyLinkTableCountTest` and `PlyLinkTableScheduleTest`.
2. **A peer hears one sender's frames in the order they were sent, `sendTo` and `broadcast` together.**
   Enforcer: tests, `PlyLinkTableScheduleTest`, `CompositeSequenceTest`, `CompositeInboundOrderTest` and
   `CompositeSeamConcurrencyTest`.
3. **A frame that some ply delivered is heard.** The exceptions are under *What it still loses*. Enforcer: tests,
   `PlyLinkTableScheduleTest`, `CompositeSequenceTest` and `CompositeHandshakeConcurrencyTest`. The TLA+ model checks
   the rules.
4. **No peer waits for a frame that was not meant for it.** Enforcer: tests, `CompositeSequenceTest` and
   `PlyLinkTableCountTest`.
5. **What a peer can make a composite remember is bounded, and no peer pays for another.** Enforcer: tests,
   `PlyLinkTableTest`, `PlyLinkTableCountTest` and `PlyLinkTableLimitTest`.
6. **A stalled ply holds up nobody that another ply reaches,** until its queue is full. Enforcer: tests,
   `CompositeStalledPlyTest`.
7. **No ply relays broadcasts.** Enforcer: `CompositeLoom` and `CompositeSeam` refuse one that says it does, and the root
   guard `verifySeamRelayDecision` makes every `Seam` in the tree say.
8. **An end uses a link, and lists its peer, only once the peer has said the end's own name for it back.** Enforcer:
   tests, `PlyLinkTableTest`.

## Current design

A *link* is one ply's connection to one peer. Each link has a queue and one writer, and both belong to the
composite. A *run* is one life of a composite: a device that restarts under its old id is a new run.

### Sending

**Every frame goes on every link to its peer, `sendTo` included.** A `broadcast` goes to every peer in `peers`, and
the writers hand every frame over by the ply's `sendTo`. A call takes its number and its place in every queue under
one lock, and the writers call the plies outside it. So overlapping calls cannot swap, and a slow ply holds up only its
own writers. `flush` passes a barrier through each queue and then flushes the plies.

**A call returns once one ply has taken the frame for each recipient.** The other copies stay queued. A queue holds up to
4 MiB for a link, as in `:kuilt-nw`, and a call waits for room when one is full. `flush` waits for all of them. `sendTo`
throws `PeerNotConnected` once every link has refused the frame. When a caller is cancelled, the copies that no ply has
taken are withdrawn.

**One coroutine hands frames to the app.** Each ply has its own reader. A reader takes one frame in, and all that it lets go
of joins one line in the same step, so no reader can cut into what another has let go of. It takes its next frame once
those have been handed over. So when the app is slow and its inbox is full, every reader waits. The inbox is shared, so a
line for each sender would not help. With an overflow policy that drops or fails, nobody waits. `close` drops what is still in line.
Detaching the ply does not.

### The handshake

**A link says hello both ways before it is used.**

| Frame | Sent | Fields |
|---|---|---|
| `Hello` | when a link appears, and in answer to a `Hello` | the seam's id; its run; its own name for this link; the other end's name for it, or 0 |
| `Start` | when a link comes into use, and in place of a frame that will not come on it | the next number this link will carry; the number the count began with, or 0; the run it is for |
| `Data` | | the number; the run it is for; the payload. 17 bytes of header |

Runs and names are 8 random bytes. Each end makes up its own name for a link, and a new one for each new link. An
end uses the link, and lists the peer, once it hears its own name come back. So the peer is known to be
listening, and no answer from an earlier life can pass for a new one. It costs one round trip for each link.

**`Start` and `Data` say which run they are for, and any other run ignores them.** Suppose Bob's phone answers on one path and
restarts, and Ann reads that answer late. She now counts for his dead run on that path, and for his new run on the other.
If she has also sent to Carol, the two counts differ. One call then reaches the new run under two numbers, and without the
run it would be heard twice.

Each rule was needed to keep the model clean:

- An end answers a `Hello` whose name is new to it, or that does not carry its own.
- When a peer says `Hello` with a new name, the sender says `Start` again, even if it saw no change itself. One end
  often misses a redial that the other sees.
- A control frame that the ply refuses keeps its place at the head of the queue. The next send tries it again, and so does
  any change of the ply's `peers`. The payloads behind it are refused, and leave a mark.
- A send says `Hello` again on a link that has had no answer. So does a ply that becomes `Woven`. This one is a question: it
  leaves the other end's name out, so that it is always answered. The first send asks, then the 2nd, 4th, 8th and so on, and
  from the 64th on every 64th, so that a far end that never answers costs little. One that comes up late says `Hello` itself.
- A question does not take a link out of use. Its sender says nothing of what it has heard.

**Links follow the ply's `peers` as the composite was given it,** one change after another, and not a fresh look. Suppose
a peer is lost and is back before the composite hears of it. It is then told of no change, so a link that a fresh look had
ended would never be made again. A `Hello` from a peer without a link is ignored. Ours, when the link appears, brings another.

### Counting

**The sender.** Each frame takes the *recipient's* next number. A broadcast is the same payload to each peer in `peers`,
each with its own number. So a peer never sees a number that was not meant for it. A count begins just above the
highest number the seam has used for anyone, so nothing is remembered about a peer that has gone.

**`Start` says where a count began,** or the receiver would wait for a first number that never was. The sender says 0 to
a run whose count it has dropped, because it has sent to that run before. It remembers the last 1,024 of those, by id and run.
Once it has forgotten one, it says 0 to everybody. That loses nothing, and a new peer's first frame may wait for its slowest link.

**A withdrawn frame leaves a mark.** A `Start` for the next number takes the place of each withdrawn copy, and of each
copy that a ply refuses. Without it, a receiver could wait for a number that the link has silently dropped. Marks that
stand together become one.

**The receiver** delivers the next number and holds later ones. It gives up a missing number once **every link that
could still bring it has gone past it or has ended**. A link counts from the moment its `Hello` is read, since the
sender may be using it from the answer on. It stops counting when the ply no longer lists the peer. The receiver asks
the ply for that, because its own copy of `peers` can be late. A ply that has torn counts until its `incoming` ends. The
receiver jumps to the lowest number it holds, and never steps through a gap. When it holds too much, it skips ahead whatever
may still come. *Limits* says how much, and for whom.

**A run ends when its last link ends,** and not because another run appeared. Until then an old run's last frames are
still heard. Each run's frames stay in order, but an old run's may arrive among the new one's.

**`sendTo(id)` goes to every run of that id that has a link,** each with its own number. An id has two runs for a while
after a restart, until the old one's links end. Picking the latest is not safe: a dead run's answer can arrive after
the live one's. It throws `PeerNotConnected` if no ply takes the frame for any of them.

**An ended link is remembered for a while.** The receiver may have its last frames still to read. If the sender never
saw the link go, it carries on with no new `Hello`, and only the old one says whose frames they are. So an entry stays
until another `Hello` comes on the same ply from the same transport id, or the ply itself ends, or the table is full.

### Limits

- A composite keeps at most 256 link entries. When it is full, the ended link that is oldest makes room. If all are live,
  the new `Hello` is refused and reported through `onPlyFailure`.
- A `Hello` counts only from a transport id that is in the ply's `peers`.
- The id and the run are fixed for as long as a link has one name. A transport id cannot change its composite id at all.
- An id is at most 256 bytes. `weave` refuses a longer one, and a composite whose first ply has a longer one makes up its
  own. A number below 1, or one with no next number, is refused.
- **8 MiB are held for each run.** Each frame counts for its payload and 64 bytes more. That is a link's queue of 4 MiB, and as
  much again that a ply such as `:kuilt-nw` queues itself. A run that holds more stops waiting for its lowest missing number,
  is heard up to the next one that is missing, and waits again there.
- **64 MiB are held for all runs together.** Past that, the run that holds the most stops waiting, and not the one whose frame came
  last. So a run that holds no more than its share, 64 MiB divided by the runs that hold anything, never loses a frame to
  another. With up to eight such runs that is all it may hold anyway. Its share is smallest when there are 128, and is then 512 KiB: a
  run needs two links to hold anything, and there are 256.
- **One frame that is over a limit alone is held.** It gives way to the next.
- What is let go of waits for the app, outside these limits. The reader that let go of it takes nothing more until the app has it.
- The runs of 1,024 dropped counts are remembered.

### What it still loses

- **The last frames of a peer that leaves a ply others are still on,** if the composite sees that it has gone before
  reading them, and a later frame came first on another ply. `Seam` does not say which it will see first. A frame that no
  later one has passed is still heard. When a whole ply ends the composite goes by the end of `incoming`, so there is no
  loss, but for the instant in which a ply has emptied its `peers` and does not yet say `Torn`.
- **An old link's last frames, if the ply delivers them after the new link's first.** `MeshSeam` keeps them in order, up
  to its own limit.
- **What was queued on a link when it broke,** also if the sender never saw it break and sends it on the new one. The
  receiver may have stopped waiting in between.
- **Whatever is missing when too much is held.** Say a slow radio has 30 frames on their way when Wi-Fi comes up. Wi-Fi starts
  at the 31st. The 30 are lost only if 8 MiB more come over Wi-Fi before the radio has brought them.

Two more cases wait, and lose nothing. What they lost holds later frames back until the next frame or `Hello` from that run:

- a link that was replaced with neither end seeing it;
- a peer that left a ply, came back and left again before the composite heard of any of it. If it has restarted
  since, under other transport ids, there is no next frame from that run, and what waits is not heard. Nothing of the new run
  waits for it: each run has a count of its own. What it sent in between counts as the last frames of a peer that leaves.

### Old and new builds

Protocols 20 and 21 do not mix. The frames have new tags. Each side reports the other's as an unknown tag to `onPlyFailure`, and
neither appears in the other's `peers`. So a join times out, and `:kuilt-session` has no chance to say that the versions differ.

### What a ply must do

- **End a link it cannot write to, in bounded time.** The composite has no timer. A frame that is on a stalled link
  alone holds later ones back until that link ends, or until 8 MiB wait. At ten messages of 100 bytes a second, that is an hour
  and a half. It happens when a path stalls with a frame on it and another comes up. `MeshSeam` and `:kuilt-nw` do this in about 10 s. These do not, or it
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

- **Tie a link to an admitted member (#1874).** Any device that a ply lists, and that has heard a member's `Hello`, can claim
  the same id and run. It then hears what is sent to that member. **It can also silence the member:** it sends a frame with a
  very high number under that run, and everybody who hears it takes the member's own frames for old ones, for as long as
  that run lasts. The member is not told. This needs `:kuilt-session`.

## What was checked

[A TLA+ model](../superpowers/formal/composite-order/README.md) tries every order of two or three sends over two plies, with
links lost and redialled, frames withdrawn, either device restarted, and either end late to see any of it. It has 19 scopes, up to
4,074,653 states, and the design holds in each. Each rule above has a variant without it that fails in at least one.

The model leaves out the limits and a hostile sender. `PlyLinkTableLimitTest` plays up to six greedy peers against an honest one,
at random. `PlyLinkTableScheduleTest` drives the real tables through the same
moves at random, and checks the same properties.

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
- **Each frame names the receiver's run,** for 8 bytes. Rejected: leaving it out of `Data`. The model held without it only because no
  scope had both a restart and traffic to somebody else.
- **A handshake on each link.** Rejected: a list of the plies in use, with a change counter. It lost frames when a link was
  redialled, and when a ply refused one list.
- **No table of past numbers.** Rejected: the next number of the last 256 runs. A count that begins at the seam's highest
  number does the same job.
- **What waits is limited in bytes, and the run that holds the most gives way** (#4518). Rejected:
  - 16 frames for each run: a slow path lost whatever it was behind by as soon as a fast one came up;
  - the run whose frame came last gives way: a greedy peer fills the room, and an honest one pays;
  - the oldest gives way: a greedy peer comes last, and an honest one pays.
- **No timer in the composite.** Rejected: giving up after a time. The ply knows its link, and the composite would guess.
- **One line to the app, and one coroutine that empties it** (#4533, #4518). Rejected:
  - a line for each sender: it waits in the same cases, and would need a table that a hostile peer can fill;
  - the readers take turns, as #4535 had it: a frame can also be let go by a link that ends, where no reader is at work and nothing
    may wait.
- **A `Start` says where the count began.** Rejected: leaving it out. The first frame to a new peer then waited for the slowest
  link, which breaks invariant 6.
- **A relaying ply is refused.** Rejected: letting it lose reach in silence.
- **The protocol number is 21.** Rejected: shipping with protocol 20.

## Open

- **How long may a stalled path hold up a healthy one?** With 16 frames it was 16 messages. With bytes it is until the ply ends the
  link, and some plies never do (*What a ply must do*). Enforcer of the present answer: test,
  `CompositeSequenceTest.whatAStalledPathOwesHoldsBackTheRestUntilItsLinkEnds` (#4518).
