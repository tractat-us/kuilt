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
4. **From the floor release on, a newer kuilt and an older one can share a room, its shared data and its log, whichever
   hosts or leads.** Only the room side is built, as [the range](#the-version-range-at-admission). Enforcer: a test,
   [`ReleasedBuildRoomTest`](#the-released-build-in-a-room-with-a-newer-one), which does not cover the data and the log yet. Until
   the floor is released, it has only the current build to put on both sides.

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

### An admission on a slow link

**A large frame on a shared link costs no joiner its admission (#3620).** A `Hello`, its `Challenge` and the proof can each stand behind
one that another channel sent. So the 30 s of `admitTimeout` start again while bytes come from one peer at 3 KiB/s or more, and they
stand still until this end's own message has left the device, and on a mesh also what was queued before it for any other peer. What this
end sends after it is no excuse. The joiner waits like that for its `Welcome`, and the host for the proof. Both use `PatientWait` of `:kuilt-liveness`. It goes by `Seam.arrivedFrom`, so on a seam that can't
tell what arrives it is the plain 30 s.

**A joiner whose host's app has hung gives up after 30 s if little else comes from that device.** The heartbeats of another room are
little. A voice call is not, nor is a large frame, and there it can take the 5 minutes. The same goes for a room that nobody hosts.

**It ends after 5 minutes, whatever arrives,** or after `admitTimeout` if that is longer. Whoever is not admitted yet is a stranger, and
can send bytes for ever. 32 MiB of them count at most. In 5 minutes a frame of 16 MiB gets through at 55 KiB/s, and on a slower link
the joiner has to try again.

**A stranger who never proves its key keeps nobody else out.** The host has one open challenge for each sender, with no limit on how
many senders there are. What a stranger can hold for 5 minutes, where it was 30 s, is its own entry in that table. Once the proof is
there, the deadline stands. So the app's `AdmissionPolicy` has 30 s at most
to decide, as before. The host flushes the seam once for each challenge, so N strangers on a mesh of N links cost N × N small waits.
Enforcer: tests, `SlowLinkAdmissionTest`.

### A return on a slow link

**A large frame of the host's costs a returning joiner nothing (#3620).** Its Hello goes ahead, the host gives the seat back, and the
`Welcome` waits behind the frame. So the joiner's window of 60 s and the 15 s of each attempt start again while bytes come from the
host at 3 KiB/s or more, and they stand still until the joiner's own Hello has left the device. It is the same `PatientWait` as in an
admission. The return ends after 10 minutes, whatever arrives, or after `reconnectWindow` if that is longer. Each time the window moves,
the joiner's room says so with another `WindowOpened`.

**Once the host has refused, the window moves no more.** The refusal got through, so the link is quick enough. What was announced last
stands, and the joiner says Hello again until then.

**A host whose app has left the room can cost the joiner the 10 minutes.** If another channel of the same link goes on, a voice call
say, its bytes look like those of a slow answer. Without them the joiner gives up after 60 s.

**A large frame of the joiner's own, ahead of its Hello, can cost it the seat.** The host holds a seat for `reconnectWindow`, and until
it reads the Hello it can't know that this link wants the room back. When the Hello comes later than that, the joiner is let in as a
new member: `Left` and `Joined` at the host, `Readmitted` at the joiner. So on a new link, send what is large only after the room is back.

Enforcer: tests, `SlowLinkAdmissionTest`.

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

**They share data too.** `ReleasedBuildDataTest` gives each of the three an `Rga` and an `LWWMap`. All of them write at once, and two lose a delta. The
guest then cleans up the list, and after it the host, each of them alone. In the end nobody writes for a while. Nobody may then send a whole state
or a delta, or still keep one. A shared log comes with Raft's `needs`.

**Six broken guests have to fail that test:**

- one writes the map in another order, so whole states go round for ever;
- one adds a field to the map, and nobody can read it;
- one never sends `Ack`, so the others keep their deltas;
- one never sends `Delivered`, so nobody else can clean up;
- one ignores a clean-up;
- one repeats a delta for ever.

**What must fail the room.** The test runs both of these hosts too, and passes only when the guest does not come back:

- a host that writes a `ReturnKind` its guest does not know. The guest drops the `Welcome` that takes it back;
- a host that has let the seat go. It lets the guest in afresh, which no roster shows.

**Which build is the old one** is one line, `oldKuilt` in `gradle.properties`. It is empty until the floor is out. Every test then runs that build as
the host and as the guest, and needs no change. No release after the floor goes out while it is empty: the `maven-central` job
of `publish.yml` refuses it. If `MeshOf.kt` or `SharedData.kt` no longer compiles on it, that build gets its own copy.

**To try another published build,** pick one whose protocol numbers meet this checkout's. Any other is refused at the door, and one from before the
floor may not compile.

```bash
./gradlew :examples:test --tests '*ReleasedBuild*' -PoldKuilt=<version>
```

A `-dev` version comes from the snapshots. They need a key and are deleted after 30 days, so none is written into the build. `-PoldKuiltRepository=<url>` names another repository, such as a folder.

## Future

### The number of the floor

**The floor release sets the number.** The change to the `Challenge` stepped `ProtocolVersion` and raised `MIN_SUPPORTED` to
the same number, since no older build reads it. The floor release raises it once more, to its own number. That number is
the floor. Later steps leave it alone. Once it is out, `oldKuilt` names it, for
[the test](#the-released-build-in-a-room-with-a-newer-one).

### The floor covers `Quilter` and Raft too

A room that lets an old phone in has to keep working for it. The phones in it share data through `Quilter`, and may agree on
one order of moves through Raft. @keddie ruled on 2026-12-28 that the floor covers both. This is step 9b.

**One question decides every change: what if the older end never got the message?** Both parts already live with lost messages.
`Quilter` compares digests now and then and sends what is missing. Raft sends again, and never counts a vote or a copy that it
did not hear of. So a change that an older end merely misses is safe. A change that it half understands is not. But an older end misses
it every time, and not once. So the group also has to go on without it: still share its data, elect a leader and commit.

**What changes in the floor release.** Raft's bytes stay as they are, but the two envelopes in which `:kuilt-cluster` relays a message now carry it as a byte string (#2747).
`Quilter`'s change once, and that is built:

- **A `QuiltMessage` carries its state as a byte string.** kuilt reads the message around it with a codec that skips unknown
  fields. It then reads the state with the app's `binaryFormat`, strict unless the app says otherwise. This costs one
  copy, and at most 5 bytes in each frame that holds a state. It has to be a real CBOR byte string. By default `Cbor` writes a `ByteArray` as a
  list of numbers, at up to twice the size.
- **So is a `ByteArray` in the state,** unless the app gives a `binaryFormat` that says otherwise. The default is now `Cbor { alwaysUseByteString = true }`.
  Of kuilt's own types inside the floor only `HyperLogLog` has one. `TurnSequencer` has the same default for a `ByteArray` in an app's action.
- **The root is the hash of those state bytes alone.** Today it covers a made-up `FullState`, so a new field there that is always written would
  change every root.
- **`Quilter`'s constructor takes the state's serializer** in place of one for `QuiltMessage<S>`, as the factory function does now.
- **A state that cannot be read is logged as a warning, once for each peer.** Today it is a debug line. It is still dropped and not
  acked, and that costs a lot: see *What stays the app's job*.
- **A state that can be read but not merged counts as one that cannot be read.** `piece` throws for two `BloomFilter`s of different sizes, and that
  used to end the `Quilter`. The warning carries what was thrown. An `Error` or a cancellation still goes through.
- **A whole state says which of its sender's deltas are gone** (`collectedThrough`). A member that joins late may only ever get whole states with the new
  thing in them. If the delta that it needs next is gone, it stops there. Otherwise it would ask for that one again, and get the whole state, at each
  write. If the sender still has the delta, it must *not* stop: that sender may write nothing new, and only hold what another member wrote. One lost
  delta would cut it off for good.
- **A member that cannot read a sender's whole state asks it for deltas only** (`deltasOnly` in a `Resend`). A sender otherwise answers with its state
  as soon as that weighs less than the deltas. It asks for a gap once, and then every half minute, and not again at each delta behind the gap.
- **A sender replays a delta at most once in 5 seconds,** whoever asks. A replay goes to the whole room, and a small `Resend` can name all of them.
- **A member remembers how far it had heard an author that it evicts,** for the last 256 of them. The author comes back with its old deltas gone and a state that
  cannot be read, so nothing else can tell a delta that was heard from one that was missed.
- **`BoundedCounterTransferCoordinator` skips unknown fields.** Its bytes do not change.
- **A clean-up of a `MovableTree` follows a new rule, and that one is fixed from 0.8 on** (#4829). Two members that clean up at the same time by
  different rules can each drop what the other's result rests on, and a node then moves for everybody. So the rule for which moves go is part of the floor,
  as the format is, though it is not on the wire. Golden vectors pin it: *what a clean-up of a tree drops*, in `MovableTreeCleanUpsTogetherTest`. A build may
  drop less, by a lower cut or in smaller parts, since that is what a member does that is behind.
- **The messages for builds from before the floor go:** the `RootDigest` beside each `VectorDigest`, and the whole state sent to a peer that has not
  shown that it reads digests. The minimum rises in the same PR, so nobody needs them. Left in, the table below would keep them for ever.

**A build can say "you are too old to read this".** Without it an older end can skip and it can drop, but it cannot know that it has been left behind.
The floor build is the one that will be old, so it has to know this rule from the start:

- **In `Quilter`,** each kind that carries a state has an optional number, `needs`, 0 when absent. If it is above what this build knows, the state is not read and not
  acked, whatever the app's format skips. The app is told which peer is ahead (`Quilter.peersAhead`), and can ask its user to update.
  Nobody sends it the same state twice, but each write makes a new one, and the member asks for that. So while others write, it still gets one whole
  state in about every round: seven newer members sent it 60 to 66 in an hour. In a quiet room each of them sends one, and that is all. In both,
  once the member has written something, they ask for its whole state in about every other round. A later build can stop asking.

  **What it can still lose for good, until it updates:** everything that another member writes, though it could read all of it. That happens if one delta is gone
  before it was heard, and that member's states already hold something new. A member drops its deltas for those that it has not heard for five
  minutes and that have left the room (`evictionAfter`). So it is enough that
  - the old one is away that long, and the other writes something meanwhile;
  - or the other one is, and writes something there;
  - or the old app restarts from what it had saved, and no longer knows how far it had heard;
  - or it joins when the first deltas are gone already.

  An absence in which nobody wrote costs nothing. The app sees the other one in `peersAhead`, as it does each member whose state it could not read, and
  its data stands still. The others still get what it writes. Once it has updated, it reads the next whole state and has everything.
- **In Raft,** `LogEntry` has the same number. What is new in such an entry goes in its `command`, so an older node stores it and passes it on whole. It applies nothing
  from there on, tells the app, and does not stand for election, but still stores, acks and votes. Today it would hand the entry to the app as a move.
  The bytes of today's entries do not change. The stored log gets a new format version, which also reads the old one.

**What a change to `Quilter` may be, from the floor on.** In both tables, a field that is absent means exactly what the floor release did. A newer build reads an
older one's frames so.

| Change | An older member | Allowed |
|---|---|---|
| a new optional field in a `QuiltMessage` | skips it | yes, if the rest of the message is still true without it. A `FullState` that says "part 1 of 3" is not. A field inside a `VersionVector` is not one of these: such values follow the rule for a state. |
| a new meaning for an old field | acts on the old one | no: use a new field |
| a new kind of `QuiltMessage` | drops it | yes, beside every kind that the floor release sends, each sent when it was. Without `Ack` an old member keeps its deltas for ever, and without `Delivered` it never cleans up. A sender may leave the old kind out only once every member present has said, in a field, that it knows the new one. A member that joins counts as one that has not. What a member has said counts only until its link ends, since it may come back under the same id with an older app. |
| a clean-up that needs to hear something new from every member | never says it | yes, if silence holds the clean-up back |
| a new field in a CRDT's encoding, or another order | refuses the state; or never has the same root, so whole states go back and forth in every round | only with a higher `needs`, which stops older members; else a new type |
| a new version of the CBOR library, or other settings of it, that writes the same state differently | never has the same root | no |
| an operation that writes something else than before, but valid | reads it as any other | yes, if every build since the floor reads it alike |
| refusing a state or message that was read before | goes on sending it, and is refused each time | yes, if no build since the floor can write it |
| writing one that an older build refuses | loses it each time | no |
| writing one that an older build reads but whose `piece` throws | counts it as one that it cannot read: warns, takes nothing more from its author, and keeps what it has | no, as in the row above |
| another result from `piece` | ends with other data, for good | yes for states that no build since the floor can write. Else only with a higher `needs`. The pairs of #4743 are not quite such states: a log exporter that restarts while its store refuses the index can still write one (#3521). |
| another choice of what a clean-up drops | drops less or more | yes, if the results of both choices merge, as those of `WindowPolicy` do. Else as for `piece`, and that goes for the rule of `MovableTree.compact`. |
| a fix to how a state is read | shows the old reading until it updates | yes, if no write and no clean-up is decided by it. Many are: `WindowPolicy.byCount` drops entries by their place in the list, and `MovableTree.compact` drops the moves that lose. |

**A new optional field in a state is left out while it is not used.** It gets `@EncodeDefault(NEVER)`. Without that, an app whose format writes defaults sends the
unused field too, and every older member refuses the state. It also gets a vector of a state that does not use it, and that vector is the old one.

**Why the state stays strict.** An `Rga` that skipped `compactedBelow` could take purged entries back. An app's own values are no
safer. Say a new phone writes a register whose value has a new field, and an old phone skips the field. Both now hold the same
write with different values. `LWWRegister` keeps whichever came first when the tags are equal, so the two never agree again, and a phone that
heard it from the old one never gets the field. An `Rga` or a `Fugue` hides such an element, because neither copy can be chosen (#4743). `Quilter`'s own format refuses the
unknown field, so this needs an app that set its format to skip unknown fields. (Run on 2026-12-28, on the JVM. The `LogEntry` row below too.)

**What a change to Raft may be, from the floor on.** The relays of `:kuilt-cluster` follow the same table:

| Change | An older node | Allowed |
|---|---|---|
| a new optional field in a message | skips it | yes, if the rest of the message is still true without it, and the sender takes no answer about it for "does not know". A field that says "these entries are packed" is not. |
| a new meaning for an old field | acts on the old one | no: use a new field |
| a new kind of message | drops it, and reports `FrameUndecodable` | yes, if the group gets on without an answer |
| a new `ForwardOutcome` | cannot read the reply, and the caller waits for its own time limit | no: send `Failed`, or `NotLeader` if the caller may try again, with a new field |
| granting a vote, reporting a copy, or committing in fewer cases | looks like a lost message | yes, if a leader can still be elected, and can still commit what an old node sends and acks |
| any of these in more cases | still counts on the old rule | no |
| refusing a message that was taken before | goes on sending it, and is refused each time | yes, if no build since the floor can send it |
| a new field in a `LogEntry` | stores the entry without it. Once it leads, it sends that on, and two nodes hold different entries at one index. | no: put it in the command, with a higher `needs` if an older node must not apply it |
| a new kind of entry of Raft's own | hands it to the app as a move, unless `needs` stops it | only with a higher `needs`, once a majority knows it. An older node cannot lead from then on. |
| a new field in `ConfigPayload` or `ClusterConfig`, or another moment at which a new membership counts | counts another majority | no |
| answering a read without hearing from a majority first | may have voted for another leader already | no |
| new default timers | keeps its own | yes, while each build's heartbeat interval stays well under the other's shortest election timeout |
| a new default limit, such as `snapshotTotalCeiling` | refuses anything over its own, and is sent it again for ever | yes, if nothing larger is sent than an older node takes |
| `ClientSessionTable`: its bytes, or which entry counts as a repeat | cannot install the snapshot, or applies a move that others skip | no |

`kuilt-raft/module.md` then says that builds from the floor on can share a group. It keeps today's warning for older ones.

**`GamePresence` is shared data as well.** Its voter list is a bare list and cannot take a field. A new word in a phone's slot is no better: an
old host takes that phone for a player and gives it a vote, whatever the word says. If the word is in a host's slot, an old
phone no longer sees a host there. Something new goes in a slot or a channel of its own.

**Three small layouts are simply fixed.** `:kuilt-game` uses the heartbeat's ping and pong words, and can run over a `GossipFrame`, which has no room for a
field. An older member hands a `GossipFrame` with another version number to the app. A frame sent to one member may have a mark of four bytes in front
(`MarkedFrame`), and an older member hands one with another mark to the app too. So a change to any of them raises the floor.

**What stays the app's job:** its own values, moves and snapshots. Until every member has updated, it must not write a value, propose an action or
take a snapshot that an older version of the app cannot read, or change what an existing action does. New facts can go under a new key, or in a
second `Quilter`. The settings of its `binaryFormat` are its job too: other settings write other bytes, and no root matches. `usage.md` says this, and what it costs to get it wrong:

- *One value that an old member cannot read* costs it everything that its author writes afterwards, and every whole state with that value in it. No
  member can clean up any more, since the old one never says that it has caught up.
- *One action that it cannot read* stops it there: `TurnSequencer.events` fails. That is right, since skipping a move would leave it with another game.

**What a device has stored.** A newer build reads every format that a build since the floor has written: the Raft log, and an app's saved state. An older
build refuses a newer format by name, as `DurableStoreRaftStorage` does and as a document does. Another CRDT has no format number, so there it fails with an unknown field or a missing one. A Raft node that goes back past a change of format wipes its log and joins again.

**The numbers.** `ProtocolVersion` counts these frames too, from the PR that changes `Quilter`'s bytes. That PR raises the minimum to its own number. A
later change that does not fit a table raises the floor. One that fits raises only `CURRENT`. Where there is no room, as between the servers of a cluster, nothing checks a version. So such a
change to Raft must also give every message a new tag, as #2160 did, and no frame is then read by halves.

**The tests:**

- **Every kind of frame, with a field nobody knows, reads as if the field were absent.** The kinds are listed from the sealed serializer, so a
  new one cannot be left out. Rig: today's strict codec.
- **A state with a field nobody knows is refused.** Rig: a codec that skips it, on an `Rga` with purged entries.
- **A golden vector is never edited once a release has it.** Those of #2557 are the start. They pin bytes and not results. So each `Quilted` type in
  kuilt also gets two states with the bytes of their `piece`, in both orders, and the bytes after a clean-up if it has one. Rig: another winner at a tie.
  A line above the vectors names them, `// wire vectors: <name>`, and what a released name covers may grow and lose nothing. A line `// not wire vectors:
  <reason>` exempts the ones that may change. A long hex string under neither line fails. Shorter ones and numbers cannot be told from other
  test data, so there the reviewer looks. Enforcer: `verifyWireFormats`.
- **A name or a number that goes on the wire or into a store without a serializer has a vector too:** a channel, a store key, a file, a tag, a hash seed. The dump
  below cannot see it, and two builds that differ in one often do not fail but never hear each other. Enforcer: review for a new one.
- **The released-build test also shares data and a log.**
  - *Data,* which is built: both builds edit an `Rga` and an `LWWMap`, one delta is lost, and one build purges. Once they agree, a round sends no state.
  - *Log:* each build leads in turn, commits, takes a move forwarded by the other, answers a read, hands over, and sends a snapshot. A voter and a learner
    join and leave. A third node takes its log from the older leader. The logs are compared entry by entry, not move by move.
  - *Rigs:* a build that writes a map in another order, one that adds a field to `LogEntry`, and one that no longer sends `Ack`.

- **A build that is old is tested before it is released.** Once 0.8 is out, no test can mend what it does with a newer build. So the current build plays the older
  member against builds made up for the test: an unknown field, an unknown kind beside the old ones, a state and an entry with a higher `needs`, a clean-up that waits for
  silence. The group goes on, and the older member says when it stops. There is one such test for each "yes" in the tables. Rigs: the three above.
- **A dump of every wire format is committed,** beside the ABI dumps, in `<module>/api/wire`: names, kinds, which fields are optional, enum values. Each type
  has a mark. A `fixed` one may not change, a `growing` one may gain optional fields, and an `open` one may gain kinds as well. All are compared with the dump at
  every release from the floor on, since what 0.8.1 adds is as final as what 0.8 had. A change with a higher `needs` will take a written exception that names
  the type, the release and the `needs`. It is built with the first such change. A floor without a tag fails, once a release has had one. Rig: a type that
  gains a required field. Enforcer: `checkWireFormats` and `verifyWireFormats`.
- **The dump cannot see everything.** It misses `@EncodeDefault`, since the compiled serializer does not say that it is there; the value of a default, though not that there is
  one; a codec's settings; a layout written byte by byte; and a bare list or map sent as a whole. It does show `@CborArray` and the like. The first two decide whether an unused new field
  is written, which an old build then refuses. So a new field gets a vector of a state that does not use it, and that vector is the old one.
- **Three changes are carried through the rules on paper first,** in [`floor-changes.md`](floor-changes.md): a new field in a CRDT, a state sent in
  parts, and a type that comes into the floor later. A new kind of Raft entry is still to come. The page also lists what the rules left open, and what was decided.

**After the floor release, from its own jar:**

- **A corpus:** bytes of every type, stored logs and saved states, and a few hundred histories of operations with the state that each ends in. Every later build reads
  them, writes the same bytes, and ends in the same state in three orders. CI compares the files with those at the tag, so no PR can edit them.
- **An upgrade test.** Three nodes are updated one at a time while they commit. One goes back. A device returns after months, with its old stored state. The
  floor and the latest release each run against the current build on every PR, and every release since the floor runs nightly.
- **A guard** fails when a released version is missing from the list of builds under test.
- **A small TLA+ model of the `Quilter` table:** do the "yes" rows keep the data equal, and purged entries gone, in every order of events? Each "no" row has to break
  that. Raft gets a model when somebody first proposes to change a vote, a commit or a membership rule.

No test sees a rule of Raft that changed without a byte. That stays with review, and the table is what it reviews against.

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
- **Let `Quilter` grow by new kinds of message only, with no change to its bytes.** It has worked so far. But a delta goes to everybody at once, so one
  old member would make every sender send each delta twice.
- **Skip unknown fields in the state too.** See *Why the state stays strict*.
- **The formats of `:kuilt-deal`, `:kuilt-heddle`, `:kuilt-otel-tap` and `:kuilt-warp` in the floor too.** They are strict formats of their own, and
  @keddie ruled on 2026-12-28 to leave them out. All members of a room that use one of these run the same build. `usage.md` says so.
- **`Quilter` and Raft without `needs`.** An older end could skip or drop, and never know that it is too old. A build that is out cannot learn it later. @keddie ruled it
  into the floor release on 2026-12-28.
- **A known fault under the floor.** A key that was removed from a `JsonCrdt` and written again could
  lose a write (#3126). The fix changes what is written and how it merges, so the floor would have kept the fault. @keddie ruled on 2026-12-28 that it is not covered until it is fixed.
  **It is fixed, with a format of its own** ([`json-document.md`](json-document.md)). `JsonCrdt` joins the floor with the first release that has it, and is outside until then.
  Until then all members of a room that use it run one build, and `usage.md` says so. The ruling named a second fault, that compacting a list could swap visible elements (#4750). It
  is fixed before the floor ([`list-compaction.md`](list-compaction.md)).
- **`ORMap` had the fault of #3126 too and is in the floor now,** as neither its bytes nor its merge changed, and it asks for values that can safely start again
  ([`json-document.md`](json-document.md#ormap-keeps-only-values-that-can-safely-start-again)). A `GSet` is safe in it, and a register or an `LWWMap` is on the terms given there.
  For a type that a consumer marks `Restartable`, the promise is the consumer's.
- **A spare field in `LogEntry` for entries that an old node may ignore.** An old node could keep such an entry whole, but not act on it, and an entry that some nodes may ignore
  does not need the log. If one is ever needed, a node can say in an optional field that it knows it, and the leader can wait until all have.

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
