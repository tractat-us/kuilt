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
4. **From 0.8 on, a newer kuilt and an older one can share a room, its shared data and its log, whichever
   hosts or leads.** Enforcer: [tests that run a released build](#the-released-build-in-a-room-with-a-newer-one) in a room with this one. Until
   0.8 is released, they have only the current build to put on both sides.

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

### A Hello that comes again while the policy decides

**While the app's `AdmissionPolicy` decides on a `Hello`, a copy of it does not ask the policy again (#4917).** A joiner says the same `Hello` to a
host that leaves its peer list and comes back, and a hub can deliver one twice. Once the host has the proof, it drops a copy: the same key
and joiner nonce, on a link attested as the same principal. A fresh challenge would throw away an answer that may have cost
the app a one-use code, or a person's "yes".

- **A copy is challenged while no proof has come.** The first challenge may have gone with its link.
- **A joiner back on a new link still gets its answer.** The host sends it to the peer id, and the joiner keeps the challenge it answered.
  If the host's own seam listed the joiner as gone in between, that exchange is over (#3211). The host then challenges the copy,
  and asks the policy again.
- **The deadline stands.** A policy that has not answered by then is cancelled, and the next copy is challenged.
- **Replaying somebody's `Hello` gains nothing.** Under his peer id it draws nothing, where before it cost him the answer. From a link attested
  as somebody else it is no copy, and nobody but the holder of the key can answer its challenge.

Enforcer: tests, `HelloRepeatedDuringDecisionTest` and `PendingChallengesTest`.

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

### One Hello that the host reads twice

A joiner broadcasts its `Hello`, and sends the same one to each peer that its seam lists later (#4536). A host can get both. A hub that
hosts a room as a chosen id does: it tells the joiner its new id in answer to the first copy, and the joiner sees somebody it has not greeted.
The host challenges a copy too, unless it is deciding on the proof for the first (*A Hello that comes again while the policy decides*).
It holds only the challenge it opened last, and signs them side by side. So the two can
arrive in either order, and either can be the one that the `Welcome` closes (#4917).

**The joiner keeps the challenges it answered for its latest `Hello`, and the `Welcome` names the one it closes.** The host needs no
change for that, so it works with an older host too.

- **One `Hello` admits once.** After the first `Welcome`, another for the same `Hello` is refused unread, and no further challenge for it
  is answered. The host may have given the seat back over the second proof meanwhile. That is the same admission, and nobody is told anything.
- **It keeps the newest 8 for each sender.** Whoever can write the host's peer id can sign challenges for a `Hello` that he has seen, and 8 of them push
  out the host's. Before #4917 one was enough. He gains nothing by it: one unsigned `Reject` ends the join too. Before the first `Welcome` the joiner
  holds what the signers of the challenges it keeps say of the others, and nothing more of a signer whose challenge has been pushed out.
- **After the first `Welcome` the host is pinned**, so a challenge with another key or room is neither kept nor answered (#4427).

Enforcer: tests, `TwoCopiesOfOneHelloTest`.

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

This is the rooms' part of [the floor](link-layer.md#the-floor) (#4572). A joiner used to name one version, and a host
refused any number above its own. So each wire change shut new phones out of older hosts' rooms.

**A joiner says the oldest and the newest version it speaks,** and the host lets it in when that range meets its
own. In the `Hello` the newest is `protocolVersion`, where older hosts look for it, and the oldest is `oldestVersion`. In
Kotlin the two are one `VersionRange`, which cannot be made upside down. A `Hello` with one number is from below the floor. It
is refused by name, and so is one that arrives upside down. A newer joiner at a host from before this change is
refused by name too, which is why this came before the floor.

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
or a delta, or still keep one.

**And a log.** `ReleasedBuildLogTest` puts them in one Raft group. The two builds are the voters, and each leads in turn, the older one first. The leader takes a move of its own and one that the other forwards, answers a read, and
hands over. The third member comes in as a learner once the log is a snapshot, becomes a voter, makes a move and leaves. The test compares the logs entry by entry, in bytes.

**Six broken guests have to fail the test with the data:**

- one writes the map in another order, so whole states go round for ever;
- one adds a field to the map, and nobody can read it;
- one never sends `Ack`, so the others keep their deltas;
- one never sends `Delivered`, so nobody else can clean up;
- one ignores a clean-up;
- one repeats a delta for ever.

**Two have to fail the one with the log:** one adds a field to each entry that it writes, so the others store something else, and one never sends a snapshot.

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

### The number of the floor

**The floor is the `MIN_SUPPORTED` that 0.8 is released with.** Before the release, each change that an older build cannot read raised it, along with
`ProtocolVersion`. After it, `ProtocolVersion` still steps with each change to the wire, and the floor stays where it is.

### The floor covers `Quilter` and Raft too

A room that lets an old phone in has to keep working for it. The phones in it share data through `Quilter`, and may agree on
one order of moves through Raft. @keddie ruled on 2026-12-28 that the floor covers both.

**One question decides every change: what if the older end never got the message?** Both parts already live with lost messages.
`Quilter` compares digests now and then and sends what is missing. Raft sends again, and never counts a vote or a copy that it
did not hear of. So a change that an older end merely misses is safe. A change that it half understands is not. But an older end misses
it every time, and not once. So the group also has to go on without it: still share its data, elect a leader and commit.

**What 0.8 changed for it.** Raft's messages have new tags and some new optional fields: see [why](#raft-a-leader-that-is-too-old-for-its-own-log). The two envelopes in which
`:kuilt-cluster` relays a message carry it as a byte string (#2747). And in `Quilter`:

- **A `QuiltMessage` carries its state as a byte string.** kuilt reads the message around it with a codec that skips unknown
  fields. It then reads the state with the app's `binaryFormat`, strict unless the app says otherwise. This costs one
  copy, and at most 5 bytes in each frame that holds a state. It has to be a real CBOR byte string. By default `Cbor` writes a `ByteArray` as a
  list of numbers, at up to twice the size.
- **So is a `ByteArray` in the state,** unless the app gives a `binaryFormat` that says otherwise. The default is `Cbor { alwaysUseByteString = true }`.
  Of kuilt's own types inside the floor only `HyperLogLog` has one. `TurnSequencer` has the same default for a `ByteArray` in an app's action.
- **The root is the hash of those state bytes alone.** If it covered a whole message, a new field there that is always written would
  change every root.
- **A state that cannot be read is logged as a warning, once for each peer.** It is dropped and not
  acked, and that costs a lot: see *What stays the app's job*.
- **A state that can be read but not merged counts as one that cannot be read.** `piece` throws for two `BloomFilter`s of different sizes, for one. The warning carries what was thrown. An `Error` or a cancellation still goes through.
- **A whole state says which of its sender's deltas are gone** (`collectedThrough`). A member that joins late may only ever get whole states with the new
  thing in them. If the delta that it needs next is gone, it stops there. Otherwise it would ask for that one again, and get the whole state, at each
  write. If the sender still has the delta, it must *not* stop: that sender may write nothing new, and only hold what another member wrote. One lost
  delta would cut it off for good.
- **A member that cannot read a sender's whole state asks it for deltas only** (`deltasOnly` in a `Resend`). A sender otherwise answers with its state
  as soon as that weighs less than the deltas. It asks for a gap once, and then every half minute, and not again at each delta behind the gap.
- **A sender replays a delta at most once in 5 seconds,** whoever asks. A replay goes to the whole room, and a small `Resend` can name all of them.
- **A member remembers how far it had heard an author that it evicts,** for the last 256 of them. The author comes back with its old deltas gone and a state that
  cannot be read, so nothing else can tell a delta that was heard from one that was missed.
- **`BoundedCounterTransferCoordinator` skips unknown fields.**
- **A clean-up of a `MovableTree` follows a new rule, and that one is fixed from 0.8 on** (#4829). Two members that clean up at the same time by
  different rules can each drop what the other's result rests on, and a node then moves for everybody. So the rule for which moves go is part of the floor,
  as the format is, though it is not on the wire. Golden vectors pin it: *what a clean-up of a tree drops*, in `MovableTreeCleanUpsTogetherTest`. A build may
  drop less, by a lower cut or in smaller parts, since that is what a member does that is behind.
- **The messages for builds from before the floor are gone.** Left in, the table below would have kept them for ever.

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
  from there on and tells the app, but still stores, acks and votes. A build before 0.8 would hand the entry to the app as a move. It can be elected too, and then
  only keeps the log for the others: see [the caretaker](#raft-a-leader-that-is-too-old-for-its-own-log).
  A snapshot and a forwarded proposal have the number as well.
  The bytes of an entry without it are the old ones. The stored log has a new format version, and a build from 0.8 on reads the old one too.

#### Raft: a leader that is too old for its own log

**If the phone that wrote something new leaves, and no phone still in the room can read it, the game pauses. It goes on when that phone comes back, or when one of the others
updates, and nothing is lost.** As long as somebody there can read it, and most of the phones are there, the game goes on by itself. The rest of this section says how.

@keddie ruled on 2026-12-29 that this is in 0.8, the pause included. In the code it is `Office.Caretaker` and `SuccessorSearch` in `:kuilt-raft`. Enforcer: tests, `CaretakerTest` and `TooOldForItsLogTest`, which play the newer build.

*The words.* The members of a Raft group keep one *log*, a list of entries in one order. *Voters* elect one *leader*, which adds the entries, and an entry is *committed* once a majority
has it. A *learner* gets copies and has no vote. A leader's time is its *term*. A new leader first writes an *empty entry*, because it may commit what older leaders left only together with an entry of its own
term. Before a node stands for election it asks in a *pre-vote* whether it could win. `TimeoutNow` is a leader's message to one voter: stand now, without asking.

**Why "never leads" does not work.** N1 and N2 are new, and O is old:

1. N1 leads and writes X, which O cannot read. O stores it, so X is committed. N2 has not got it yet.
2. N1 goes for good.
3. N2 asks for a vote. O refuses, since its own log is longer. That is right, or X would be lost.
4. O may not stand itself. So nobody can lead, although a majority is up and N2 could read X.

Waiting until a majority can read X does not help. Here a majority could. So:

**Such a node stands and votes like any other. If it wins, it is a *caretaker*.** It brings the others up to date, and hands over:

- **It copies its log and its snapshot to the others,** and writes its empty entry, as any leader does. So it commits what older leaders left, and finishes a change of voters that was begun and
  committed. It gives its app nothing from the first entry on that it cannot read.
- **It serves nobody.** It takes no proposal and no read, begins no change of voters, and refuses `transferLeadership`.
- **It hands over by itself.** Once a voter has all of its log and is not too old for it, that voter gets a `TimeoutNow`. This is `transferLeadership`, begun by the leader.
- **To one voter at a time.** It tries another only after an election timeout. Two at once would split the vote, the caretaker could win again, and so on. The model found this.
  Until that time is over it writes nothing either, as `transferLeadership` takes no proposals meanwhile. If it finished a change of voters then, the voter that it chose would lack that entry and lose. Whoever leads next finishes it.
- **A voter's first turn comes at once, and another one after a wait.** The wait begins at what a hand-over takes and doubles each time, up to 32 longest election timeouts. Then it asks the one whose last turn is longest ago. It
  remembers all this when it is elected again, and forgets it once it follows a leader that is no caretaker. Say five voters: caretaker C, two new ones T1 and T2, and two old ones. T1's link works
  only to C. C hands over to T1, which raises the term and so ends C's lead, but gets two votes of five. C wins again. If it chose T1 each time, this would never end, though T2 could win at once. And if T2 is there but never gets the rest of the log, C still asks T1 again, since T1's link may have come back.
- **A snapshot begins again in each term,** since a follower cannot tell the snapshots of two leaders apart. A hand-over ends the caretaker's term, so a voter that needs long for its snapshot would never get it. While one is on its way
  to a voter that had no turn yet, the wait goes on doubling past its limit, so that the voter gets it in the end. That holds only as long as the snapshot gets further. If the voter refuses it, if it gets lost, or if the voter
  goes away, the wait goes back to its limit, and the others have their turns.
- **If no such voter is up, it stays,** and keeps the log for whoever comes. It steps down without a majority, as any leader does.
- **It stands late.** A node that is too old for its log waits one longest election timeout more than others before it asks for votes. So a node that can read the log usually wins first, and no hand-over is needed. The wait
  is added once, and nothing prolongs it that does not prolong everybody's. So where nobody else can win, it still stands.

In the example O wins, copies X to N2 and hands over. If the caretaker crashes on the way, what it copied stays, and the next election may make N2 the leader, or another caretaker. An old node ignores a `TimeoutNow` while it is
too old for its log.

**A node that is too old for its log also stops its own app's proposals.** `propose` on it fails at once, in every role, with an exception of its own, and so do the proposals that were waiting there. Such a node cannot see
the entries from the first unreadable one on, and will not until it updates. A move that its app decides on would be decided without them.

**Its log grows.** It gives its app nothing from that entry on, so its app cannot take a snapshot that covers more. It keeps every entry from there on until it updates.

**What the messages say.** Each is an optional field, and absent it means what the floor release did. The old build writes or reads each of them, so they are in the floor or never:

| Where | What it says | Why |
|---|---|---|
| `LogEntry` | `needs` | see above |
| a snapshot: `InstallSnapshot`, `SnapshotMeta` and what is stored | at least the highest `needs` of any entry in it | A new node may have compacted X away. An old one would give its app a state that it reads by halves. It keeps such a snapshot, passes it on, takes the voters from it, and gives its app nothing. |
| `Forward`, a follower's proposal on its way to the leader | `needs` | An old leader would write it as an entry that anybody can read. |
| `ForwardResponse`, when an old leader refuses that | the highest `needs` that the leader knows | The outcome is `Failed`, since trying again does not help while it leads. The number tells the new app why. |
| the answer to `AppendEntries` | "I am too old for my log" | It is how a caretaker knows whom it can hand over to. A later leader can also keep such a node a learner, or hold back a new entry. |
| `AppendEntries` and `InstallSnapshot` | `ct`, a number: 1 is "I am a caretaker", and 2 is "I am one, and nobody here can take over". A higher one reads as 1. | The others then show no leader, and can say that the group waits for an update. |

An app with a `RaftStorage` of its own has to store `needs`, in each entry and with the snapshot. `RaftStorageConformanceSuite` checks it.

**Every message of Raft got a new tag in 0.8.** A build before 0.8 skips a field that it does not know. It would store X without its `needs`, hand it to its app, never say that it is too old, and lead in full. A room refuses
such a build by name, but a cluster checks no version. With new tags neither end reads any message of the other. A stored log has no tags
in it, so a node keeps its log over the update.

**What the app sees while a caretaker leads** is a group that has no leader yet:

| | On the caretaker, and on any node that is too old for its log | On the others |
|---|---|---|
| `role`, `leader` | `Follower`, and nobody | `Follower` or `Learner`, and nobody |
| `propose` | fails at once, with an exception of its own | waits for a leader, as it does whenever none is known |
| `readIndex`, `changeMembership`, `transferLeadership` | `NotLeaderException` | `NotLeaderException`, as on any follower |
| committed entries | none from the first one on that it cannot read | those that get committed |

Beside `role` the app can read two more things:

- **This node is too old for its log** (`RaftNode.needsUpdate`). That is true whoever leads, and it is the moment to ask for an update.
- **The group waits for an update** (`RaftNode.groupWaitsForUpdate`). The caretaker says so when every other voter that answers it has all of the log, and either is too old for it or has had more than one turn in vain. An update of anybody helps
  there. The others say what they heard from it. "No" does not promise a leader: a voter that never gets all of the log keeps it at "no".

A member that hears no leader for an election timeout goes back to "no". It cannot tell a group that waits from one that it has lost. So it reads what it reads in any group without a leader.

**In a `GameSession`,** a player or spectator who comes back while the group waits gets the session, and the app reads there why nothing moves. So does one whose own app is too old, new or returning. A newcomer
is seated only once somebody leads again, since a caretaker seats nobody. Only the host's device seats and evicts. So while the host's own app is too old, the others play on if one of them can lead, but nobody is seated or evicted.

A host that comes back with a log that is too new for its app gets `LogNeedsUpdateException` from `gameHost`, for that node would never lead. Before it throws, `gameHost` closes the node, takes back that this device is the host, and waits until the node has written the last of what had reached it. So its
vote is missing until the update. The storage keeps the game for the updated app.

A proposal that waits has no time limit of its own. It stays for as long as its caller does, and goes to the next leader. In a group that waits for an update that can be long, and the second thing above tells the app so.

**The limit is the pause at the top.** The caretaker has nobody to hand over to, since no voter that it can reach is able to read its log. One new entry on one node is enough, committed or not. Three cases look better than they are:

- **A learner that can read it does not count.** It cannot lead, and a caretaker cannot make it a voter.
- **Nor does a new voter that the caretaker has not heard of,** when the change that names it had not reached a majority.
- **Nor does a voter that can read it, if the caretaker alone cannot reach it.** The others hear the caretaker, so they refuse that voter their votes, as they do while any leader is there. The group waits until that link works again, or
  until the caretaker goes. A later kuilt can end this from the reader's side (#4943): the voters of 0.8 answer a `RequestVote` that says it comes from a hand-over, even while they hear a caretaker. If the reader has all of the log, it wins. If it
  lacks some, the caretaker's term ends all the same, and a voter that does reach the reader can win and bring it up to date. 0.8 has only the voters' half, and two tests in `CaretakerTest` hold it in place.

So a later kuilt writes such an entry only once every voter can read it, if it can wait for that. A leader hears from each voter whether it is too old for the log so far, and an optional field can say more.

**The model** is [`raft-needs/`](../superpowers/formal/raft-needs/README.md). Groups of three and four are searched in full, within small bounds: two or three builds, crashes, a lost `TimeoutNow`, snapshots, learners, a change of voters, and links that
some nodes do not have. Groups of five are walked at random. Without the rules for the hand-over, elections go round for ever there. Without `needs` on a snapshot or on `Forward`, an app is given what it cannot read. "Never leads" gets stuck as in
the example. What it cannot show:

- **"One at a time" rests on a timer.** The model takes it that an election timeout is long enough to hear from the first voter. If its request for votes is later than that, the vote can still split. Random timeouts make that unlikely to happen again and again, and not impossible.
- **The fields, the waiting proposals and an update are not in it.** Nor are links that come and go. The tests have to carry those.

**Three other ways were weighed and not taken.**

- *Let it stand until it knows that such an entry is committed.* It may not know, and one that does know is stuck as before.
- *A caretaker that steps down at once* in place of handing over. It is as likely as anybody to win again.
- *A caretaker that writes nothing.* It is as safe. But then a leader that writes no empty entry is a second kind of leader, in the code that has the most to lose from one. The empty entry commits only what a majority already
  has, and a node does not have to understand an entry to count its copies.

**Two things are invariants of `RaftSimulation`,** which every Raft test runs through: a node that is too old for its log gives its app nothing from there on, and it is never shown as the leader.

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
| sending only the newest of the answers that wait for a slow leader | takes it for all that the peer has | only if an accepting answer keeps the higher `matchIndex` of the two, within one term. If not, the leader takes what it sent for lost, sends it again, and the peer never catches up (#4833). |
| sending the chunks of a snapshot without waiting for answers, or in another size, or more entries at once | takes them in their order, and answers with what it has and the round of that message. Only the first chunk begins again, and a new term. | yes, and so a follower must go on doing that: a gap or a repeat takes nothing away. A chunk of another snapshot, whatever its offset, takes away all that was collected, and so does a new term. Both are answered with 0 until a first chunk comes. A chunk of a snapshot that the follower has is answered with an accepting `AppendEntriesResponse` (#4893). The leader must not count answers: of those that wait only the newest is sent, and it can be about the next snapshot. And in one term it must not have two snapshots for the same place in the log, since the follower could not tell them apart. `WhatALaterLeaderMaySendTest` plays such a leader. |
| naming in `PreVoteResponse.follows` anybody but the leader that the node hears itself, in the term of that answer, and that is a voter of its own set (of either half while the voters change) | a node that was away while the voters changed takes that leader's log on this word alone, for all of that term (#4899). Without the second half, members who have all removed a leader could keep it by vouching for it to each other | no. The field also names a leader that the app is not shown, such as a caretaker. |
| no longer naming one | such a node stays outside until somebody that it knows leads | no |
| granting a vote, reporting a copy, or committing in fewer cases | looks like a lost message | yes, if a leader can still be elected, and can still commit what an old node sends and acks |
| any of these in more cases | still counts on the old rule | no |
| refusing a message that was taken before | goes on sending it, and is refused each time | yes, if no build since the floor can send it |
| a new field in a `LogEntry` | stores the entry without it. Once it leads, it sends that on, and two nodes hold different entries at one index. | no: put it in the command, with a higher `needs` if an older node must not apply it |
| a new kind of entry of Raft's own | hands it to the app as a move, unless `needs` stops it | only with a higher `needs`, once a majority knows it, and better once all voters do. An older node then leads only as [a caretaker](#raft-a-leader-that-is-too-old-for-its-own-log). The release that writes the first such entry also lets a voter that can read it stand by itself, once it has heard nobody but a caretaker, or nobody at all, for too long (#4943). |
| a new field in `ConfigPayload` or `ClusterConfig`, or another moment at which a new membership counts | counts another majority | no |
| answering a read without hearing from a majority first | may have voted for another leader already | no |
| new default timers | keeps its own | yes, while each build's heartbeat interval stays well under the other's shortest election timeout |
| a new default limit, such as `snapshotTotalCeiling` | refuses anything over its own, and is sent it again for ever | yes, if nothing larger is sent than an older node takes |
| `ClientSessionTable`: its bytes, or which entry counts as a repeat | cannot install the snapshot, or applies a move that others skip | no |

`kuilt-raft/module.md` says that builds from the floor on can share a group, and warns of older ones.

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

**The numbers.** `ProtocolVersion` counts these frames too. A
change that does not fit a table raises the floor. One that fits raises only `CURRENT`. Where there is no room, as between the servers of a cluster, nothing checks a version. So such a
change to Raft must also give every message a new tag, as #2160 did, and no frame is then read by halves.

**The tests.** Once 0.8 is out, no test can mend what it does with a newer build. So they play it as the older member, against builds made up for the test:

- **`Quilter`:** `OlderMemberTest` has one test for each change that the table allows. Each runs once with the change as allowed, and once with it made wrongly, to show that the room would
  notice. `LateOlderMemberTest` has the older member join late, and `OlderMemberRandomTest` loses, delays and reorders frames. `QuilterUnreadableStateTest` holds that a state with a field nobody knows is refused, and not read by halves.
- **Raft:** `TooOldForItsLogTest`, `CaretakerTest`, and `WhatALaterLeaderMaySendTest` for the row about snapshots. In a game, `TooOldForTheGameTest`.
- **The released-build tests** share data and a log, as [above](#the-released-build-in-a-room-with-a-newer-one).

**What holds the bytes and the results:**

- **A golden vector is never edited once a release has it.** They pin bytes and not results. So each `Quilted` type in
  kuilt also has two states with the bytes of their `piece`, in both orders, and the bytes after a clean-up if it has one: `MergeVectorTest`.
  A line above the vectors names them, `// wire vectors: <name>`, and what a released name covers may grow and lose nothing. A line `// not wire vectors:
  <reason>` exempts the ones that may change. A long hex string under neither line fails. Shorter ones and numbers cannot be told from other
  test data, so there the reviewer looks. Enforcer: `verifyWireFormats`.
- **A name or a number that goes on the wire or into a store without a serializer has a vector too:** a channel, a store key, a file, a tag, a hash seed. The dump
  below cannot see it, and two builds that differ in one often do not fail but never hear each other. Enforcer: review for a new one.
- **A dump of every wire format is committed,** beside the ABI dumps, in `<module>/api/wire`: names, kinds, which fields are optional, enum values. Each type
  has a mark. A `fixed` one may not change, a `growing` one may gain optional fields, and an `open` one may gain kinds as well. All are compared with the dump at
  every release from the floor on, since what 0.8.1 adds is as final as what 0.8 had. A floor without a tag fails, once a release has had one. Enforcer: `checkWireFormats` and `verifyWireFormats`.
- **The dump cannot see everything.** It misses `@EncodeDefault`, since the compiled serializer does not say that it is there; the value of a default, though not that there is
  one; a codec's settings; a layout written byte by byte; and a bare list or map sent as a whole. It does show `@CborArray` and the like. The first two decide whether an unused new field
  is written, which an old build then refuses. So a new field gets a vector of a state that does not use it, and that vector is the old one.

[`floor-changes.md`](floor-changes.md) carries four changes through these rules on paper: a new field in a CRDT, a state sent in
parts, a type that comes into the floor later, and a new kind of Raft entry. It also lists what the rules left open, and what was decided.

No test sees a rule of Raft that changed without a byte. That stays with review, and the table is what it reviews against.

## Future

**With the release of 0.8:** `oldKuilt` names it, and [the released-build tests](#the-released-build-in-a-room-with-a-newer-one) then run it. The `maven-central` job refuses a later release without that.

**After it, from its own jar:**

- **A corpus:** bytes of every type, stored logs and saved states, and a few hundred histories of operations with the state that each ends in. Every later build reads
  them, writes the same bytes, and ends in the same state in three orders. CI compares the files with those at the tag, so no PR can edit them.
- **An upgrade test.** Three nodes are updated one at a time while they commit. One goes back. A device returns after months, with its old stored state. The
  floor and the latest release each run against the current build on every PR, and every release since the floor runs nightly.
- **A guard** fails when a released version is missing from the list of builds under test.
- **A small TLA+ model of the `Quilter` table:** do the "yes" rows keep the data equal, and purged entries gone, in every order of events? Each "no" row has to break
  that. A change to a vote, a commit or a membership rule of Raft first goes into [Raft's model](../superpowers/formal/raft-needs/README.md).

**With the first change that needs a higher `needs`:**

- **A written exception in the wire dump,** which names the type, the release and the `needs`. Without it `verifyWireFormats` refuses the change.
- **In Raft, a voter that can read the log stands by itself** once it has heard nobody but a caretaker, or nobody at all, for too long (#4943). That ends the wait that
  [the caretaker](#raft-a-leader-that-is-too-old-for-its-own-log) leaves when it alone cannot reach that voter.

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
- **A Raft node that never leads once its log holds an entry that it cannot read.** A majority could be up and nobody could lead. It leads as
  [a caretaker](#raft-a-leader-that-is-too-old-for-its-own-log). @keddie ruled on 2026-12-29 for all five parts of that: the caretaker with the pause that remains, `propose` that fails at once on a node that is too old,
  the word to the app that the group waits for an update, the empty entry, and the new tags.
- **A known fault under the floor.** A key that was removed from a `JsonCrdt` and written again could
  lose a write (#3126). The fix changes what is written and how it merges, so the floor would have kept the fault. @keddie ruled on 2026-12-28 that it is not covered until it is fixed.
  **It is fixed, with a format of its own** ([`json-document.md`](json-document.md)). That was in time for 0.8, so `JsonCrdt` is in the floor too.
  The ruling named a second fault, that compacting a list could swap visible elements (#4750). It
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
