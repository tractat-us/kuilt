# Sending local writes: what waits behind a peer that has stopped reading

A phone in a room goes quiet. The others keep scoring points and adding notes, and each change is sent to
everyone as it happens. The changes meant for the quiet phone wait. They need not wait one by one: when it is
back, one copy of the score says everything that a thousand separate points would. This page is about how much
a `Quilter` leaves waiting, and what it should send instead (#4452).

Nothing below is built yet. Three questions under *Open* come first.

## Invariants

None yet. The one proposed is: **the local writes waiting in the seam weigh no more than about twice the encoded
state.** Its test is `QuilterWaitingWritesTest`, which fails today.

## Current design

`apply` numbers the write, keeps its delta until every target has acked it, and launches one `seam.broadcast`
for it. If the seam's `broadcast` waits, so does that coroutine, holding its encoded frame. Nothing limits how
many do.

Measured by `QuilterWaitingWritesTest`, over a seam that reaches one peer at once and then waits for a stalled one:

| Writes | Sends waiting | Bytes waiting | Encoded state |
|---|---|---|---|
| 4,000 overwrites of 40 map keys, 1,000 characters each | 4,000 | 4,338,442 | 41,645 |
| 4,000 increments of a counter | 4,000 | 215,444 | 64 |
| 500 list inserts | 500 deltas and 500 `Delivered` | not measured | not measured |

On `:kuilt-nw` this starts once the stalled peer's own queue is full, 4 MiB by default, and ends when the peer is let
go, after 10 s of working path ([nw-send.md](nw-send.md)). `MeshSeam` has no such timer (#4402).

The kept deltas are a second pile. A peer is evicted only after it has left `Seam.peers`, so one that stays connected
and never acks keeps every delta buffered, with no time limit.

## Open

### How waiting writes are limited

**Option 1, proposed: hold and merge.** Writes are sent as they are now while the waiting sends together weigh no more
than the encoded state. Past that, new writes are held, and joined into one delta with `piece`. When a waiting send
returns, the held delta is numbered and sent.

- **No wire change, because the number is given at sending and not at writing.** The merged delta is an ordinary
  `Delta` with one `seq`. The receiver acks that `seq` and sees no gap. The last test in `QuilterWaitingWritesTest`
  checks this. Joining deltas that already have numbers is what would need a new message.
- **The merged delta is the snapshot, or less.** It is a join of parts of the state: the 4,000 overwrites merge into
  no more bytes than the state. If a type's merged delta ever outweighs its state, the state goes in its place, inside
  the same `Delta`.
- **Whole states and digests sent meanwhile name the last number given out.** They may already contain held writes. That is
  safe: the held delta arrives later and adds nothing. A digest can cost one whole-state request, from a peer that
  lacks those writes.
- **Cost: a stalled peer delays the others.** `broadcast` is one call for everyone, so held writes reach nobody until a
  waiting send returns. Today a peer that is reading gets each write at once, on a seam that offers a frame to
  every peer before it waits.

**Option 2: the same, and the reading peers get snapshots meanwhile.** Each time the held writes outweigh the state,
every peer is owed one `FullState` through its existing send slot, which holds one send per peer. No wire or public API change.
Reading peers then lag by at most about one state's weight of writes. The cost is one whole state per peer each time, and
nothing for a peer with no direct link.

**Option 3: a queue for each peer, using `sendTo`.** A stalled peer delays nobody. But `sendTo` over a gossip seam does not
relay, so the seam would have to say which peers it can address: a public API change. Peers would be behind by
different ranges of numbered deltas, so a merged range needs a new message and a `ProtocolVersion`, or a snapshot each time.

### The same in every option

- **A seam whose send returns at once** leaves nothing waiting here, so each write goes out alone. A burst written before
  the first send has run may merge. The pile is then the seam's: a gossip seam drops a neighbour's oldest frames at 1,024
  frames or 8 MiB. The gap that leaves is answered as below.
- **Acks** cover fewer, larger numbers. `universalAckFlow` then counts deltas and not writes.
- **Resend** is unchanged. A held delta has no number, so nobody can ask for it. A numbered one is replayed, or answered
  with a `FullState` when the range outweighs the state (#4454).
- **Eviction** is unchanged. The buffer of unacked deltas grows more slowly, but only while sends wait. On a seam that
  returns at once it stays unlimited, which needs its own fix.
- **`drainAndClose`** waits for the held delta too.
- **Gossip and hub seams** need nothing in options 1 and 2, because the merged delta is still a `broadcast` and is relayed as one.
  A gossip broadcast waits for nobody. A hub's does, so its slowest guest is the stalled peer above.
- **`Seam.maxPayloadBytes`.** A broadcast over it is dropped in silence, so a held delta stops growing there and another is
  begun. If the state itself is over the limit, the held deltas have no bound, as with the exception in #4454.

### Questions

1. While one peer is stalled, may new writes to the others wait too? Over `:kuilt-nw` that is at most about 10 s for each stall,
   and only once 4 MiB is queued. Over other meshes it lasts until the link drops. Yes is option 1, no is option 2.
2. Is "the weight of the state" the right limit for a very small state? A 64-byte counter starts holding after about two
   waiting sends. The alternative is a minimum, such as 64 KiB, which is a tuned number.
3. May `universalAckFlow` count merged deltas instead of single writes? Its KDoc promises only a sequence number, and nothing in
   this repo's production code reads it. An app that waits for "my tenth write is acked" by the number 10 would wait for ever.

### Not waiting for an answer

Neither needs a wire change, a public API change or a ruling:

- **`Delivered` announcements.** Each covers the one before, so one in flight and one owed is enough.
  A reading peer then hears the newest one later, which delays clean-up of deleted entries, and the GC suites must stay green.
- **Acks.** The sender keeps the highest, so one waiting ack for each peer and author is enough. Read in the code, not measured.

## Settled — don't reopen

Nothing is ruled yet. Considered and not proposed:

- **Cancel the waiting sends and broadcast a snapshot.** A send that is cancelled may have reached some peers, or be partway
  through a frame on a stream. The peers that hold more would also each answer a broadcast `FullState` with one of their own.
- **Send a merged range as a `FullState` holding only those deltas.** It would tell a peer that missed something earlier that it
  has everything, and the peer would ack it.
