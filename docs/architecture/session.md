# Sessions: who reads the wire

When a group of phones picks a host and starts a game, two parts of kuilt need to hear the same
connection. First the *lobby*, while the phones agree on a host. Then the *room*, for as long as they
play. If a message lands while one is handing over to the other, it must not vanish. So neither of them
listens: one *reader* does, for the whole life of the connection, and passes each message to whichever
of them it is for.

The page also covers what happens when the phones do not all run the same kuilt: who gets into the room, and
what a newer phone may say to an older one.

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
4. **From the floor release on, a newer kuilt and an older one can share a room, whichever hosts.** The room side
   is built, as [the range](#the-version-range-at-admission). Enforcer: a test,
   [`ReleasedBuildRoomTest`](#the-released-build-in-a-room-with-a-newer-one). Until the floor is released, it has only the
   current build to put on both sides.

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

### The version range at admission

Step 9 of [the shared link layer](link-layer.md#5-the-floor) (#4572). A joiner used to name one version, and a host
refused any number above its own. So each wire change shut new phones out of older hosts' rooms.

**A joiner says the oldest and the newest version it speaks,** and the host lets it in when that range meets its
own. In the `Hello` the newest is `protocolVersion`, where older hosts look for it, and the oldest is `oldestVersion`. In
Kotlin the two are one `VersionRange`, which cannot be made upside down. A `Hello` with one number is from below the floor. It
is refused by name, and so is one that arrives upside down. A newer joiner at a host from before this change is
refused by name too, which is why this ships in the floor release.

**The host signs both ranges, in its `Challenge`.** The `Hello` is unsigned, so somebody on the path can rewrite its
range. `Challenge` version 3 has two more fields: the joiner's range as the host heard it, and the host's own.
The joiner ignores a challenge that does not repeat its range, as it does for the target room. Its proof signs
that challenge's nonce, so the host knows too that its picture of the joiner is right. No other statement
changes. Enforcer: tests, `VersionRangeAdmissionTest`, and
[a ProVerif model](../superpowers/formal/README.md#the-admission-handshake-and-the-device-proof-proverif), which CI does not run.

**What the signed range is for.** Nobody picks a version from it, and it turns nothing on. It says what the other end
knows. Say version 30 adds a second signed statement beside the `Welcome`. An older member skips it. Somebody on the
path could also cut it out, and a newer member would take the host for an old one. The signed range says the
host knows version 30, so the member sees that something is missing. Nothing reads the host's range yet.

**What a room change may be, from the floor on.** An older member has to be able to miss it:

| Change | An older member | Allowed |
|---|---|---|
| a new optional field in an admission, lobby or relay frame | skips the field | yes |
| a new kind of admission or lobby frame | drops that frame | yes |
| a new value in an enum such as `ReturnKind` | cannot read the frame at all, and a `Welcome` is lost | no: use a new field |
| a new first byte, for a new family of frames | hands the frame to the app as if a member had sent it | no: use a new kind of admission frame |
| a new version of a signed statement, or a field in one | cannot read it, since the count of fields is fixed | no: use a second statement beside it |
| a new kind of key, in a field such as `Hello.key` | cannot read the frame at all | no: use a new field |

A change that does not fit raises the floor, which is a breaking release and @keddie's call. Enforcer: review. Tests pin what
an older member does with the third and fourth rows, in `AdmitMessageGoldenVectorTest` and `VersionRangeAdmissionTest`.

### The released build in a room with a newer one

**The test runs the old build itself.** `ReleasedBuildRoomTest`, in `:examples`, starts each member as a process of its
own, on the kuilt it wants, and they talk over TCP on this machine. Each build hosts in turn. The guest joins, hears a third
member through the host, loses its link, comes back to its own seat and leaves. A copy of the old code in the tests could be edited by
mistake. A released jar cannot.

**One program, compiled once for each kuilt.** `src/roomPeer` is the member, and does what its stdin says. Each kuilt has a
source set and a classpath of its own, and Gradle resolves the released ones from Maven Central. A child says which
jar it runs, and the test stops when that is not the one it asked for.

**What runs today.** The floor is not released, so the current build plays both sides. v0.7.9 is from before
the floor, and each side refuses the other by name. That runs over a link of two, since a mesh of v0.7.9 cannot link to
one of today.

**What must fail it.** The test runs both of these hosts too, and passes only when the guest does not come back:

- a host that writes a `ReturnKind` its guest does not know. The guest drops the `Welcome` that takes it back;
- a host that has let the seat go. It lets the guest in afresh, which no roster shows.

**To add a release,** the floor first:

1. Give it a line in `roomPeerBuilds`, in `examples/build.gradle.kts`, with `sharesARoom = true`.
2. Give it a `MeshOf.kt` in `src/roomPeer<name>`, which says what that release spells in its own way. Start from the one in
   `src/roomPeerCurrent`.

The tests run every build in that list, so they need no change.

## Future

### The number of the floor

**The floor release sets the number.** The change to the `Challenge` stepped `ProtocolVersion` and raised `MIN_SUPPORTED` to
the same number, since no older build reads it. The floor release raises it once more, to its own number. That number is
the floor. Later steps leave it alone. The release after it puts the floor's jar in
[the test](#the-released-build-in-a-room-with-a-newer-one).

### The floor covers `Quilter` and Raft too

@keddie ruled so on 2026-12-28. A room that lets an old phone in has to keep working for it, so the shared data and the
agreed log inside the room have to work as well. `ProtocolVersion` does not count their frames today, and they are not ready:

- **`Quilter` refuses a field it does not know.** Its default format is a strict `Cbor`, so one new field in a `QuiltMessage` loses
  the frame at every older member. The envelope has to skip such a field. The state inside must not simply do so: an `Rga` that skipped
  `compactedBelow` could take back entries that were purged (`RgaSerializer`).
- **Raft skips an unknown field and drops an unknown kind of message.** But `kuilt-raft/module.md` tells a group to upgrade all
  at once, and nobody has asked which changes are safe while old and new nodes vote together.
- **A few smaller formats are strict as well:** `BoundedCounterTransferCoordinator`, `GamePresence`'s voter list, and
  `ClientSessionTable`'s snapshot.

What is left to design is a table like the one above for each of the two, and how `Quilter` keeps a tolerant envelope around a strict
state. Any change that takes to today's bytes has to be in the floor release. The released-build test then also edits shared data
from both sides, and commits entries with each build as the leader.

## Settled — don't reopen

- **The range in the `Hello` alone, unsigned.** A signed statement cannot grow after the floor, so it is now or at the
  next break. Without it, a member cannot tell an old host from a new one whose extra statement was cut out.
- **The joiner's proof signs the ranges too.** It already signs the nonce of the challenge that holds them.
- **One agreed version for the room, or one for each pair.** Members come and go, and hear each other through the
  host. Each arrival could change the number for everybody.
- **A list of feature names in the `Hello`, in place of the numbers.** A link needs that, since its two ends switch features on.
  A room switches nothing on.
- **A joiner that tries again with a lower version.** The refusal is unsigned, so anybody on the path could talk it down.
- **Every member's range in the roster.** Nothing would read it. It can come later, as a new field.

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
