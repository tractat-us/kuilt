# Sending local writes: what waits behind a peer that has stopped reading

A phone in a room goes quiet. The others keep scoring points and adding notes, and each change is sent to
everyone as it happens. The changes meant for the quiet phone wait. They need not wait one by one: when it is
back, one copy of the score says everything that a thousand separate points would. This page is about how much
a `Quilter` leaves waiting, and what it should send instead (#4452).

The rule is short. **While what waits weighs less than the whole state, each write goes out at once. Beyond that, writes
are held back and joined into one.**

## Invariants

- **The local writes waiting in the seam weigh no more than about twice the encoded state**, and what is held behind them is
  one joined delta. Enforced by `QuilterWaitingWritesTest`.
- **Every held write is sent in the end, and nothing sent meanwhile makes a peer skip it.** Enforced by
  `QuilterHeldWritesTest`, and against real threads by `QuilterConcurrencyTest`.

Neither covers a state too large for one frame, below.

## Current design

`Quilter.apply` puts the write into the state. If the broadcasts of earlier writes that have not ended weigh no more than the
encoded state, it numbers the write and broadcasts it. Otherwise it holds the write. Writes after
that are joined to it with `piece`, so none overtakes it. As each broadcast ends, the held delta is numbered and sent if what still waits is light enough. When nothing else
waits it always is, so no later write is needed to set it moving.

Measured by `QuilterWaitingWritesTest`, over a seam that reaches one peer at once and then waits for a stalled one,
**before** this was built:

| Writes | Sends waiting | Bytes waiting | Encoded state |
|---|---|---|---|
| 4,000 overwrites of 40 map keys, 1,000 characters each | 4,000 | 4,338,442 | 41,645 |
| 4,000 increments of a counter | 4,000 | 215,444 | 64 |

The same tests now pass at no more than twice the last column.

### The number is given at sending, not at writing

A joined delta is therefore an ordinary `Delta` with one `seq`, and the wire format did not change. The receiver acks that `seq` and
sees no gap.

A whole state sent while writes are held already contains them. It must still name the last number given out, and not the
one to come: a peer that thought it had the next number would drop the held delta as a duplicate, along with any write
added to it since. A digest does the same.

### What follows for the rest

- **A stalled peer delays the others**, because `broadcast` is one call for everyone. Over `:kuilt-nw` that begins once 4 MiB is
  queued for that peer and ends when it is let go, after 10 s of working path ([nw-send.md](nw-send.md)). `MeshSeam` has
  no queue, so there it begins at once, and it ends after 10 s, or longer for a frame over 64 KiB.
- **A burst merges on a fast seam too**, if it is written before its first sends have run. Those count as waiting.
- **Resend.** A held delta has no number, so nobody can ask for it. Replays a peer asked for are not counted as waiting writes.
- **`drainAndClose`** waits for held writes. A plain `close` drops them, as it drops a send still waiting.
- **`Seam.maxPayloadBytes`.** A write over it is refused with `WriteTooLarge`, and nothing changes. The limit can still fall
  between a write and its send. Then the broadcast is dropped in silence, and `Quilter` logs a warning. A held delta stops growing at the
  limit, and another is begun. It stops at 256 KiB in any case, since everything behind a frame waits for the whole of it. If the state itself is over the limit, the number of held deltas has no bound.
- **Acks and `Delivered`** have their own limit: one of each waits, and it is the newest. There is an ack for each peer
  and author, and one `Delivered` for everybody. The next `Delivered` waits until `Seam.flush` says that the last one has gone, for
  one anti-entropy interval at most. So a peer that never reads costs the others all but one `Delivered` for each interval.

## Open

- **The deltas kept until they are acked have no limit** (#4505). A peer that stays connected and never acks keeps them all.
  Joining slows that pile only while sends wait.

## Settled — don't reopen

- **New writes to healthy peers may wait while one peer is stalled.** Ruled on #4452, 2026-12-25. This rejected two designs:
  - *Send the reading peers a whole state each time the held writes outweigh one.* It costs a whole state per peer each
    time, and does nothing for a peer with no direct link.
  - *Keep a queue for each peer, using `sendTo`.* That does not relay over a gossip seam, so the seam would have to say which
    peers it can address. Peers would also fall behind by different ranges, which needs a new message.
- **Joining starts at the weight of the encoded state, with no minimum.** Ruled on #4452, 2026-12-25. A 64-byte counter starts
  holding after about two waiting sends. A minimum such as 64 KiB would be a tuned number.
- **`universalAckFlow` may count joined deltas.** Ruled on #4452, 2026-12-25. An app cannot count its own writes against it, and
  its KDoc says so.
- **Not: cancel the waiting sends and broadcast a snapshot.** A send that is cancelled may have reached some peers, or be partway
  through a frame on a stream. The peers that hold more would also each answer a broadcast `FullState` with one of their own.
- **Not: send a merged range as a `FullState` holding only those deltas.** It would tell a peer that missed something earlier
  that it has everything, and the peer would ack it.
