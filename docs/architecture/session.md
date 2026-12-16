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
2. **An admission frame that reaches a peer is seen by that peer's room, even if it lands before the room
   opens.** Of several from one sender, the newest is. Enforcer: tests. `SeamReaderTest` covers the rule,
   `AdoptionHandoverTest` the election, and `ResumeReaderTest` a room that resumes.
   `SeamReaderConcurrencyTest` opens rooms on one thread while frames land on another; it runs with
   `-Pconcurrency.stress.tests=true`.

## Current design

### One reader for a seam's whole life

**What changes hands is where the reader delivers.** Nothing is cancelled at a handover. When the lobby
and the room each had a collector, a swap lost a frame in two ways: the old collector took a frame meant
for the new one, or was cancelled with a frame in hand (#4331, #4334).

An internal `SeamReader` in `:kuilt-session` collects `Seam.incoming`. The lobby's maker makes it, or the
room's does when there was no lobby. It sorts each frame by the prefix the frame already carries:

| Frame | Before the room opens | After |
|---|---|---|
| Admission (`AdmitMessage`) | held for the room, the newest from each sender; the lobby sees it too | the room |
| Heartbeat | the lobby, which answers it | the room, and the lobby until `Commit` is out |
| Lobby (`LobbyMessage`) | the lobby | the room, which skips it |
| Anything else | the lobby, which only notes that its sender is alive | the room |

**Only admission frames are held.** Before the room opens nobody is admitted, and a room ignores every
other frame from a peer it has not admitted. Keeping the newest one per sender is enough. Before a host's
room opens, a joiner can only have said `Hello`, or `Hello` and then `Goodbye`, and the last of those is
the one that still holds. A sender can't push out another's `Hello`, and a full queue can't stall the
election, because there is no queue to fill.

**A held frame goes when its sender leaves, and strangers are capped.** A frame can arrive before its
sender shows up in `Seam.peers`, so the reader holds frames from senders it has not seen there yet. It
keeps at most 64 such senders and lets the oldest go first. A sender in the roster is never pushed out,
and its frame is forgotten when it leaves.

**Opening the room is one step.** What is held and where frames go are one immutable value, replaced by
compare-and-set, so there is no lock to hold across a delivery. A frame being sorted at that moment is
either held and handed over, or goes to the room. The room gets the held frames first, in the order they
arrived.

**Pings are answered until `Commit` is out.** Members watch the host's heartbeat until they read `Commit`,
and give it up after about 6 s of silence. An open room answers pings only from peers it has admitted, so
on its own it would leave every member unanswered while `Commit` is on its way. So the lobby goes on
hearing heartbeats and answering them until that broadcast has ended. A peer admitted meanwhile can get
two answers to one ping, which is harmless.

**A room that fails to open changes nothing.** The lobby is still where frames go, so it goes on
answering heartbeats and can start again.

**On resume, the reader moves on only when its stream has ended.** A stream that healed in place is still
being read, so there is nothing to do. One that ended with its connection, as a `MuxClientLoom` handle's
does, has a successor, and the reader collects that once it has read the old one out.

## Future

### A model of the handshake (#4335)

A TLA+ model of the election, from `Freeze` to the first admission.

## Settled — don't reopen

- **Fix the handover by ordering alone** (open the room, then send `Commit`). It stopped #4331 and the
  order is kept, but it left the swap in place, with the resume path and the next handover still open.
- **Have the joiner repeat `Hello`.** It repairs one frame, not the handover, and every repeat makes the
  host issue a new challenge.
- **Queue every frame for the room.** A bounded queue must drop or stall when it fills, and a peer nobody
  has admitted could fill it.
- **Rely on a model instead.** A model checks the design it is given. It can't stop new code from
  starting a second reader.

## Open

- **What should a second collector of a raw seam do?** That is wider than sessions: #2741 and #3096.
