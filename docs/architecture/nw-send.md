# Sending over `:kuilt-nw`: a peer that stops reading

A room of phones keeps talking while one of them goes quiet. A phone that walks out of range, or whose
app iOS has suspended, still has its connection open, but it has stopped reading. The others carry on
without it, and after ten seconds the room sees that it is gone. This page says how a seam over
`:kuilt-nw` sends, and what it does about a peer like that (#4368).

`:kuilt-nw` is the seam (`NwSeam`). It sits on one of three bindings: `SocketNwApi` in `:kuilt-nw-sockets`
(the JVM and Android), `RealNwApi` (Apple's Network.framework), and `BridgeNwApi`, which is the JVM's
`appleNwLoom` on a Mac, calling `RealNwApi` inside `libkuilt.dylib` over JNA.

## Invariants

1. **Everything a seam writes on one link goes out as hello, then data, then goodbye** (#4369). An
   echo of a forgotten count goes anywhere between the hello and the goodbye (#4372). Enforcer:
   a type, `NwLinkOrder`, through which every write passes, and `NwLinkOrderLincheckTest`.
2. **`NwApi.send` throws for a connection it knows to be closed** (#2455). Enforcer: tests,
   `NwSendFailurePathTest` on Apple and `SocketNwApiTest` on the JVM.
3. **`NwApi.send` returns once the transport has taken the bytes, and not before.** Enforcer: tests,
   `NwSendWaitsForTheTransportTest` on Apple, `BridgeNwApiStalledSendRealDylibTest` on the bridge.
4. **Only a link's writer calls `NwApi.send` on it, one call at a time.** Enforcer: review. `handOver` is
   `NwSeam`'s one call site.
5. **A peer that stops reading holds up a broadcast for at most `stallBound` of working path, and is then let
   go.** Outages come on top, each no longer than `wovenPathGrace`, and nothing limits how many. Enforcer: tests,
   `NwStalledPeerTest` and `NwReplacedLinkTest` on virtual time, `StalledReaderBroadcastTest` over real sockets.
6. **A link whose transport takes each hand-over within `stallBound` is not let go for a stall,** however much is
   queued. Enforcer: `NwStalledPeerTest`. This is about our transport and not about the peer: one that reads
   slowly but steadily can be let go (#4546, and *What it does not promise*).
7. **A frame that has been queued reaches the transport once, in the order it was queued, while its peer has a
   link.** The dedup may replace that link any number of times. Enforcer: `NwStalledPeerTest`, and
   `NwOutboxConcurrencyTest` on real threads. The exceptions are under *What it does not promise*.

## Current design

**Each link has a queue and one writer.** `broadcast` and `sendTo` put the frame on the queue of each peer
they send to (`NwOutbox`), and return. The link's writer is a coroutine that takes frames off in order and
hands them to `NwApi.send`. So "accepted by the local transport", in `Seam`'s contract, means "in this
seam's queue for that peer".

**A sender waits for room, and only while the link is moving.** The queue holds `maxQueuedBytes`, 4 MiB by
default. A sender whose frame does not fit waits, in turn. That is what paces a fast sender to a slow but
healthy peer. A broadcast offers its frame to every queue before it waits for any, so the peers with room
have it at once. A caller that gives up leaves its frame either queued or never sent.

**A link that takes nothing for `stallBound` is let go.** That is 10 s by default. The writer hands over at
most 64 KiB at a time, so even one large frame shows progress as it goes. What is timed is one hand-over.
The depth of the queue is never judged. No reading speed is known to be enough to be kept. The transport can
take nothing for 10 s while the peer goes on reading, and then a healthy link is let go
([measured](#a-slow-reader-measured-4546)). Letting go is `api.disconnect` first and the eviction second.
Cancelling the write alone would leave its bytes in Network.framework, and the socket open.

**A peer dropped for a stall is refused for a while.** `NwLoom` redials after 250 ms, and a peer that is not
reading still says hello, so without this `peers` would flap for ever. While the peer is refused, any link
that resolves to it is disconnected. The first refusal lasts `stallBound`, and each repeat doubles it, up to
2 minutes. A peer that then goes 2 minutes without a stall starts again from the beginning. Nothing on the
wire says any of this.

**When the dedup replaces a link, its queue goes to the front of the winner's.** The senders waiting for room
move with it. One frame stays: the one the writer has started on. Part of it may be out already, and a
goodbye in the middle of a frame would be read as the frame's own bytes. So the old link finishes that
frame, all of it and not only the 64 KiB in flight, and then says goodbye. Until then the winner writes nothing, because
its frames come later in the order. It is waiting and not stalled, so its stall timer does not run. The wait
ends however the old link does: with the frame out, a stall, a disconnect or a closed seam.

**That wait has a limit of its own, `replacementBound`, 30 s by default.** Taking one piece just inside each
`stallBound` is enough to avoid a stall, and a 16 MiB frame has 257 pieces. So when the 30 s are up, the old link is
disconnected, and the winner sends the frame again from its start.

- **It is one total, and progress does not extend it.** It runs from the moment the old link is replaced. If the
  winner is itself replaced while it waits, the frame it waits for is the same one, and the clock runs on.
- **A winner that has begun a frame of its own, and is then replaced, gets 30 s too.** So a waiting sender may be
  held once for each link that was replaced partway through a frame, and each time only after a newer link had
  its turn. One budget for them all was rejected. Once spent, it would cut a link that had only just begun a
  frame, and lose finished frames ahead of it (see *What it does not promise*).
- **The last piece is not begun in the final `stallBound` of the wait.** A last piece may have arrived once it is
  handed over, so it can be neither sent again nor cut off. Begun any later, it could outlast the 30 s. The link is
  cut off instead, so a cut-off can come from 20 s on. With `replacementBound` no longer than `stallBound`,
  that is at once, and a last piece already out may take up to `stallBound`.
- **It is not a stall.** The peer is on another link, so it is not refused, and its next back-off is no longer. The
  winner's own stall timer starts with its first write.

**If the old link dies partway through that frame, the winner sends the frame again, first.** The far end
threw its part away with the link. The exception is a frame whose last piece had been handed over. The far
end may have all of it, so it is not sent again.

**A path that is out is not a stall.** While a link is `PathLost` its stall clock stands still, and
`wovenPathGrace` decides how long to wait. When the path comes back, the clock goes on from where it was. The grace
starts again with each outage, so if the clock did too, a path that goes in and out would keep a dead link for ever.

If the path was out for part of the time, the peer is let go and may come back at once, the first time. It is
remembered as a stall all the same, so if it happens again within 2 minutes the peer is refused, as for any stall.
Without that, a peer that never reads would come and go for ever on a path that keeps dropping. Only a stall counts:
a link that is replaced, or lost to an outage, does not. An outage is often noticed late, and a transport takes a while to get going again after one, so
the peer may be healthy. The cost is that a healthy link can be let go soon after an outage, with what it had queued,
if it had been stuck for most of a `stallBound` before the outage was noticed.

**A retired link is kept until its writer is done, and then for 2 s (`drainBound`).** That is the wait for the far
end's goodbye. If the far end is partway through a frame when the 2 s are up, the link is kept for that one frame,
for as long as it moves within `stallBound`, and then for 2 s more. Whole frames that go on arriving do not extend
it: an end that has retired a link begins no frame on it, so they say that the far end still lives on this link and
has not heard. Closing the link is what tells it.

**The receiver puts links in the order the sender used them.** Frames on the live link wait for the tail of every
link that is draining, whatever its rank. Among the draining links the rank says which came first: dedup keeps the
link with the greater rank ([`nw-rejoin.md`](nw-rejoin.md)), so a peer moves only to a link that has one, and frames
wait for the tail of every link with a lower one. A live link that is replaced goes on
waiting for the links it was waiting for. A live link that is lost keeps its place too: it, and every link before
it, comes ahead of the links after it. One order is still wrong (see *What it does not promise*).

**A link opened before we last evicted the peer is refused.** The far end may have retired it before that, and may
still hold older frames until its tail comes. Anything new we sent on it would be delivered ahead of them. That
includes a link the seam has not heard of yet but the binding has (#4492): a peer that has gone would otherwise come
back for a moment, when the hello it sent earlier is read. A refused link settles no endpoint, and the far end sees
it close, so the loom dials again (`NwRefusedLinkRedialTest`). Once a link has said whose it is, or has gone, nothing
is kept of it here. The seam remembers the last 1024 peers it lost, and `NwLossRecord` says what forgetting one costs.

**Everything is under one lock.** Each queue is guarded by the lock that says which link a peer is on. So
choosing a link and queueing on it are one step, and so are replacing a link and moving its queue. Nothing
suspends under it, and no coroutine is woken under it.

**The three settings** are parameters of `NwLoom` and of every factory: `maxQueuedBytes`, `stallBound` and
`replacementBound`. Their defaults are starting values to tune, and were not derived from a measurement.

### What follows

- **Memory.** Each peer's queue holds at most `maxQueuedBytes`, or one larger frame alone, up to
  `maxPayloadBytes` (16 MiB). On top come the frames of senders that are waiting, which are theirs, and the
  kernel's buffers, which were under 1 MiB in every measurement below. A broadcast's frame is one array
  shared by every queue.
- **A frame larger than `maxQueuedBytes`** goes onto an empty queue only. Later senders do not overtake it.
- **`flush` waits, and still answers `Unsupported`.** It returns once each writer has passed what was queued
  before the call. The transport has those bytes then, but `NwApi` does not say whether a disconnect throws
  them away. So `flush` never says `Drained`.
- **A close throws the queues away.** Before the queues, a `sendTo` that returned had reached the transport.
  Now it may not have, so call `flush` before `close`. `SeamRoom` does that for its own leave message.

### What it does not promise

- **A frame can be lost with its link.** That goes for whatever is queued when the peer's last link goes.
- **One frame can go missing while its peer stays in `peers`.** Its last piece had been handed to a link that was
  then replaced, and that link went before the transport said it had taken the piece. The frame may have arrived, so
  it is not sent again. `sendTo` has returned and later frames arrive. A frame of 64 KiB or less is one piece, so
  that can be any small frame in flight at that moment. The seam logs a warning, `nw.seam.frame-dropped`, with the
  peer, the link and the size, and does nothing else: a replicated structure catches up, and closing the live link
  would lose more. It logs the same if the link that would have sent the frame again has gone too. #4481 would end it.
- **Goodbyes that cross can lose the last few frames** on the replaced link, as before (#4369). Both ends
  close, and a close can arrive ahead of the bytes before it. `NwSeam.endDrain` has the argument.
- **A disconnect loses the last of what the transport had taken.** Over Apple's loopback, cancelling a link
  lost the last 48 to 64 KiB of what `send` had already returned for, in three runs of three. A stall, a cut-off
  link and a seam that closes all lose their tail this way. A cut-off link has had at least two 64 KiB pieces of
  its unfinished frame taken since it was replaced, so its tail is that frame, and the frame is sent again. On a
  transport that keeps more than that, a finished frame just ahead of it could be lost.
- **Cutting off an old link also ends the other direction on it.** The far end may have been finishing a frame of
  its own there. It sends that again on the new link, by the same rule, but its tail is exposed as above.
- **Order across two links has a limit.** The receiver holds 256 frames for the older link's tail. Past that
  it delivers them out of order, with a warning. The winner waits for the older link's last hand-over, so
  this takes an older link whose transport is 256 frames behind.
- **A hello that arrives after another link's frames reorders, with no failure at all.** If the sender starts on
  link 2 and moves to link 1, and the receiver reads link 1 first, nothing has told it that link 2 exists.

  This was so before the queues. #4481 would end it, with a number on every data frame. An eviction that only the
  sender has made used to reorder too. It no longer does: the sender's hello on the next link says that it has
  dropped a peer, so the receiver moves there and holds the new frames for the old link's tail (#4372).
- **A silent pause can cut a retired link.** If nothing at all moves for `drainBound`, and the last thing heard
  ended a whole frame, a small frame still on its way is lost.
- **A peer that reads slowly but steadily can be let go.** It happens when the sender outruns the reader for long
  enough to fill the buffers between them. The seam sees only what its own transport takes, and that can stop for
  10 s while the peer reads. What to do about it is open (#4546).
- **A peer that does not collect `incoming` looks like one that has stopped reading**, because it has. After
  10 s with full buffers it is dropped.
- **A stalled peer does not see itself refused.** Its own seam publishes us at each redial and drops us
  again. A peer that reads its socket again hears the close. One that never does hears nothing.
- **A peer that restarts may be refused at first**, for up to the back-off, if its old link stalled here.
- **A stalled hello holds up one of the seam's loops** for up to `stallBound` of working path. Its first bytes fit the
  transport's buffers in every case measured.

### What it did before, measured (#4368)

This is why the queues exist. Three looms on loopback on a Mac, before any of the above. A broadcasts, B reads, and C never collects `incoming`, so C's binding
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

An iPhone XS (iOS 18.7) and an iPhone 17 Pro, with a Mac as the third peer, all on one Wi-Fi network, 2026-12-25.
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

Two looms over `RealNwApi` on one Mac, on loopback, with the default settings, 2026-12-26. One sends 1 KiB frames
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

## Future

### #4572, step 5: `:kuilt-nw` moves onto the shared mesh

A phone falls asleep in the middle of a game. Today two pieces of code know what to do about that, one for phones that
find each other nearby and one for everything else. Each has fixes that the other lacks. This step leaves one.

**The idea.** `NwSeam` goes, all 3,286 lines. `:kuilt-nw` keeps what only it knows: how to find a phone, dial it, and
listen. Each connection becomes a `Connection`, and the mesh of [`link-layer.md`](link-layer.md) does the rest. The mesh
first learns what `NwSeam` does better, in parts 1 and 2.

**What a person sees change:**

- **A slow phone stays.** It says how much it has read, so it is no longer cut for being slow (#4546).
- **A phone that wakes waits out no refusal.** Today the others refuse it for at least 10 s after they let it go. That now
  starts only when a phone stalls twice within two minutes.
- **A phone joins `peers` once it has answered.** Today its greeting is enough, whether or not it has read ours.
- **A new link carries data one crossing later.** Both ends wait for the other's `Open`.
- **Old and new builds do not meet over `:kuilt-nw`.** Each refuses the other's first frame. It is one `ProtocolVersion` step.

**Part 1: the mesh gets a queue for each peer.** Built. It changed every mesh, TCP and WebSocket included, and no wire. "Before" below is
before this part.

- **`broadcast` returns once the frame is queued for every peer.** It offers the frame to each queue before it waits for
  any, and it waits while a queue is full. That is `maxQueuedBytes`, 4 MiB, as ruled for nw. Before, a mesh's `broadcast` waited until its
  slowest peer had room.
- **`sendTo` still returns once the transport has the whole frame,** and throws `PeerNotConnected` if the
  peer goes first. A link that breaks with another to take over does not throw while the frame is to be sent again.
  It takes its turn behind what is queued. It has one target, so it holds up nobody but its caller. Three senders in this
  repository count on that wait to drop stale messages in favour of newer ones: `Quilter`'s acks, `SeamRoom`'s relay and
  `GossipSeam`. On nw this is new: there `sendTo` returns from the queue today.
- **A caller that sends to many peers in turn with `sendTo`** lets one stopped peer hold up all the rest for up to 10 s. Raft,
  its relays, `RoomHubSeam.broadcast` and the servers' client lists did that. Each now sends to every peer independently
  (#4726, #4728, #4741, #4751).
- **The queue belongs to the peer, not to a link.** One writer for each peer takes a frame and sends it on the link that
  is live by then. So when a link is replaced, nothing has to move, and frames keep their order.
- **It lasts as long as the peer is in `peers`.** The step that takes a peer off ends its queue and its writer. A peer that
  comes back gets a new one, and never old frames.
- **The frame in hand stays on the old link.** The writer waits for it. If the old link ends before the last piece was
  offered to the transport, the writer sends the whole frame again on the new one. If the last piece was offered, nobody can know, so it
  is not sent again. That is nw's rule. `PacedConnection` says which it was.
- **Nothing can follow a goodbye.** Choosing a link and marking it in use are one step under the lock. The writer
  puts the goodbye behind its last frame as it leaves a link, and does not wait for it. On a link that the writer is not on, the goodbye goes at once. Before, a mesh's frame could
  fall behind the goodbye when a link was replaced at the wrong moment.
- **A cancelled `sendTo` takes its frame out of the queue,** unless its first piece was offered. Otherwise a relay that
  gives up on one frame and sends the next would pile them up. A `broadcast` frame that is queued stays. A cancelled `broadcast` takes its
  frame back only where it still waits for room.
- **From `NwOutbox` come** the turns of senders that wait for room, and a frame over 4 MiB, which goes onto an empty queue alone.
- **A session of two sends through the same queue** for its one peer, with the same 4 MiB (#4834). Its `sendTo` returns once the frame
  has room, as its `broadcast` does.
- **What had arrived on an older link comes first.** Newer links' frames from that peer wait until the app has it all, however the old
  link ended. [The rule](#what-had-arrived-on-an-older-link-comes-first) is below. With two old links draining, the newer one's frames wait
  for the older one's tail too. The mesh does all of this since #4572, step 2, and nw had the last part before.
- **`close` throws the queues away, and `flush` waits for them.** `Seam.close` must not wait. So an app that
  broadcasts and closes has to call `flush` in between, as on nw today. A mesh's `flush` says `Drained` where every link's transport can
  tell, as TCP can. A peer that goes meanwhile does not count against the answer (ruled 2026-12-28): it took its frames with it, and a close after
  that loses none. So a hub with nobody left says `Drained`. A torn seam says `Failed`. nw follows when it moves.
- **A frame too large for the link that is live when its turn comes** is skipped, and `sendTo` throws `PayloadTooLarge`. The peer stays.

**When a replaced link is cut.** A mesh used to cut it 2 s after the swap, whatever it was doing, and so cut slow links in the middle of a frame.
Now it has nw's rule, told by `PACED`'s reports:

1. While a frame of ours on it is unreported, or the far end is inside a frame, the link has its own 10 s stall clock. It also stays while our
   app has still to read what arrived there, since the far end may have no room for the rest.
2. After that it has 2 s for the far end's goodbye. Whole frames do not extend this: they say that the far end has not heard of
   the swap, and the close is what tells it.
3. After 30 s in all it is cut (`MeshLimits.drainLimit`).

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
would hold back its peer's new one for 10 s and not 2 s. That was found while building it.

**Both goodbyes do not end the wait.** Such a link stays until what we wrote on it is reported, within the same 10 s and 30 s. A mesh used to
close it at once, and a transport whose close drops what is on its way then lost whole frames.

A cut can lose up to one window, 256 KiB, of frames that were handed over and never reported. They are not sent again, since
some may have arrived.

**When the peer itself is let go in the middle of a frame,** what happens to the frame depends on its link. The live link has just ended, and
the rest of the frame goes with it. A replaced link that is still there finishes the frame, as `PacedConnection` does today, and it may still
arrive. In neither case is it sent again when the peer comes back.

**What part 1 costs.** A broadcast frame can now be lost while it is queued, where a TCP or WebSocket mesh had already given it to the
transport. `broadcast` never reported a lost frame, so no exception goes away. A server may hold up to 4 MiB for each client: for 10 s if it has
stopped, and for as long as it is slow if it is slow. Once a slow peer's queue is full, it sets the pace of every
broadcast, as it does today. The size is `MeshLimits.maxQueuedBytes`, and `KtorMeshClientLoom`, `KtorHubLinkLoom`, `MuxServerLoom`, `hostedMesh`
and `hostedOverlay` pass it on. `MeshEvent.FramesLost` tells the app what a peer lost, once for all that it lost at one time. Each frame counts for 128 bytes more than its own, which is about what it costs in memory. Without
that, 4 MiB of 20-byte frames took 25 MiB of heap.

**A small frame waits behind what is queued ahead of it.** On a link of 1 MB/s, 4 MiB take about 4 s. So with a full queue a heartbeat's answer or a
Raft message comes that late. `DEFAULT_MESH_MAX_QUEUED_BYTES` says what follows.

**Part 2: a way in for a fabric that has many links,** beside `greeted` for two peers. Built, as `fabricMesh`. Nearby takes it too.

| The fabric gives | The mesh gives back |
|---|---|
| each `Connection`, as it opens | what became of it: live, a duplicate, this very peer, from before the peer was let go, refused after a stall and until when, or not opened and why |
| `EmptyRoster.Waits`: the session is `Weaving` while nobody is there. Nearby gives `WaitsThenEnds`, and is over when its last peer leaves. | `peers` and `state` |
| its roles and its availability, which change while it lives | `capability`, with the rest worked out from the links |
| its limits: the stall, one path outage (10 s for nw), the queue | an event for each stall, swap, dropped frame and failed link, for the fabric to log, and a snapshot of each link (`Mesh.links`) for `dumpFormationState` |

**Part 3: what `:kuilt-nw` keeps.**

- **`NwConnection`** is one connection as a `Connection`. One coroutine reads the binding's single stream and hands each
  chunk to its own link. It never waits for an app, because a paced far end sends no more than its window. A link that
  sends too much before it has opened is cut.
- **`LinkTraits`:** encrypted, no answer to a flush, and a path that is watched from `connectionStates`.
- **`NwLoom`** dials, listens and redials as now. It keeps the map from an endpoint to a peer, so `settledEndpoints` moves
  there.
- **One dial for each endpoint at a time.** The next waits until the last one has opened or failed, and 10 s at most, since a
  dial can hang with neither. Otherwise a sleeping phone would collect a half-open link every few seconds. The redial jitter
  stays, because both ends dial.
- **`NwLoom` does not dial a peer that it lists.** A phone that wakes dials once its own mesh has let the peer go. Its `Open` says so, and
  the new link wins. Today there is one exception. A phone that was only dialled has not learned which endpoint the other is, so it dials it once more, though it
  lists it. A sighting that came with the peer's id says enough: the loom takes it as settled while that id is in `peers`. Only a sighting
  without an id is still dialled. The loom cannot know whom it dials there, so it names nobody, and the nonce chooses.
- **An end that doubts the link to a peer it still lists says so as it dials,** on nw and on every other mesh. The next paragraphs say why.
- **`maxPayloadBytes` is `null` until a link is open,** as on every mesh. On nw it is a constant today.
- **The settings keep their names.** `replacementBound` is the 30 s above.

**A dead link that both ends hold.** A link dies, and neither end has noticed. If one end dials now, the new link has the same number as the dead one, and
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
link the 2 s of a link that is probably dead. If our app reads nothing for that long, up to one window of what the far end sent is lost, as [above](#4572-step-5-kuilt-nw-moves-onto-the-shared-mesh).
Our own side keeps its 10 s. If both ends dial at once, each in doubt, both have the 2 s.

**Built in the mesh:** a dial names the peer with `Mesh.addLink(conn, redialOf = peer)`. `MeshConformanceSuite` has `aLinkThatNeitherEndKnowsIsDead`
beside `aLinkThatOneEndKnowsIsDead`, and `aHealthyLinkThatIsDialledAgain` for the wrong guess, from one end and from both. Step 5 makes `NwLoom` keep to the rule.

**What goes, and why it is safe:**

| Goes | Because |
|---|---|
| `NwHello`, `Echo`, the count in the seam, `NwLinkRank` | `Hello` and `Open` say what is needed, and nothing is kept |
| `NwLinkOrder` | `Open` comes before data by construction, and part 1 says what keeps the goodbye last |
| `NwOutbox` and its hand-over | the peer's queue |
| the back-off after a first stall | see below |
| the registry audit and the `nw.seam.inbound-silent` warning | They look for a peer that is listed and cannot be reached. `Open` keeps such a peer out, and `PACED` ends such a link 10 s after anything is sent on it. |

**The back-off starts at the second stall.** It was ruled in on 2026-12-24 for a peer that goes on greeting and reads nothing.
That is an app that hangs while its networking runs on. It would come back at each redial, take a window of data, and be let go
10 s later, for ever. A frozen phone is another matter. It answers nothing, so once let go it is not listed again until it is
awake. The two look alike at the first stall and not after it. So the first one costs no refusal, as already on nw
when the path had been out. A second within two minutes refuses the peer for 10 s, and each one after that doubles it, up to
2 minutes. In the runs on real phones, a woken phone had to wait for the back-off to end, and was back 4 to 11 s after it woke. Now
it waits for the next dial, at most about 6 s. The refusal comes before `Open`, so the
far end never lists us, and the mesh says whom it refuses (`Mesh.refused`), so that the fabric does not dial in vain.

"Within two minutes" runs from the end of the last refusal, as on nw today. Counted from the stall itself, a peer that had been refused for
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

This does not keep a hanging app out for good. It is listed for 10 s or more between two refusals, as on nw today. The record is the
mesh's, so it works where one mesh outlives a link: nw, `hostedMesh`, `hostedOverlay` and the voters of a cluster. A `MuxServerLoom` makes a mesh for each link, and
stays without a back-off, as now.

**The order to build it in.** Each is a PR of its own, and only the fifth changes a wire.

1. The model `nw-link-loss`, with a queue for each peer, the new cut, and `Open`. Run on 2026-12-28, before any code. No frame comes
   twice and none is lost without an excuse, at two links and at three. The order holds too, but for an `Open` that is
   read late, which [has a rule now](#a-link-that-is-still-opening-may-have-been-first). The model found [one more late frame](#what-had-arrived-on-an-older-link-comes-first), and part 1 now has a rule for it.
2. Built: the peer's queue and the new cut in the mesh, and the order of what had arrived on older links. `aMemberThatStopsReading` also asks
   that the others go on hearing while one peer's window is full.
3. Built: Raft and `RoomHubSeam.broadcast` send to each peer independently, in order for each. No wire change.
4. The way in for a fabric, with nw's stall, rejoin and replaced-link cases brought over as mesh tests. An end that dials a peer it still lists counts
   a drop first, and `MeshConformanceSuite` gets the case of a link that neither end knows is dead. **Built so far:** both of those, the
   back-off from the second stall, and what `addLink` answers.
5. `:kuilt-nw` moves, and the old classes go in the same PR. Each test of `NwSeam` moves, or the PR says what covers it now.
6. Two iPhones and a Mac run `spike/stalled-reader.sh` again, before the release. It measures how long a woken phone takes, and how fast one large
   transfer is.

**Not known yet.** A paced link carries at most 256 KiB for each round trip. At 20 ms that is 13 MB a second, and at 100 ms
2.6 MB. Today nothing limits it but the transport. Each end names its own window, so nw can ask for a larger one if the
phones show the need. No run has been made over AWDL.

**What stays as it is.** One order of events can still deliver a late frame out of place, and #4481 would end it: an `Open`
that is read [more than 2 s late](#a-link-that-is-still-opening-may-have-been-first). A frame whose last piece was on a link that broke can still go missing.

#### What had arrived on an older link comes first

A phone sends "1" and its link breaks. "1" has arrived, but the app at the other end is busy and has not read it. That end lets the phone go.
The phone dials again and sends "2". The app gets "2" and then "1".

The meshes did this until step 2 of the build order. Nothing was draining, so the new link's frames waited for nothing, while "1" was still in the
lost link's buffer. `NwSeam` does not, since one loop reads all its links in the order the bytes came. Part 3 gives each link a buffer of
its own, and so would bring it to nw. [The model](../superpowers/formal/nw-link-loss/README.md#one-queue-for-each-peer-4572-2026-12-28) found it (`peerLeftLiveTwo`).

**The rule.** An older link is finished only when the last frame that had arrived on it is in the app's inbox. Until then, newer links' frames from that peer
wait in the hold. It does not matter how the link ended, or whether the peer left `peers` meanwhile. Only the receiver has to know, so
no wire changes. The rule also ends a second order, which was known: what had arrived on a replaced link that was then cut.

**A seam that ends with its last peer** (`peerMesh`) waits too. The peer goes from `peers` at once, and the seam ends once the app's inbox has the last
frame. An app that takes none of the waiting frames for 10 s ends it as well, with an error, as in a link of two. Our own `close` waits for nothing.

**If the last peer is lost, only its own frames are not waited for.** Those of the others are, and also what it had sent before it once left in good order and
came back. With nothing else left, the seam ends at once, and what had arrived from the lost peer goes with it. The seam gives the same reason either way:
it has never said whether its last peer left or was lost.

**What the hold does.** It keeps 256 frames or 4 MiB for each peer, whichever comes first, and a frame counts as read once the hold has it. When the hold is full, the next frame waits in the
link's own room and does not count. The far end then sees no progress, and cuts the link after 10 s. So how the hold empties and what
it does when full decide whether a healthy link lives.

- **It empties one frame at a time.** What arrives meanwhile goes behind. No lock of the whole seam is held while a frame waits for the app.
- **Full, it still takes one more frame now and then:** every third of this seam's own `stallBound`, about 3 s. The far end then
  hears of progress, and keeps the link.
- **But not when the app has stopped.** It takes the extra frame only if a frame has gone to the app or been read by it since the last one, or none was waiting to. So an app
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
longer with a slower app, and with every other link that takes its turn. Such a frame may have 16 MiB, though the hold has 4 MiB already. If the newer link ends as well, what it left is one more tail.

**The limit.** The far end cuts by its own `stallBound`. If that is much shorter than ours, 3 s say, it can still cut a healthy link while the hold is
full.

**Measured on 2026-12-28,** in throwaway tests of `MeshSeam` on virtual time: two peers flood a hub, one's link is replaced, and the
app takes 20 frames a second.

| The hold | Frames of 1 KiB | Frames of 100 bytes |
|---|---|---|
| empties at once under the seam's lock, and early at 256, as before | **both peers cut** | **both peers cut**, and out of order |
| empties one at a time, and waits when full | nobody cut | **the new link cut** |
| the same, and takes one more frame every 3 s | nobody cut | nobody cut, 277 frames held at most |

#### A link that is still opening may have been first

Two phones dial each other at one moment. Phone A has link 1 open first and sends "hello" there. Then it has link 2 as well, which wins, and it
sends "3, 2, 1" there. A frame of link 1 is sent again by the radio, so phone B has link 2 open first. Its app gets "3, 2, 1" and then "hello".

**The rule.** When the first frame of a link is here, it and those behind it wait for each link from that peer that is still opening. Such a link counts if
our `Open` on it is out, since the far end writes nothing before it has read that. The wait ends when each has opened or failed, and 2 s after that
first frame at most. If several links wait, each waits for 2 s at most, also for what an older one waits for.

**The first frame fixes the set.** The far end had this link when it wrote that frame. Our `Open` on a link that begins to open later goes out after that. So
the far end reads it when it has this one already, and writes there only if the later one is newer. The model finds no order that this set does not catch, with `LinkRank` or with the drop count that nw
has today.

**It was fixed as the link opened, at first, and with three links that is too early.** Say the far end has link 1. Link 3 opens here, and then our `Open`
goes out on link 2. The far end says there that it trusts link 1, so link 2 gets no higher number than link 3. The far end can then move from 1 to 2 to 3,
and write on each. Of 10,000 random meetings with five dials 5 were out of order with that rule, and none of 43,000 with this one.

**At most 16 places are kept for opening links in one peer's line.** A link beyond that is not waited for, and its frames come late, as after the 2 s. An
honest pair with two paths and a dial from each end has four links. Before the limit, a peer with 3,000 links took 14 s and held the mesh's
lock for up to 0.5 s. It now takes 0.6 s and 7 ms, as it does without the rule.

**Only the frames wait.** The peer is in `peers`, the dial returns, sends go out, and the path is watched. For the far end a frame that waits here is read,
as any frame in the hold:

- **The far end hears of progress until the hold is full,** at 256 frames or 4 MiB. After that it hears of one more frame every 300 ms, or each third of our `stallBound`
  if that is less. So a far end whose own `stallBound` is 1 s keeps the link, though ours is 10 s. With frames of 16 MiB up to seven are held after 2 s, 112 MiB (calculated).
- **A far end that has 4 MiB queued** sends 256 frames, or all of it if its frames are larger than 16 KiB, into the wait, and the rest stays in its queue. A `broadcast` there may wait up to 2 s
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
again, and 0 to 58 of the redials. `MeshCrossingDialsTest` runs 200 meetings of each kind. The counts on real radios
come with nw's move.

### #4513: the in-memory fabric, and what the other meshes do

`MeshConformanceSuite.aMemberThatStopsReading` asks every mesh for what this page rules for `NwSeam`: a
member that stops reading does not keep the others from hearing, and is let go. A harness whose fabric falls
short says in which way, and the test checks that claim. What was measured on 2026-12-25, but for WebSocket, which is as of step 3 of
[`link-layer.md`](link-layer.md):

| Mesh | Others go on hearing | The member is let go |
|---|---|---|
| `NwSeam`, on the fake binding and on sockets | yes | yes |
| `MeshSeam` in memory and over TCP | yes, and without a pause while 4 MiB queue for the member | yes |
| `MeshSeam` over WebSocket | the same | yes, with or without a ping |
| `GossipSeam` over an in-memory `peerMesh` | yes | yes |
| `InMemoryLoom`, `CompositeLoom` over it | **no** | **no** |

- **`MeshSeam` has a queue for each peer** (#4572, step 2 of the order above). Before, it sent to every link at once and `broadcast` waited for the
  slowest (#4402). A stalled peer now delays the others only once its queue is full, and by one limit at most. The limit is
  `MeshLimits.stallBound`, 10 s. It runs from the last sign that the far end still reads, so a peer that reads slowly but
  steadily stays (#4546, [`link-stall.md`](link-stall.md)). A `sendTo`
  whose link is dropped or fails throws `PeerNotConnected` (#4519). A queue was rejected for it then, since `broadcast` would
  mean "queued" and need a real `flush`, a back-off and a rule for replaced links. Step 5 above overturned that: nw needs all three, and moves
  onto it. All three are built.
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
  closed.** Rejected:
  - **Never wait, and close a full link.** The sender would never be paced. A fast sender would close healthy
    links: 16 KiB broadcasts at 1 000 a second fill 4 MiB in about 0.4 s toward a reader taking 5 MB/s. Every
    app would have to pace itself against a limit it cannot see.
  - **Keep sending to one peer after another, and add only the stall timer.** Every stall would still hold up
    each peer after it in the registry, and which peers those are changes from run to run. A caller's time
    limit would still leave frames in the binding.
- **`maxQueuedBytes` is 4 MiB and `stallBound` is 10 s, as values to tune.** `stallBound` is its own setting.
  Rejected: sharing the `PathLost` grace, which answers a different question.
- **A stalled peer is refused for a back-off, with no wire change.** Rejected: publishing a peer only once it has
  answered our hello, which costs a `ProtocolVersion` and a round trip in every formation. Also rejected:
  letting `peers` flap.
- **`send` waits until the transport has taken the bytes**, on every binding, and the bridge waits on a
  callback. Rejected: blocking one of the bridge's threads for each stalled link.
- **A replaced link may hold back its winner for 30 s in all, and is then disconnected.** The winner sends the
  unfinished frame again, whole. Rejected: no limit, under which a 16 MiB frame could hold the winner for about 43
  minutes.
- **A replaced link's queue moves to the winner.** Raft and `Room` frames share it, and no CRDT snapshot can
  recover them. Rejected: keeping every queue within the receiver's 256-frame hold.

With the move to the shared mesh (#4572, step 5). @keddie approved two of these on 2026-12-28: the back-off from the
second stall, and the queue in every mesh.

- **The back-off starts at the second stall.** Rejected: from the first, which keeps out a phone that has just woken. Also rejected:
  none, since an app that hangs would then be back every 10 s.
- **`sendTo` waits for the transport, and `broadcast` for the queue.** Rejected: both return from the queue, as on nw before. Then a sender that
  keeps only its newest message piles up old ones.
- **`close` does not wait for the queues.** `Seam.close` forbids it, and the suite checks.
- **The queue belongs to the peer.** Rejected: a queue for each link, whose frames move when the link is replaced. That is
  `NwOutbox`, where a sender can be waiting on one queue while its frame goes to another.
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

- **What shows that a link is moving?** Today it is what our own transport takes, and that cuts healthy slow readers.
  `MeshSeam` goes by the far end's reports, and nw will with step 5 (#4546).
