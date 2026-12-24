# Sending over `:kuilt-nw`: a peer that stops reading

A room of phones keeps talking while one of them goes quiet. A phone that walks out of range, or whose
app iOS has suspended, still has its connection open, but it has stopped reading. The others should
carry on without it, and the room should notice it is gone. Today, a desktop or Android sender waits
for that phone instead, and so does everyone it was sending to. An iPhone sender keeps filling its own
memory. This page says how a seam over `:kuilt-nw` sends, and proposes what it should do instead (#4368).

`:kuilt-nw` is the seam (`NwSeam`). It sits on one of three bindings: `SocketNwApi` in `:kuilt-nw-sockets`
(the JVM and Android), `RealNwApi` (Apple's Network.framework), and `BridgeNwApi`, which is the JVM's
`appleNwLoom` on a Mac, calling `RealNwApi` inside `libkuilt.dylib` over JNA.

## Invariants

1. **Everything a seam writes on one link goes out as hello, then data, then goodbye** (#4369). Enforcer:
   a type, `NwLinkOrder`, through which every write passes, and `NwLinkOrderLincheckTest`.
2. **`NwApi.send` throws for a connection it knows to be closed** (#2455). Enforcer: tests,
   `NwSendFailurePathTest` on Apple and `SocketNwApiTest` on the JVM.

The invariants #4368 would add are in § Future, with the tests that would enforce them.

## Current design

**A broadcast sends to one peer after another, and waits for each.** `NwSeam.broadcast` walks the
registry and calls `NwApi.send` for each peer in turn, and `sendTo` makes the one call. Neither has a
queue of its own, and neither has a timer for a send.

**The bindings disagree about what `send` waits for.**

- `SocketNwApi.send` returns once the operating system has taken the bytes, so it waits while the peer is
  not reading. A cancelled caller does not stop the write. The rest of the frame goes out "behind the
  caller's back", from a coroutine of the binding's own.
- `RealNwApi.send` hands the bytes to `nw_connection_send` and returns at once. It uses the completion
  only to close the link on an error. `NwApi.send`'s contract allows this: "this method does not wait for
  the transport's completion".
- `BridgeNwApi.send` calls the dylib's `nw_send` over JNA inside `withContext(Dispatchers.Default)`, and the
  export runs `runBlocking { runtime.send(...) }`. It blocks a thread only for as long as `RealNwApi.send`
  takes, which today is no time.

**Over the socket binding, a sender is paced by its slowest reader.** Every `send` waits, so a sender goes
no faster than the slowest peer it broadcasts to. That is what holds it up when a peer stops. It is also
what keeps a fast sender from burying a slow but healthy one. Over the two Apple bindings a sender is not
paced at all, and Network.framework's buffer takes up the difference.

**Nothing gives up on a peer that has stopped reading.** The seam's two timers cover other cases. The
`PathLost` grace (`wovenPathGrace`, 10 s) covers a path this device lost, and `drainBound` (2 s) covers a
link being retired. TCP keeps probing a closed window for ever, and `PskSocketLink` leaves liveness "to the
layer above".

### What that does, measured (#4368)

Three looms on loopback on a Mac. A broadcasts, B reads, and C never collects `incoming`, so C's binding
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
| Suspended iPhone (not run) | Apple's TN2277 says that a suspended app's socket stays open until the system "may choose to reclaim" it, and gives no time. Until then, to its peers it is the stalled reader above. |

## Future

### #4368: a stalled peer holds up the others only for a while, and then it is let go (proposed, not decided)

What is decided by merging this, and what Iain still has to choose, are kept apart. The parts every option
below shares come first. The choice that matters most, how a sender is paced, comes after them. § Open
lists the questions.

**Shared by every option: each link gets its own outbound queue and its own writer.** The writer is a
coroutine, and it is the only caller of `NwApi.send` on its link. `broadcast` and `sendTo` put the frame on
the queue of each peer they send to. "Accepted by the local transport", in `Seam`'s contract, then means
"in this seam's queue for that peer". This is the per-link pump of option (b) in
[`fabric-delivery-backpressure-design.md`](../fabric-delivery-backpressure-design.md#deadlock-the-trap-and-the-escape),
which that design proposed for in-memory fabrics, and which `LinkSeam` runs for its one link. What a full
queue does is the pacing choice below, and it is not (b)'s plain `SUSPEND`.

- **The writer hands the binding at most 64 KiB at a time.** `NwApi.send` carries raw bytes, and framing is
  the seam's, so a 16 MiB frame goes out as 256 writes. Each one that returns is progress the seam can see,
  even inside one large frame.
- **A link is given up by disconnecting it first, then forgetting it.** `removeByConn` alone only takes a
  link out of the seam's maps, since the failed send it serves means the binding has already let the link
  go. A stalled link is still alive in its binding. Forgotten without a disconnect, its socket would leak,
  its writer would stay parked in `send` for ever, the far end would never hear a close, and `NwLoom` would
  redial beside it. So it follows `onGraceExpired`: `api.disconnect`, then `removeByConn`. That applies to a
  stall and, under option B below, to a full queue. A disconnect also ends a `send` in flight: the socket
  binding closes the socket under it, and Network.framework fails its pending sends with `ECANCELED`.
- **Every binding's `send` waits until the transport has taken the bytes.** `RealNwApi.send` would wait for
  `nw_connection_send`'s completion, which the table above shows is a real backpressure signal. Without it
  an Apple writer never waits, its queue never fills and Network.framework's buffer grows instead.
  `NwApi.send`'s KDoc changes: "does not wait for the transport's completion" becomes "waits until the
  transport has taken the bytes, which is not the same as delivered".
- **The bridge must not hold a thread while it waits.** Once `RealNwApi.send` waits, each stalled link would
  block one of `BridgeNwApi`'s `Default` threads for up to the stall bound. A room with as many stalled links
  as the machine has cores would stop every coroutine on `Default`, and `NwNativeRuntime.release` would
  wait for each blocked call before destroying the runtime. So the dylib gets a send that reports its
  completion through a callback, as it already reports bytes and closes, and `BridgeNwApi.send` suspends on
  that. Moving the bridge's sends to `Dispatchers.IO` would be a stopgap, and it would still block threads.
- **A dedup loser's queue moves to the winner.** When dedup retires a link, the frames still waiting in its
  queue move to the front of the winner's queue. Only the 64 KiB write in flight finishes on the loser,
  followed by its goodbye. The far end then reads the loser's frames up to some frame, and the winner's from
  the next one on, which is the order its ordering hold expects. Without the move, a loser's tail could be a
  whole queue: 4 MiB of 1 KiB frames is about 4 096 frames. The receiver's hold buffers 256 frames and then
  lets them out of order, and that breaks order between healthy peers at exactly the join burst #2425 was
  about. `drainBound` (2 s) assumes a tail a few frames long, so on a link slower than about 2 MB/s it would
  cut the loser off with frames still queued, and they would be lost.
- **A stalled peer is kept out for a while before it may come back.** After A lets C go, `NwLoom` redials
  after 250 ms (`INITIAL_REDIAL_BACKOFF`). C's seam writes its hello from the loop that hears a link open,
  whether or not its own reader is moving, so A would publish C again. Its queue fills, the link stalls and
  is closed, and the cycle repeats. `peers` would flap once per stall bound, at a TLS handshake and up to a
  queue of memory each time, and the room would never see C as gone. This was read in the code, not run.
  The proposal is a **quarantine**: after A closes a link to C for a stall, A disconnects any link that
  resolves to C for a back-off. The back-off starts at the stall bound and doubles on each repeat, to a
  ceiling. No wire change is needed. A C that has resumed reading waits out the rest of its back-off. § Open
  asks whether a stronger answer is wanted.

**The choice: how a sender is paced.** Over the socket binding a sender is paced by its slowest reader today,
and the queues change that. A sender that never waits fills a slow but healthy link's queue, and a full queue must then either
wait or end the link. Two `sendTo`s of 16 MiB in a row to a healthy phone would do it. So would 16 KiB
broadcasts at 1 000 a second to a reader taking 5 MB/s: a 4 MiB queue fills in about 0.4 s, and then the
link closes, the peer redials, and it happens again. Three options:

- **A. Pace on progress (recommended).** The queue is limited in bytes (`maxQueuedBytes`). A sender whose
  frame does not fit waits for room, which is pacing as today, but only while that link is moving. A link
  whose writer has had no write return for `stallBound` is disconnected. Progress is counted in writes,
  not queue depth, so a slow link that moves is never closed. A link would have to move less than 64 KiB in
  `stallBound` to be called stalled: about 6.5 KB/s at 10 s.
  - For: a slow but healthy peer is never cut off, memory is limited, and a stalled peer holds others up
    for at most `stallBound`, once. With the quarantine it does not come back to do it again.
  - Against: a stalled peer still holds a broadcast for up to `stallBound`, and B gets nothing new from A in
    that time. With concurrent writers, a broadcast waits for its slowest moving peer, not for the sum of
    them all.
- **B. Never wait, and close a full link.** `broadcast` and `sendTo` return once the frame is queued. A
  frame that does not fit disconnects the link, and `sendTo` then throws an ordinary exception, never a
  cancellation. The stall timer stays, for a peer the app sends to too slowly to fill its queue.
  - For: a stalled peer never holds anyone, not even for a moment.
  - Against: the sender is never paced. A fast sender closes healthy links, as above, and `peers` flaps for
    a reason that is the sender's own. Every app would have to pace itself against a limit it cannot see.
- **C. Keep today's sends one after another, and add only the stall timer.** `sendOn` would disconnect a
  link whose `send` has not returned for `stallBound`.
  - For: the smallest change, and pacing is as it is today.
  - Against: every stall still holds every peer after it in the registry for up to `stallBound`, and which
    peers those are changes from run to run. A broadcast takes the sum of its peers' times, not the longest.
    A caller's time limit still leaves frames queued in the binding until the timer fires. That shortens
    (b) of #4368 to `stallBound`, but does not remove it.

**What else follows, under A**

- **Memory.** For each peer, the queue holds at most `maxQueuedBytes`, or else one frame of up to
  `maxPayloadBytes` (16 MiB) when that frame is all it holds. On top of that come the write in flight
  and the kernel's buffers, which were under 1 MiB in every measurement above. A broadcast's frame is one
  array shared by every queue, so broadcasts cost what the fullest queue holds, not the sum of the queues.
  `sendTo` frames are each the caller's own, so those add up over the peers. Under B the same limits hold.
  Under C the binding holds what it holds today.
- **A frame larger than `maxQueuedBytes`** goes onto a queue only when the queue is empty, and otherwise
  waits for it to empty. So a `maxPayloadBytes` payload is carried to a healthy peer, at the pace of that
  peer.
- **No caller's send is left in a binding after the caller was cancelled.** A caller waits only for room in
  a queue, so cancelling it leaves its frame either queued or not sent, and a link never has two sends in
  flight. (b) of #4368 has no way in. A broadcast cancelled partway through still reaches only some of the
  peers, as it does today.
- **Hello first and goodbye last carry over.** The writer takes frames in queue order. The goodbye is
  queued last when a link retires. A link closed for a stall is disconnected without one, since its peer is
  not reading.
- **`flush` stays honest.** `NwSeam` does not override `flush` today, so it reports `Unsupported`. With a
  queue it must not report `Drained` until the queue has drained. `LinkSeam`'s barrier is the pattern.
- **The other fabrics.** `MeshSeam`, which the full-mesh looms build (`webSocketMeshLoomJoin` among them),
  also sends to one link after another. A `Connection` whose send waits would hold its broadcasts up the
  same way. A `MeshConformanceSuite` property, "a peer that stops reading does not hold up a broadcast to the
  others", would cover every mesh, and is a follow-up issue rather than this change. The 2-peer looms,
  such as `TcpLoom`'s, build a `LinkSeam`, whose one link has nobody else to hold up.

**Positive controls**, which the fix's PR must show red before and green after:

1. `StalledReaderBroadcastTest` in `:kuilt-nw-sockets` jvmTest, committed `@Ignore`d. C reads 64 frames and
   then stops. Without the `@Ignore`, on `main`, it fails four of its five assertions after 30 s: A's
   broadcasts are held up, B misses frames, A never drops C, and C never hears the close. The fifth, that C
   read its 64 frames, holds. "Send to every peer at once, no limit" would pass the first two and fail the
   next two. Its 30 s has to exceed `stallBound` plus the time to send 32 MiB.
2. Over `FakeNwApi`, on virtual time: one connection's `send` never returns. At `stallBound − 1 ms` the link
   is still in `peers`, and at `stallBound` it is gone and `disconnect` was called on it. The other peer
   gets every frame in between. To mutate it, remove the timer: the test must go red.
3. Over `FakeNwApi`: a connection whose `send` returns slowly but steadily is never closed, however long
   the sender waits. This is the case that tells A from B. To mutate it, count queue depth in place of
   writes: the test must go red.
4. Over `FakeNwApi`: after a stall close, C's redial within the back-off is disconnected, and `peers` stays
   without C. To mutate it, remove the quarantine: the test must go red.
5. In `appleTest`: `RealNwApi.send` toward a peer that has stopped reading does not return once about 1 MiB
   is queued, and returns when the peer reads. Probe (e) on #4368 is that test, minus its prints.

## Settled — don't reopen

These are proposed here. Merging this PR decides them. Of options A, B and C above, the two Iain does not
choose join this list when he rules.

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

Each needs Iain's ruling (#4368):

1. **Pacing:** A (wait while the link moves, close after `stallBound` without progress), B (never wait,
   close a full link) or C (today's sends plus a stall timer)? A is recommended.
2. **Limits:** what defaults for `maxQueuedBytes` and `stallBound`? 4 MiB per peer and 10 s are proposed.
   Is `stallBound` its own setting, or the `PathLost` grace?
3. **Coming back:** the quarantine above, or something stronger? The stronger one publishes a peer only
   once it has answered our hello, so a peer that does not read is never published at all. That is a wire
   change, with a `ProtocolVersion` bump, and it adds a round trip to every formation. Or accept the flap?
4. **`NwApi.send`'s contract:** should `RealNwApi.send` wait for its completion, with a completion callback
   in the dylib so that `BridgeNwApi` does not block a thread?
5. **A dedup loser's queue:** move it to the winner, as above, or keep every queue within the receiver's
   256-frame hold and leave `drainBound` as it is?
