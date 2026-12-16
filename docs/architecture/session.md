# Sessions: who reads the wire

When a group of phones picks a host and starts a game, two parts of kuilt take turns listening to the
same connection. First the *lobby* listens, while the phones agree on a host. Then the *room* listens,
for as long as they play. If a message lands while one is handing over to the other, it must not vanish.
This page says how that is kept true.

How the phones agree on a host is in [`host-election-design.md`](../host-election-design.md).

## Invariants

1. **At most one collector reads a seam's `incoming` at a time.** This is the `Seam.incoming` contract.
   Enforcer: review. [Future](#future) replaces that with a type.
2. **An admission frame that reaches a peer is seen by that peer's room, even if it lands before the room
   opens.** `main` does not keep this yet: the elected host can lose a joiner's only `Hello` (#4331).
   Enforcer: none until #4331 lands, and [Future](#future) after that.

## Current design

The lobby (`SeamElectionLobby`) collects `Seam.incoming` from the moment it is made. When the election is
decided it cancels that collector, waits for it to stop, and adopts the seam into a room. The room
(`SeamRoom`) then starts its own collector.

A joiner's room also replaces its own collector. When the link to the host comes back,
`SeamRoom.restartIncomingCollect` cancels the old one and starts another without waiting. It has to
start again on a seam whose `incoming` belongs to one connection and ends with it, as a `MuxClientLoom`
handle's does. An elected room's seam heals in place and keeps one stream, so there the old and the new
collector read the same one.

Each swap can lose a frame in two ways:

- **Taken and dropped.** The old reader receives a frame meant for the new one, and ignores it.
- **Cancelled in hand.** The frame has been handed to the old reader, which is cancelled before it runs.

## Future

### One reader for a seam's whole life (#4334)

**A seam gets one reader, and what changes hands is where the reader delivers.** Nothing is cancelled at
a handover, so neither way of losing a frame is left.

An internal `SeamReader` in `:kuilt-session` collects `Seam.incoming`. The lobby makes it, or the room
does when there was no lobby. It sorts each frame by the prefix the frame already carries:

| Frame | Before the room opens | After |
|---|---|---|
| Lobby (`LobbyMessage`) | the lobby | dropped, as the room does today |
| Heartbeat | the lobby, which answers it | the room, and see below |
| Admission (`AdmitMessage`) | held for the room, the newest from each sender | the room |
| Anything else | dropped | the room |

**Only admission frames are held.** Before the room opens nobody is admitted, and a room ignores every
other frame from a peer it has not admitted. Keeping the newest one per sender is enough. Before a host's
room opens, a joiner can only have said `Hello`, or `Hello` and then `Goodbye`, and the last of those is
the one that still holds. A sender can't push out another's `Hello`, and a full queue can't stall the
election, because there is no queue to fill.

**A held frame goes when its sender leaves, and strangers are capped.** A frame can arrive before its
sender shows up in `Seam.peers`, so the reader holds frames from senders it has not seen there yet. It
keeps at most 64 such senders and lets the oldest go first. A sender in the roster is never pushed out,
and its frame is forgotten when it leaves.

**Opening the room is one step.** Under the reader's lock, the held frames go to the room in the order
they arrived, and the room becomes the place new frames go. A frame being sorted at that moment goes to
one side or the other, never to neither.

**Pings are answered until `Commit` is out.** Members watch the host's heartbeat until they read `Commit`,
and give it up after about 6 s of silence. An open room answers pings only from peers it has admitted, so
on its own it would leave every member unanswered while `Commit` is on its way. The reader goes on
answering peers that are not admitted yet until that broadcast has ended. Reading the device key is slow
for the same reason, so the host does it before the round, while the lobby is still answering.

**A room that fails to open changes nothing.** The lobby is still where frames go, so it goes on
answering heartbeats and can start again.

**On resume, the reader starts again only if its stream has ended.** A stream that healed in place is
still being read, so there is nothing to do. One that ended with its connection is collected afresh.

**The types keep it true.** The lobby and the room are given a view of the seam that can send, close and
report its peers and state, and that has no `incoming`. A second reader then does not compile.

This changes no wire format and no public API. When it lands, #3095's guard no longer has to allow for a
room that restarts its own reader.

### A model of the handshake (#4335)

A TLA+ model of the election, from `Freeze` to the first admission. It comes after #4334, so that it
describes the design above.

## Settled — don't reopen

- **Fix the handover by ordering alone** (open the room, then send `Commit`). Good enough to stop #4331,
  and it lands first. It leaves the swap in place, so the resume path and the next handover stay open.
- **Have the joiner repeat `Hello`.** It repairs one frame, not the handover, and every repeat makes the
  host issue a new challenge.
- **Queue every frame for the room.** A bounded queue must drop or stall when it fills, and a peer nobody
  has admitted could fill it.
- **Rely on a model instead.** A model checks the design it is given. It can't stop new code from
  starting a second reader.

## Open

- **What should a second collector of a raw seam do?** That is wider than sessions: #2741 and #3096.
