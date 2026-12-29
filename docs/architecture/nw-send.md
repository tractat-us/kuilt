# Sending over `:kuilt-nw`: a peer that stops reading

A room of phones keeps talking while one of them goes quiet. A phone that walks out of range, or whose
app iOS has suspended, still has its connection open, but it has stopped reading. The others carry on
without it, and after ten seconds the room sees that it is gone. This page says how a seam over
`:kuilt-nw` sends, and what it does about a peer like that (#4368).

**`:kuilt-nw` sends as every mesh does (#4572).** `NwSeam` gives each connection to the shared mesh of
[`link-layer.md`](link-layer.md), and what this page says of sending holds for TCP, WebSocket and in memory too.
What only `:kuilt-nw` does is under [*What `:kuilt-nw` adds*](#what-kuilt-nw-adds).

It sits on one of three bindings: `SocketNwApi` in `:kuilt-nw-sockets`
(the JVM and Android), `RealNwApi` (Apple's Network.framework), and `BridgeNwApi`, which is the JVM's
`appleNwLoom` on a Mac, calling `RealNwApi` inside `libkuilt.dylib` over JNA.

## Invariants

1. **Everything a seam writes on one link goes out as greeting, then data, then goodbye** (#4369). Enforcer: `FormedLink`,
   which gives the link only once the greeting is through, and tests: `MeshPeerQueueTest`, `MeshReplacedLinkTest`.
2. **`NwApi.send` throws for a connection it knows to be closed** (#2455). Enforcer: tests,
   `NwSendFailurePathTest` on Apple and `SocketNwApiTest` on the JVM.
3. **`NwApi.send` returns once the transport has taken the bytes, and not before.** Enforcer: tests,
   `NwSendWaitsForTheTransportTest` on Apple, `BridgeNwApiStalledSendRealDylibTest` on the bridge.
4. **Only one coroutine at a time calls `NwApi.send` on a link.** Enforcer: `PacedConnection`, which is the one caller of
   `NwConnection.send`.
5. **A peer that stops reading holds up a broadcast for at most `stallBound` of working path, and is then let
   go.** Outages come on top, each no longer than `wovenPathGrace`, and nothing limits how many. Enforcer:
   `MeshConformanceSuite.aMemberThatStopsReading` on every mesh, `StalledReaderBroadcastTest` over real sockets.
6. **A peer that goes on reading is not let go for a stall, however slowly it reads** (#4546), within the two limits of
   [`link-stall.md`](link-stall.md). Enforcer: `SeamConformanceSuite.slowReadersAreKept`.
7. **A frame that has been queued reaches the transport once, in the order it was queued, while its peer has a
   link.** That link may be replaced any number of times. Enforcer: `MeshReplacedLinkTest`, and `MeshPeerQueueTest`. The
   exceptions are under *What it does not promise*.
8. **An app gets a peer's frames in the order in which they were sent, whatever links they came on.** Enforcer: `MeshLinkOrderTest`,
   `MeshOpeningLinkTest`, and `NwCrossingDialsTest` with looms that dial each other.

## Current design

### How a mesh sends

- **`broadcast` returns once the frame is queued for every peer.** It offers the frame to each queue before it waits for
  any, and it waits while a queue is full. That is `maxQueuedBytes`, 4 MiB.
- **`sendTo` still returns once the transport has the whole frame,** and throws `PeerNotConnected` if the
  peer goes first. A link that breaks with another to take over does not throw while the frame is to be sent again.
  It takes its turn behind what is queued. It has one target, so it holds up nobody but its caller. Three senders in this
  repository count on that wait to drop stale messages in favour of newer ones: `Quilter`'s acks, `SeamRoom`'s relay and
  `GossipSeam`.
- **A caller that sends to many peers in turn with `sendTo`** lets one stopped peer hold up all the rest for up to 10 s. So Raft, its relays,
  `RoomHubSeam.broadcast` and the servers' client lists send to every peer independently (#4726, #4728, #4741, #4751).
- **The queue belongs to the peer, not to a link.** One writer for each peer takes a frame and sends it on the link that
  is live by then. So when a link is replaced, nothing has to move, and frames keep their order.
- **It lasts as long as the peer is in `peers`.** The step that takes a peer off ends its queue and its writer. A peer that
  comes back gets a new one, and never old frames.
- **The frame in hand stays on the old link.** The writer waits for it. If the old link ends before the last piece was
  offered to the transport, the writer sends the whole frame again on the new one. If the last piece was offered, nobody can know, so it
  is not sent again. `PacedConnection` says which it was.
- **Nothing can follow a goodbye.** Choosing a link and marking it in use are one step under the lock. The writer
  puts the goodbye behind its last frame as it leaves a link, and does not wait for it. On a link that the writer is not on, the goodbye goes at once.
- **A cancelled `sendTo` takes its frame out of the queue,** unless its first piece was offered. Otherwise a relay that
  gives up on one frame and sends the next would pile them up. A `broadcast` frame that is queued stays. A cancelled `broadcast` takes its
  frame back only where it still waits for room.
- **Senders that wait for room have turns.** A frame over 4 MiB goes onto an empty queue alone, and later senders do not overtake it.
- **A session of two sends through the same queue** for its one peer, with the same 4 MiB (#4834). Its `sendTo` returns once the frame
  has room, as its `broadcast` does.
- **What had arrived on an older link comes first.** Newer links' frames from that peer wait until the app has it all, however the old
  link ended. [The rule](#what-had-arrived-on-an-older-link-comes-first) is below. With two old links draining, the newer one's frames wait
  for the older one's tail too.
- **`close` throws the queues away, and `flush` waits for them.** `Seam.close` must not wait. So an app that
  broadcasts and closes has to call `flush` in between. A mesh's `flush` says `Drained` where every link's transport can
  tell, as TCP can, or the far end's reports do (#4908). A peer that goes meanwhile does not count against the answer (ruled 2026-12-28): it took its frames with it, and a close after
  that loses none. So a hub with nobody left says `Drained`. A torn seam says `Failed`. nw's links cannot tell, so they go by the reports.
- **A close right after the last frame used to lose it on nw.** The far end is still reading, its next report meets a connection that is gone,
  and the TCP reset that answers it throws away what the far end's kernel holds. Network.framework cannot close one direction only
  over TLS with a pre-shared key (`NwHalfCloseProbeTest`), so nothing but the wait helps. `NwGoodbyeArrivesTest` shows it.
- **A frame too large for the link that is live when its turn comes** is skipped, and `sendTo` throws `PayloadTooLarge`. The peer stays.

**When a replaced link is cut.** Three rules decide it, and `PACED`'s reports are what they go by:

1. While a frame of ours on it is unreported, or the far end is inside a frame, the link has its own 10 s stall clock. It also stays while our
   app has still to read what arrived there, since the far end may have no room for the rest.
2. After that it has 2 s for the far end's goodbye. Whole frames do not extend this: they say that the far end has not heard of
   the swap, and the close is what tells it.
3. After 30 s in all it is cut (`MeshLimits.drainLimit`, which is `replacementBound` in nw's factories).

**A link that is probably dead has 2 s and not 10.** Say a phone wakes. Its peer has let it go and dialled again, and the phone has just sent
something on the old link, which is dead. Step 1 alone would keep that link for 10 s, and the phone would hear nothing on the new one until then. But each
`Open` says whether its sender has a link to us that it trusts. If the far end says on a new link that it has none, the old link has 2 s to show a report, or if it
owes none, the next piece of its frame. One is enough: after it, the link has the full 10 s again,
inside the 30 s. This goes for every link to that peer that was open here before the new one began to greet. One that opened since may be healthy, and not open at
the far end yet as it wrote that.

**What that can cost.** The far end may have doubted a link that is healthy. It is cut all the same when
nothing is reported for 2 s. Its far app may be busy for that long, or a piece of 64 KiB may take that long on a slow link. Then the
frames that were handed over and not reported are lost, one window at most. A frame that was still waiting goes out on the new link.

**Our own goodbye does not count in step 1.** A cut loses nothing with it, since the end of the link says the same. If it counted, a dead link
would hold back its peer's new one for 10 s and not 2 s.

**Both goodbyes do not end the wait.** Such a link stays until what we wrote on it is reported, within the same 10 s and 30 s. Closing it at once
would lose whole frames on a transport whose close drops what is on its way.

A cut can lose up to one window, 256 KiB, of frames that were handed over and never reported. They are not sent again, since
some may have arrived.

**When the peer itself is let go in the middle of a frame,** what happens to the frame depends on its link. The live link has just ended, and
the rest of the frame goes with it. A replaced link that is still there finishes the frame, and it may still
arrive. In neither case is it sent again when the peer comes back.

**What the queue costs.** A broadcast frame can be lost while it is queued, and `broadcast` does not report it. A server may hold up to 4 MiB for each client: for 10 s if it has
stopped, and for as long as it is slow if it is slow. Once a slow peer's queue is full, it sets the pace of every
broadcast. The size is `MeshLimits.maxQueuedBytes`, and `KtorMeshClientLoom`, `KtorHubLinkLoom`, `MuxServerLoom`, `hostedMesh`
and `hostedOverlay` pass it on. `MeshEvent.FramesLost` tells the app what a peer lost, once for all that it lost at one time. Each frame counts for 128 bytes more than its own, which is about what it costs in memory. Without
that, 4 MiB of 20-byte frames took 25 MiB of heap.

**A small frame waits behind what is queued ahead of it.** On a link of 1 MB/s, 4 MiB take about 4 s. So with a full queue a heartbeat's answer or a
Raft message comes that late. `DEFAULT_MESH_MAX_QUEUED_BYTES` says what follows.

### A peer that stalls again is refused for a while

**The back-off starts at the second stall.** It was ruled in on 2026-12-24 for a peer that goes on greeting and reads nothing.
That is an app that hangs while its networking runs on. It would come back at each redial, take a window of data, and be let go
10 s later, for ever. A frozen phone is another matter. It answers nothing, so once let go it is not listed again until it is
awake. The two look alike at the first stall and not after it. So the first one costs no refusal. A second within two minutes refuses the peer for 10 s, and each one after that doubles it, up to
2 minutes. In the runs on real phones, before the move, a woken phone had to wait for the back-off to end, and was back 4 to 11 s after it woke. Now
it waits for the next dial, at most about 6 s. The refusal comes before `Open`, so the
far end never lists us, and the mesh says whom it refuses (`Mesh.refused`), so that the fabric does not dial in vain.

"Within two minutes" runs from the end of the last refusal. Counted from the stall itself, a peer that had been refused for
two minutes would be forgiven for them. The stall itself takes another 10 s to find, and that is not held against the peer. The app's own policy is asked first, so a stranger who names a refused peer hears what any stranger hears.

**A peer that came back and kept up starts again from the beginning.** TCP and WebSocket do not say when their path is out. There an
outage of 10 s with data on its way looks like a far end that has stopped, at both ends. Three healthy voters, after six
outages of 12 s with 25 s of good network between, needed 79 to 92 s to have all their links back, where 8 s would do. So the mesh looks at how long
the link that stalled had been good: from when it opened to when the silence began. That is the last report that started its clock again, or
the next hand-over after a time in which nothing was unreported. With 10 s or more, this stall is a first one.

A peer whose network was out keeps up as soon as it is back. An app that hangs takes what fits in a buffer, and stops. **A link on which nothing
is sent is good too.** Two followers of one Raft leader have such a link. When only reports counted, they refused each other from the second outage
on. `MeshAfterOutagesTest` has voters and a client of a host, and `VoterMeshOutagesTest` runs a real voter mesh with Raft.

With less than 10 s of good network between, outages still add up. So do the two slow cases of
[`link-stall.md`](link-stall.md) that are not kept: a network under about 6.5 KB a second, or 13 while both ends send, and an app that takes less than one frame in 10 s from a link.

**How well that tells an app that hangs.** A report says what the far end's mesh has taken in, not what its app has read, and that mesh
takes in 256 frames before it waits for the app. Under virtual time (`MeshHungAppTest`):

| The app that hangs | Refused |
|---|---|
| more than about 26 frames a second | from the second stall on |
| fewer, and it comes back on the same seam | from the third stall on, since its buffers are full by then |
| less than one frame in 10 s | never. It is let go about 10 s after each next frame |
| fewer, and it comes back with a new seam each time | never. It is listed for as long as its buffer lasts. A heartbeat finds it |

This does not keep a hanging app out for good. It is listed for 10 s or more between two refusals. The record is the
mesh's, so it works where one mesh outlives a link: nw, `hostedMesh`, `hostedOverlay` and the voters of a cluster. A `MuxServerLoom` makes a mesh for each link, and
stays without a back-off, as now.

### A dead link that both ends hold

A link dies, and neither end has noticed. If one end dials now, the new link has the same number as the dead one, and
the nonce chooses. Half the time it chooses the dead link. Both ends then drain the healthy one, and the next dial may go the same way.

**The rule: an end that dials a peer it still lists says in its `Open` that it has no link it trusts.** Then both ends move to the new
link. The peer stays in `peers`. Only the end that dials can do it, since nobody else knows that it did. The model has
the case: without the rule the pair can go on for ever, and with it both end on the live link
([`peerDoubtTieOne`, `peerDoubtOne`](../superpowers/formal/nw-link-loss/README.md#an-end-that-dials-although-it-lists-the-peer-4572-2026-12-28)).

It also holds if the far end has started again since the dead link opened, and we have not noticed. A model of its own checks the choice
([`link-rank/`](../superpowers/formal/link-rank/README.md)).

**Dial like that for a reason, and until one dial has opened:** the app has come back to the front, say, or the network has changed. Never on every
sighting. The rule makes each such dial win, so a loom that dialled at each sighting would swap a healthy link for a new one time and again. The model has
that too (`peerDoubtStormOne`).

**What a wrong guess costs.** If the old link was healthy, it is replaced and drained. The far end has heard that we do not trust it, so it gives that
link the 2 s of a link that is probably dead. If our app reads nothing for that long, up to one window of what the far end sent is lost, as [above](#how-a-mesh-sends).
Our own side keeps its 10 s. If both ends dial at once, each in doubt, both have the 2 s.

**Built in the mesh:** a dial names the peer with `Mesh.addLink(conn, redialOf = peer)`. `MeshConformanceSuite` has `aLinkThatNeitherEndKnowsIsDead`
beside `aLinkThatOneEndKnowsIsDead`, and `aHealthyLinkThatIsDialledAgain` for the wrong guess, from one end and from both. `NwLoom` keeps to the rule by never
naming a peer as it dials: it does not dial one that it lists. To dial with `redialOf` when the network has changed is
still [open](#open).

### What had arrived on an older link comes first

A phone sends "1" and its link breaks. "1" has arrived, but the app at the other end is busy and has not read it. That end lets the phone go.
The phone dials again and sends "2". The app gets "2" and then "1".

Nothing is draining there, so without a rule the new link's frames wait for nothing, while "1" is still in the
lost link's buffer. [The model](../superpowers/formal/nw-link-loss/README.md#one-queue-for-each-peer-4572-2026-12-28) found it (`peerLeftLiveTwo`).

**The rule.** An older link is finished only when the last frame that had arrived on it is in the app's inbox. Until then, newer links' frames from that peer
wait in the hold. It does not matter how the link ended, or whether the peer left `peers` meanwhile. Only the receiver has to know, so
no wire changes. The rule also ends a second order, which was known: what had arrived on a replaced link that was then cut.

**A seam that ends with its last peer** (`peerMesh`) waits too. The peer goes from `peers` at once, and the seam ends once the app's inbox has the last
frame. An app that takes none of the waiting frames for 10 s ends it as well, with an error, as in a link of two. Our own `close` waits for nothing.

**If the last peer is lost, only its own frames are not waited for.** Those of the others are, and also what it had sent before it once left in good order and
came back. With nothing else left, the seam ends at once, and what had arrived from the lost peer goes with it. The seam gives the same reason either way:
it has never said whether its last peer left or was lost.

**What the hold does.** It keeps 256 frames for each peer, and a frame counts as read once the hold has it. When the hold is full, the next frame waits in the
link's own room and does not count. The far end then sees no progress, and cuts the link after 10 s. So how the hold empties and what
it does when full decide whether a healthy link lives.

- **It empties one frame at a time.** What arrives meanwhile goes behind. No lock of the whole seam is held while a frame waits for the app.
- **Full, it still takes one more frame now and then:** every third of this seam's own `stallBound`, about 3 s. The far end then
  hears of progress, and keeps the link.
- **But not when the app has stopped.** It takes the extra frame only if a frame has gone to the app since the last one, or none was waiting to. So an app
  that has stopped is found out 10 s after the last report, as on any link.

**Which of two replaced links is older.** The two ends have to agree on it, so no clock is asked. Each link has a number that both ends make
from their two `Open`s, and the lower one is older. If the numbers are equal, neither end had lost or doubted a link in between. Then the one
with the larger nonce is taken as older. That is the order in which a mesh chooses its live link (`LinkRank`), and the model does the same.

**Whose progress counts: the seam's.** The app may be reading the other members while this one's old link stands still. That
is no fault of the app, and has one cause. The older link is still open, and its last frame is still on its way, for 30 s at most. Frames that
have arrived do not stand still, because the links take turns at the app's inbox. If only this member's progress counted, a slow old link would get the healthy
new one cut. The same goes for an app that has nothing to read and waits.

**How large the hold can get.** An older link leaves one window at most, 256 KiB. A small frame counts for at least 65 bytes, so that is up to 4,032
frames, and the frame that was in hand.

| The app takes | The tail lasts | The hold grows to |
|---|---|---|
| 20 frames a second, all from this tail | 3.4 minutes | about 317 |
| one frame each 3.4 s, all from this tail | 3.8 hours | about 4,300 |
| one frame each 3.4 s, and seven other members are as busy | 30 hours | about 32,500 |

**So there is no fixed limit,** in frames or in bytes. The hold grows by one frame each third of `stallBound` at most, for as long as the tail lasts. A tail lasts
longer with a slower app, and with every other link that takes its turn. If the newer link ends as well, what it left is one more tail.

**The limit.** The far end cuts by its own `stallBound`. If that is much shorter than ours, 3 s say, it can still cut a healthy link while the hold is
full.

**Measured on 2026-12-28,** in throwaway tests of `MeshSeam` on virtual time: two peers flood a hub, one's link is replaced, and the
app takes 20 frames a second.

| The hold | Frames of 1 KiB | Frames of 100 bytes |
|---|---|---|
| empties at once under the seam's lock, and early at 256, as before | **both peers cut** | **both peers cut**, and out of order |
| empties one at a time, and waits when full | nobody cut | **the new link cut** |
| the same, and takes one more frame every 3 s | nobody cut | nobody cut, 277 frames held at most |

### A link that is still opening may have been first

Two phones dial each other at one moment. Phone A has link 1 open first and sends "hello" there. Then it has link 2 as well, which wins, and it
sends "3, 2, 1" there. A frame of link 1 is sent again by the radio, so phone B has link 2 open first. Its app gets "3, 2, 1" and then "hello".

**The rule.** When the first frame of a link is here, it and those behind it wait for each link from that peer that is still opening. Such a link counts if
our `Open` on it is out, since the far end writes nothing before it has read that. The wait ends when each has opened or failed, and 2 s after that
first frame at most. If several links wait, each waits for 2 s at most, also for what an older one waits for.

**The first frame fixes the set.** The far end had this link when it wrote that frame. Our `Open` on a link that begins to open later goes out after that. So
the far end reads it when it has this one already, and writes there only if the later one is newer. The model finds no order that this set does not catch.

**It was fixed as the link opened, at first, and with three links that is too early.** Say the far end has link 1. Link 3 opens here, and then our `Open`
goes out on link 2. The far end says there that it trusts link 1, so link 2 gets no higher number than link 3. The far end can then move from 1 to 2 to 3,
and write on each. Of 10,000 random meetings with five dials 5 were out of order with that rule, and none of 43,000 with this one.

**At most 16 places are kept for opening links in one peer's line.** A link beyond that is not waited for, and its frames come late, as after the 2 s. An
honest pair with two paths and a dial from each end has four links. Before the limit, a peer with 3,000 links took 14 s and held the mesh's
lock for up to 0.5 s. It now takes 0.6 s and 7 ms, as it does without the rule.

**Only the frames wait.** The peer is in `peers`, the dial returns, sends go out, and the path is watched. For the far end a frame that waits here is read,
as any frame in the hold:

- **The far end hears of progress until the hold is full,** at 256 frames. After that it hears of one more frame every 300 ms, or each third of our `stallBound`
  if that is less. So a far end whose own `stallBound` is 1 s keeps the link, though ours is 10 s.
- **A far end that has 4 MiB queued** sends 256 frames and one window of 256 KiB into the wait, and the rest stays in its queue. A `broadcast` there may wait up to 2 s
  longer for room.
- **A far end that never finishes a link** costs each new link of its own 2 s, and nobody else's. An honest one can do that too: one of two paths dies
  just after the `Hello`s, or its app takes its time to admit the second link. If the link is a redial, the peer goes silent for up to 2 s though its
  old link was healthy. That is longer than Raft's default election timeout.

**If the new link is lost before the older one opens,** the peer has left, and the older link is refused as `Stale`. What was written there is lost. The
frames of the new link still come. It was so before the rule too.

**Counted on 2026-12-29,** in a throwaway test of two meshes on virtual time, 500 meetings a row. The two dial within 100 ms of each other. A trip takes 5 to
100 ms.

| Two first links | A run came late, before | After | First frame later, in how many | By how much, median and most |
|---|---|---|---|---|
| on one path, no frame sent again | 0 | 0 | 128 | 30 ms, 99 ms |
| on one path, one frame in 20 sent again after 200 ms | 16 | 0 | 179 | 89 ms, 432 ms |
| on two paths, no frame sent again | 0 | 0 | 177 | 68 ms, 190 ms |
| on two paths, one frame in 20 sent again | 20 | 0 | 214 | 98 ms, 461 ms |

If both ends redial in the middle of a session, a run came late in 0, 9, 0 and 12 of 500 before, and in none after. Some frame came later
in 129 to 190 of them, by 18 to 49 ms in the median. With the set fixed as the link opens, fewer waited: none on one path unless a frame was sent
again, and 0 to 58 of the redials. `MeshCrossingDialsTest` runs 200 meetings of each kind.

**Counted on nw too,** on 2026-12-29 and on virtual time, with two `NwLoom`s that find and dial each other. `NwCrossingDialsTest` is that rig. A trip takes 5 to
100 ms, and one piece in twenty is sent again after 200 ms. Of 500 runs each:

| What happens | A run came late, without the rule | With it |
|---|---|---|
| two phones meet | 7 | 0 |
| the network changes, and both dial again | 26 | 0 |
| a phone sleeps for 9 to 25 s and wakes | 268 | 0 |

A phone that wakes comes off worst because its radio has taken every call of the other one meanwhile, and all those links open at one moment. No frame came
twice in any run, and the two were together again in each. No run has been made on real radios.

### What `:kuilt-nw` adds

- **`NwConnection`** is one connection of a binding as a `Connection`. One coroutine reads the binding's single stream and hands each
  chunk to its own link. It never waits for an app, because a paced far end sends no more than its window. A link on which more than
  1 MiB waits unread is cut.
- **Its `LinkTraits`:** encrypted, no answer to a flush of its own, and a path that is watched from `connectionStates`. While the path is out a stall
  clock stands still, for `wovenPathGrace` in one outage at most.
- **`EmptyRoster.Waits`:** with nobody there the seam is `Weaving`, and it ends only with `close`.
- **`NwSeam` keeps which endpoint led to which peer.** An endpoint is settled, and not dialled, while its peer is in `peers` or is refused, or
  if it is this very phone. A sighting that came with the peer's id says enough. One without an id is dialled once.
- **One dial for each endpoint at a time.** `NwLoom` gives up one that has not connected after 10 s. The next waits until the last one has
  opened or failed, which the greeting's own limit of 10 s ends. Otherwise a sleeping phone would collect a half-open link every few seconds.
- **Redials have a jitter,** because both ends dial. Where both dial at once, and dial again with no wait, each refused link can cost the other
  end a drop in turn, and they go round.
- **A dial that was refused as `Stale` is made again at once.** Its link began before the peer was last let go.
- **`maxPayloadBytes` is the fabric's own number while nobody is there** (`largestFrame` of `fabricMesh`), and the smallest of the links' after that.
- **A connection that closes is read for 100 ms more.** The binding tells of bytes, of the close and of the state on three streams.

**The three settings** are parameters of `NwLoom` and of every factory: `maxQueuedBytes`, `stallBound` and
`replacementBound`. Their defaults are starting values to tune, and were not derived from a measurement.

**A `nw.seam.*` log line tells each step of it.** [`module.md`](../../kuilt-nw/module.md) lists them.

### What it does not promise

- **A frame can be lost with its link.** That goes for whatever is queued when the peer's last link goes. `nw.seam.frames-lost` says so.
- **A frame can go missing while its peer stays in `peers`.** Its last piece had been offered to a link that broke or was cut before the
  far end had reported it. The frame may have arrived, so it is not sent again. That is one window at most, 256 KiB. #4481 would end it.
- **A close loses the last of what the transport had taken.** Over Apple's loopback, cancelling a link
  lost the last 48 to 64 KiB of what `send` had already returned for, in three runs of three.
- **A frame can come out of order in one case:** an older link's `Open` is read
  [more than 2 s](#a-link-that-is-still-opening-may-have-been-first) after the newer link's first frame. #4481 would end that too.
- **A peer that does not collect `incoming` looks like one that has stopped reading**, because it has. After
  10 s with full buffers it is dropped.
- **A stalled peer does not see itself refused.** The refusal comes before our `Open`, so it does not list us. A peer that reads its socket hears
  the close. One that never does hears nothing.
- **A paced link carries at most 256 KiB for each round trip.** At 20 ms that is 13 MB a second, and at 100 ms 2.6 MB. Each end names its own
  window, so nw can ask for a larger one if phones show the need.

### What it did before, measured (#4368)

This is why the queues exist. Before them, three looms on loopback on a Mac. A broadcasts, B reads, and C never collects `incoming`, so C's binding
stops reading its socket. The evidence and the probes are in the comments on #4368.

| Case | What happens |
|---|---|
| Socket binding, 16 KiB frames | A's 560th broadcast never returns. Before that, about 8.7 MiB reached C: 512 frames in C's seam (`Spool` plus `deliveryStage`, 256 each), the rest in the two kernels' buffers. |
| Socket binding, 1 KiB frames | A hangs after 1 033 KiB. C's seam buffers count frames, not bytes, so small frames hang it sooner. |
| B's share | If C comes before B in A's registry, B gets nothing more. If C comes after B, B gets one frame for each of A's calls. The order is set by dedup and changes from run to run. |
| How long | For ever. 28 s on, C was still in `peers`, the seam was still `Woven` and the connection was still `Viable`. |
| A caller that sets a time limit | 300 broadcasts of 64 KiB, each with a 20 ms limit, left 300 more coroutines in A's binding and 18 to 20 MiB more heap. Every cancelled frame was still delivered to C once C read again. B never received the 300 cancelled frames when C came first. |
| `RealNwApi` toward a stalled reader | 512 MiB sent in 180 ms, with no error and no close. Process memory grew by 493 MiB, and all 512 MiB arrived once the reader resumed. Nothing limits it. |
| `nw_connection_send` whose completion is awaited | Stops after 832 KiB, the same depth as a socket write. The completion comes as soon as the reader resumes. |
| Suspended iPhone | Measured since, below. |

### On real iPhones, measured (#4368)

These runs were made before the move to the shared mesh. An iPhone XS (iOS 18.7) and an iPhone 17 Pro, with a Mac as the third peer, all on one Wi-Fi network, 2026-12-25.
One phone broadcast 64 KiB ten times a second, the other was stopped part-way, and the Mac went on reading. The
phones swapped places between runs. `spike/stalled-reader.sh` runs it again.

| How the phone was stopped | What happened |
|---|---|
| Another app opened in front of it (3 runs) | iOS resets its links when it suspends it, so it leaves `peers` within two seconds. It never becomes a stalled reader, and no broadcast took longer than 11 ms. |
| Its process frozen, its sockets left open (6 runs) | In four, the seam let it go after 10 s. One broadcast waited 3.4 s, because the phone's queue had filled, and the Mac heard nothing for at most 4.1 s. In two, iOS reset the link first. |

The Mac missed no frame in any run. A phone that woke was back in the sender's `peers` within 5 s. In three of the six frozen runs it
then left and came back every 2 to 4 s for a while, losing frames each time: it still held its old link as live, and the
duplicate-link rule kept that one. That rule has changed since, and the phones have been run again: see
[`nw-rejoin.md`](nw-rejoin.md#on-real-iphones-measured) (#4372).

No run was made over AWDL, or with a phone carried out of range.

### A slow reader, measured (#4546)

This is why a stall is now told by the far end's reports, and not by what our own transport takes. Before that, two looms over `RealNwApi` on one Mac, on loopback, with the default settings, 2026-12-26. One sends 1 KiB frames
as fast as the seam accepts them. The other app takes one frame after another at a steady rate, and never paused
for more than 0.2 s. Each run stopped at 150 s, and there were two of each.

| The reader takes | Let go after |
|---|---|
| 10 frames/s | 32 s, 29 s |
| 25 frames/s | 36 s, 38 s |
| 50 frames/s | 58 s, 27 s |
| 100 frames/s | 132 s, 59 s |
| 200 frames/s | 81 s, 137 s |
| 25 frames/s, offered 20 | not in 150 s |
| 100 frames/s, offered 50 | not in 150 s |

Each time, one hand-over of 1,029 bytes had not been taken for 10 s. So smaller pieces would not help. When the
sender offered less than the reader takes, no hand-over took more than 0.1 s. A real network has not been
measured, and may give other times.

### What the other meshes do (#4513)

`MeshConformanceSuite.aMemberThatStopsReading` asks every mesh for what this page says: a
member that stops reading does not keep the others from hearing, and is let go. A harness whose fabric falls
short says in which way, and the test checks that claim. What was measured on 2026-12-25, but for WebSocket, which is as of step 3 of
[`link-layer.md`](link-layer.md):

| Mesh | Others go on hearing | The member is let go |
|---|---|---|
| `:kuilt-nw`, on the fake binding and on sockets | yes | yes |
| `MeshSeam` in memory and over TCP | yes, and without a pause while 4 MiB queue for the member | yes |
| `MeshSeam` over WebSocket | the same | yes, with or without a ping |
| `GossipSeam` over an in-memory `peerMesh` | yes | yes |
| `InMemoryLoom`, `CompositeLoom` over it | **no** | **no** |

- **`MeshSeam` has a queue for each peer** (#4572). A stalled peer delays the others only once its queue is full, and by one limit at most. The limit is
  `MeshLimits.stallBound`, 10 s. It runs from the last sign that the far end still reads, so a peer that reads slowly but
  steadily stays (#4546, [`link-stall.md`](link-stall.md)). A `sendTo`
  whose link is dropped or fails throws `PeerNotConnected` (#4519).
- **Between two peers over WebSocket a send never waits.** Ktor's outgoing queue has no limit by default, so the frames for a
  stalled peer pile up in memory until something ends its session. On a mesh link at most one window waits there. That is a Netty server's write timeout
  after 10 s, or on any engine `KtorConnectionSource`'s ping after two periods, 30 s by default. A dialler
  pings only if its app sets `pingInterval`. A stall timer on `Connection.send` would never fire there.
- **Over TCP a waiting send blocks its thread.** Cancelling it does not free it, and `close`
  waits behind it. So a dropped link is cut with `Connection.abort`, which flushes nothing.
- **`GossipSeam` has a queue for each neighbour**, and its `peers` is the roster of the seam under it.

`:kuilt-nearby` and `:kuilt-webrtc` have no mesh harness, since each session joins two peers. Whether
`InMemoryLoom` should let a member go is not decided.

## Settled — don't reopen

Ruled on 2026-12-24 (#4368):

- **Pacing: a sender waits for room while the link moves, and a link with no progress for `stallBound` is
  closed.** Since #4546 the far end's reports say what progress is. Rejected:
  - **Never wait, and close a full link.** The sender would never be paced. A fast sender would close healthy
    links: 16 KiB broadcasts at 1 000 a second fill 4 MiB in about 0.4 s toward a reader taking 5 MB/s. Every
    app would have to pace itself against a limit it cannot see.
  - **Keep sending to one peer after another, and add only the stall timer.** Every stall would still hold up
    each peer after it in the registry, and which peers those are changes from run to run. A caller's time
    limit would still leave frames in the binding.
- **`maxQueuedBytes` is 4 MiB and `stallBound` is 10 s, as values to tune.** `stallBound` is its own setting.
  Rejected: sharing the `PathLost` grace, which answers a different question.
- **A stalled peer is refused for a back-off.** Rejected: letting `peers` flap. Publishing a peer only once it has answered our
  greeting was rejected here too, for its round trip. The shared greeting overturned that: `Open` keeps out a peer that cannot be reached.
- **`send` waits until the transport has taken the bytes**, on every binding, and the bridge waits on a
  callback. Rejected: blocking one of the bridge's threads for each stalled link.
- **A replaced link may hold back its winner for 30 s in all, and is then disconnected.** The winner sends the
  unfinished frame again, whole. Rejected: no limit, under which a 16 MiB frame could hold the winner for about 43
  minutes.
- **What was queued for a replaced link goes out on the winner.** Raft and `Room` frames share it, and no CRDT snapshot can
  recover them. Rejected: keeping every queue within the receiver's 256-frame hold.

With the move to the shared mesh (#4572). @keddie approved two of these on 2026-12-28: the back-off from the
second stall, and the queue in every mesh.

- **The back-off starts at the second stall.** Rejected: from the first, which keeps out a phone that has just woken. Also rejected:
  none, since an app that hangs would then be back every 10 s.
- **`sendTo` waits for the transport, and `broadcast` for the queue.** Rejected: both return from the queue. Then a sender that
  keeps only its newest message piles up old ones.
- **`close` does not wait for the queues.** `Seam.close` forbids it, and the suite checks.
- **The queue belongs to the peer.** Rejected: a queue for each link, whose frames move when the link is replaced. There
  a sender can be waiting on one queue while its frame goes to another.
- **Every mesh gets the queue.** Rejected: a switch for nw and Nearby alone. Then what a returned `broadcast` means would depend on
  the fabric.
- **Newer links' frames wait for all that had arrived on an older one,** and a full hold still takes a frame every third of `stallBound` while the app
  reads. Rejected: releasing the hold early when it is full, as before, which breaks the order; only waiting, which gets a healthy link cut; and
  dropping the rest of the tail, which loses frames that had arrived.
- **There is a queue, and not only the window of `PACED`.** The window alone takes 256 KiB before a sender waits, which is enough for small
  messages. A phone that streams 640 KB a second fills it in under half a second, and the others then wait out the 10 s.

Also rejected:

- **Send to every peer at once and wait for all of them.** B gets its frame, but `broadcast` still never
  returns, so a caller's time limit piles frames up as before.
- **Send to every peer at once and do not wait, with no limit.** Nothing would limit memory, which is
  `RealNwApi`'s failure moved into the seam.
- **Fix it in each binding.** There are three, each would need its own queue, limit and timer, and
  `RealNwApi` runs on a GCD queue with no injectable clock, so its timer could not run on virtual time.
  The seam already owns the `PathLost` timer for that reason.
- **A queue that waits when full, with no stall timer.** That is `LinkSeam`'s outbox. It limits memory, but
  once a stalled peer's queue is full the broadcast is held for ever, as today.
- **Throw from `sendTo` on a full queue and keep the link open.** For `broadcast` this leaves either a silent
  gap in that peer's stream, which #4368 rules out, or a throw from a call whose contract is best effort for
  timer-driven loops.
- **Leave stalls to the session's heartbeats.** They detect a peer that has stopped *sending*, not one that
  has stopped reading. They also exist only for apps that run a `Room`. The seam would still hold the
  broadcast up, and still buffer, until the room acted.

## Open

- **Which `redialOf`, and when?** A dead link that both ends hold is found only by a write. An app that comes back to the front, or a network that
  has changed, is a good reason to dial with `redialOf`. `NwLoom` does not yet.
- **How long does a woken phone take now, and how fast is one large transfer?** `spike/stalled-reader.sh` with two iPhones and a Mac
  measures both, and has not been run since the move. No run has been made over AWDL.
