# Sessions: who reads the wire

When a group of phones picks a host and starts a game, two parts of kuilt need to hear the same
connection. First the *lobby*, while the phones agree on a host. Then the *room*, for as long as they
play. If a message lands while one is handing over to the other, it must not vanish. So neither of them
listens: one *reader* does, for the whole life of the connection, and passes each message to whichever
of them it is for.

How the phones agree on a host is in [`host-election-design.md`](../host-election-design.md).

## Invariants

1. **At most one collector reads a seam's `incoming` at a time.** This is the `Seam.incoming` contract.
   Enforcer: a type. The lobby and the room hold a `SendOnlySeam`, which has no `incoming`, so a second
   reader in either does not compile. Review still has to catch two `SeamReader`s made over one seam.
2. **A frame a room invited finds that room open.** A host's `Commit` invites a `Hello`, and a joiner's
   `Hello` invites a `Challenge`. Each room opens before it sends, so neither answer can be early.
   Enforcer: tests. `SeamReaderTest` checks that a room of either role is open by the time `start`
   returns, and `AdoptionHandoverTest` forces the two schedules in an election that would lose a frame.
   [A TLA+ model](../superpowers/formal/election/README.md) checks the order for an election of three
   phones, under every timing. CI does not run it, and nothing checks that it still matches the code.
3. **A joiner's room goes on reading when its link comes back.** It loses no frame when the link healed in
   place, and a subscriber that has stopped collecting can't keep it from a new connection. Enforcer:
   tests, `ResumeReaderTest` and `StuckConsumerReconnectTest`. `StuckReconnectConcurrencyTest` runs the
   second on real threads, with `-Pconcurrency.stress.tests=true`.

## Current design

### One reader for a seam's whole life

**What changes hands is where the reader delivers.** Nothing is cancelled at a handover. When the lobby
and the room each had a collector, a swap lost a frame in two ways: the old collector took a frame meant
for the new one, or was cancelled with a frame in hand (#4331, #4334).

An internal `SeamReader` in `:kuilt-session` collects `Seam.incoming`. The lobby's maker makes it, or the
room's does when there was no lobby. It has two switches, and neither looks at the other:

| | On | Off |
|---|---|---|
| **Lobby** | when the lobby is made | when its work is done: for a host, once the `Commit` broadcast has ended |
| **Room** | first thing in `start()`, before it sends anything | when the room is left |

Whichever is on is given every frame, and ignores what is not for it. A room that fails to open turns
nothing off, so the lobby goes on answering heartbeats and can start again.

**An error ends the reader, and both sides hear why (#4340).** The reader collects through `pumpIn`, so a
throw out of a delivery, or out of `Seam.incoming`, cannot end the process or leave the seam unread in
silence. It stops for good rather than read on: each frame builds on the last one, and the frame that threw
may be half applied. The room emits `Left(self, LeaveReason.Error(…))` and leaves with that reason. A lobby
that no room has adopted closes its seam with the error, so `state` reads `Torn` and an election under way
ends in `LobbyTornException`. Enforcer: tests, `SeamReaderTest` and `SeamElectionLobbyTest`.

**The two overlap while a host's `Commit` goes out.** Members watch the host's heartbeat until they read
`Commit`, and give it up after about 6 s of silence. An open room answers pings only from peers it has
admitted, so the lobby goes on answering them. A peer admitted meanwhile can get two answers to one ping,
which is harmless.

**A device that joins directly during an election can be left out, or can end it (#4342).** Nobody invited
it, so invariant 2 does not cover it. If its `Hello` lands before the host's room opens, the room never
sees it, so its join times out and it has to join again. That can happen after the last `FreezeAck`, or
just before it if the ack beats the news that the device has arrived. If that news comes first, the host
freezes again and waits for the device to acknowledge too. A room never does, so after about 6 s the host
gives the election up.

### A room on a channel

**A room can ride a channel of a seam that carries other traffic** (#4386). `NamedMux.loom` hands out a
channel per weave, so a table's room opens `table/<id>` beside the lobby's channels. The mux drops a
frame for a channel nobody has opened, so invariant 2 needs the host to go first: it opens the room
before it tells the lobby the table exists, and a seat joins only on that word. The `Hello` then finds
the room open. A seat that joins before then is the device that joins directly, above, and its join
times out.

### Leaving a room and joining it again

**A channel its caller closed is finished, and the next weave of its name is a new seam** (#3046). A channel
torn only because its link dropped is not finished, and heals in place. A `MuxClientLoom` tells them apart
by whether `close` was called, never by the seam reading `Torn`, which both do.

A hub does not see a channel close. It goes on listing the device in the room's seam while the link lives, so
the room's `Goodbye` and the next room's `Hello` are what end one membership and start the next, in that
order on one link. Two links order nothing: a persona's link closes with its last room, so its rejoin dials
another, and a `Goodbye` read late off the first can remove the new member. The channel closes after the `Goodbye`, so a join waits for `leave()` to return.
Enforcer: tests, `MuxClientLoomRejoinTest` and `RejoinedRoomOverClientMuxTest`.

**A leave that has started always finishes, and no `leave()` returns before it has** (#3043). The first call
ends the room, shielded from cancellation, and passes a cancellation on once the room has ended. Every other
call waits for it, with two exceptions: one made from inside the room's own close, on the same coroutine,
returns at once, and one cancelled while it waits throws at once. A caller already cancelled when it calls
waits like any other and returns normally. The `Goodbye` is the one step that waits on a peer, so it gets one
heartbeat interval, 5 s at most: a peer that has stopped reading takes no frame, and only closing the seam
frees a send stuck behind it.
Enforcer: tests, `LeaveAlwaysFinishesTest`.

### A resume

**The reader goes on with the stream it has, and then looks for another.** A link that healed in place
keeps its stream, so there is nothing to change. A `MuxClientLoom` handle's stream ends with its
connection, and the reader collects the new connection's once it has read the old one out.

**A delivery nobody takes is given up while a resume waits.** Delivery to a channel waits for a subscriber
that has fallen behind. One that has stopped for good would hold the reader on the old stream, and the
host's answer is on the new one. So while the room waits for that answer, and only then, the reader gives
up a delivery that has been held for a third of `resumeTimeout`, logs it, and collects again. That is 5 s
by default. It leaves the same attempt 10 s to hear the answer, and the window most of its 60 s.

What that costs depends on the link. On a new connection it is whatever was still unread from the old one.
On a link that healed in place it is the one frame that was held. A subscriber that is slow but still
moving costs nothing.

**The reader can't ask the seam whether its stream has ended.** A host can drop out of `peers` before the
seam says `Torn`, and the resume then heals the connection before anyone has seen it torn. So the reader
goes by the delivery, which it can see.

## Settled — don't reopen

- **Fix the handover by ordering alone** (open the room, then send `Commit`). It stopped #4331 and the
  order is kept, but it left the swap in place, with the resume path and the next handover still open.
- **Have the joiner repeat `Hello`.** It repairs one frame, not the handover, and every repeat makes the
  host issue a new challenge.
- **Hold early admission frames for the room.** The reader kept the newest one from each sender, and at
  most 64 strangers. No invited frame can be early, so this served only a device that joins directly, and
  it cost a hand-over that had to be atomic. Queueing every frame is worse: a peer nobody has admitted
  could fill the queue.
- **Cut the old stream short when the seam was `Torn`.** On real threads about one joiner in ten was never
  seen torn, and lost its host.
- **Rely on a model instead.** A model checks the design it is given. It can't stop new code from
  starting a second reader.

## Open

- **What should a second collector of a raw seam do?** That is wider than sessions: #2741 and #3096.
