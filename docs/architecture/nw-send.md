# Sending over `:kuilt-nw`: a peer that stops reading

A room of phones keeps talking while one of them goes quiet. A phone that walks out of range, or whose
app iOS has suspended, still has its connection open, but it has stopped reading. The others should
carry on without it, and the room should notice it is gone. Today, a desktop or Android sender waits
for that phone instead, and so does everyone it was sending to. An iPhone sender keeps filling its own
memory. This page says how a seam over `:kuilt-nw` sends, and proposes what it should do instead (#4368).

`:kuilt-nw` is the seam (`NwSeam`). It sits on one of two bindings: `SocketNwApi` in `:kuilt-nw-sockets`
(the JVM and Android) and `RealNwApi` (Apple's Network.framework).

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

**The two bindings disagree about what `send` waits for.**

- `SocketNwApi.send` returns once the operating system has taken the bytes, so it waits while the peer is
  not reading. A cancelled caller does not stop the write. The rest of the frame goes out "behind the
  caller's back", from a coroutine of the binding's own.
- `RealNwApi.send` hands the bytes to `nw_connection_send` and returns at once. It uses the completion
  only to close the link on an error. `NwApi.send`'s contract allows this: "this method does not wait for
  the transport's completion".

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

### #4368: one stalled peer holds up only itself, and only for so long (proposed, not decided)

The design below is the recommendation. The questions Iain has to answer are in § Open. The rejected
options are listed in § Settled, so that merging this decides them.

**Each peer's link gets its own outbound queue and its own writer.** The writer is a coroutine, and it is
the only caller of `NwApi.send` on its link. `broadcast` and `sendTo` add the frame to the queue of each
peer they send to, and return. So "accepted by the local transport", in `Seam`'s contract, means "in this
seam's queue for that peer". This is option (b) of
[`fabric-delivery-backpressure-design.md`](../fabric-delivery-backpressure-design.md#deadlock-the-trap-and-the-escape),
the per-link outbound pump, which that design proposed for in-memory fabrics. `LinkSeam` already runs one
for its single link. A stalled peer now holds only its own queue.

**The queue is limited in bytes, and a full queue closes the link.** If adding a frame would take a peer's
queue past `maxQueuedBytes`, the seam closes that link by the path it uses for a failed send
(`removeByConn`). The peer leaves `peers`, and a last remote re-forms the seam to `Weaving`. `broadcast`
still does not throw. `sendTo` throws an ordinary exception for the frame it could not queue, never a
cancellation. An empty queue always takes one frame, so a payload as large as `maxPayloadBytes` never
closes a healthy link. No frame is dropped while its link stays open. Frames are lost only when the link
closes, and `peers` shows that.

**A stall timer in the seam closes a link whose writer has been stuck for `stallBound`.** It closes the
link the same way. It covers a stalled peer that the app sends to too slowly to fill its queue. It lives in
the seam for the reason the `PathLost` grace does. The seam owns the injected scope, so the timer runs on
virtual time over `FakeNwApi`, and one timer serves both bindings.

**`NwApi.send` returns once the transport has taken the bytes, on both bindings.** `RealNwApi.send` would
wait for `nw_connection_send`'s completion, which the evidence above shows is a real backpressure signal.
Without that, an Apple writer never stalls, its queue never fills, and Network.framework's buffer keeps
growing. This changes `NwApi.send`'s KDoc: "does not wait for the transport's completion" becomes "waits
until the transport has taken the bytes, which is not the same as delivered".

What follows from these four:

- **No send of a caller's is ever left queued in a binding after its caller was cancelled.** A
  `broadcast` or `sendTo` waits on no peer, so a time limit has nothing to cut short, and a link never has
  two sends in flight. That leaves (b) of #4368, the pile-up, with no way in.
- **Hello first and goodbye last carry over.** The writer takes frames in queue order, so the hello goes
  first. The goodbye is queued last when a link retires. A link closed for a stall is disconnected without
  one, since its peer is not reading.
- **`flush` stays honest.** `NwSeam` does not override `flush` today, so it reports `Unsupported`. With a
  queue it must not report `Drained` until the queue has drained. `LinkSeam`'s barrier is the pattern.
- **The other fabrics.** `MeshSeam` (WebSocket, TCP) also sends to one link after another, so a
  `Connection` whose send waits would hold up its broadcasts the same way. A `MeshConformanceSuite`
  property, "a peer that stops reading does not hold up a broadcast to the others", would cover every
  mesh. That is a follow-up issue, not this change.

**Positive controls**, which the fix's PR must show red before and green after:

1. `StalledReaderBroadcastTest` in `:kuilt-nw-sockets` jvmTest, committed `@Ignore`d. Run without the
   `@Ignore` on `main`, it fails two of its three assertions after 32 s: A's broadcasts are held, and B
   misses frames. The third checks that C really stalled, and passes.
2. Over `FakeNwApi`, on virtual time: one connection's `send` never returns. The link is still in `peers`
   at `stallBound − 1 ms` and gone at `stallBound`, and the other peer gets every frame in between. To
   mutate it, remove the timer. The test must go red, because no other path closes that link.
3. Over `FakeNwApi`: stall one connection, then queue `maxQueuedBytes` plus one frame for it. Its link
   closes, `sendTo` throws something that is not a `CancellationException`, and the other peer's frames
   are untouched. To mutate it, skip the limit check. The test must go red.
4. In `appleTest`: `RealNwApi.send` toward a peer that has stopped reading does not return once about
   1 MiB is queued. The #4368 probe (e) is that test, minus its prints.

## Settled — don't reopen

These are proposed here. Merging this PR decides them.

- **Send to every peer at once and wait for all of them.** B gets its frame, but `broadcast` still never
  returns, so a caller's time limit piles frames up as before.
- **Send to every peer at once and do not wait.** Nothing would bound the memory any more, which is
  `RealNwApi`'s failure moved into the seam.
- **Fix it in each binding.** Each binding would need its own queue, limit and timer. `RealNwApi` runs on a
  GCD queue with no injectable clock, so its timer could not run on virtual time. Every future binding
  would have to build all three again.
- **Make a full queue wait (`SUSPEND`), as `LinkSeam`'s outbox does.** That limits memory, but once the
  queue is full the broadcast is held up again. With the stall timer it is held for up to `stallBound` on
  every call.
- **Throw from `sendTo` on a full queue and keep the link open.** For `broadcast` this leaves only a
  silent gap in that peer's stream, which #4368 rules out, or a throw from a call whose contract is best
  effort for timer-driven loops. Two rules for one condition is worse than one.
- **Leave stalls to the session's heartbeats.** They detect a peer that has stopped *sending*, not one
  that has stopped reading. They also exist only for apps that run a `Room`. The seam would still hold
  the broadcast up, and still buffer, until the room acted.

## Open

Each needs Iain's ruling (#4368):

1. **Where:** the per-peer queue and writer in `NwSeam`, as above, and not in the bindings?
2. **A full queue:** close the link, as above? Or should `sendTo` throw and leave it open?
3. **How much:** what default for `maxQueuedBytes` per peer? The kernels hold 0.5 to 0.8 MiB, and one
   frame may be 16 MiB. With the one-frame rule above, 4 MiB is proposed. A phone in a room of eight
   could then hold 28 MiB for stalled peers.
4. **How long:** what default for `stallBound`? 10 s, the `PathLost` grace, is proposed. Is it one knob
   with the grace or a second one?
5. **`NwApi.send`'s contract:** should `RealNwApi.send` wait for its completion, as above?
