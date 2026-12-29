# A slow reader and a stopped one: what shows that a link still moves

A room of phones keeps talking while one of them falls behind. An old phone on a poor connection takes
each message a little late, but it takes every one. It should stay in the room. A phone whose app has
frozen takes nothing, and the others should carry on without it after a few seconds. This page says how
a link tells the two apart (#4546).

> **Status: accepted 2026-12-26, partly built.** Every mesh link runs on `PacedConnection`, over TCP and WebSocket, and so
> does every WebRTC link, and a TCP or WebSocket link between two peers that both ask for it. There a slow reader stays and a stopped one goes ([`link-layer.md`](link-layer.md)). On `:kuilt-nw`
> and on Nearby a person still sees what *Current design* describes.
> *Future* is the design to build from. It was accepted, then checked against the code, which found three
> places where it did not hold, and the answers to those were ruled the same day. All of it is under
> *Settled*. #4372 is built ([`nw-rejoin.md`](nw-rejoin.md)), so this is
> next.

## What a person sees today

Somebody sends a lot at once: a long history, a photo, a burst of moves. One friend's phone is slow to
take it all in. After ten seconds or so that friend drops out of the room, and has to join again. The
phone was working the whole time.

Measured on one Mac over loopback, with 1 KiB frames and a reader that never paused for more than 0.2 s:
`:kuilt-nw` cut the reader in 10 runs of 10, and `peerMesh` over TCP in 9 of 10. Runs in which the sender
kept to the reader's pace were never cut. The numbers are on #4546. No real network was measured.

## Invariants

These are the accepted design's. None has an enforcer yet: each names the one it would get, under *Future*.

1. **A peer whose end keeps taking frames is never let go for being slow.** Enforcer: the conformance test
   `aMemberThatReadsSlowlyIsKept`, and the model. Between two peers it is built: `SeamConformanceSuite.slowReadersAreKept`.
2. **A peer that has stopped is let go within `stallBound` of the first frame it does not take.** Enforcer:
   `aMemberThatStopsReading`, which exists, and the model. One exception: on a link that is told about its path,
   the clock stands while the path is out, and one outage ends the link after its own limit, 30 s.
3. **Nobody else waits longer than that for it.** Enforcer: the same test.
4. **The loop that reads a link never waits for the app.** So a report is never stuck behind data that
   nobody takes. Enforcer: a type, `PacedConnection`, which owns the loop.
5. **Every link of a mesh is paced. A link between two peers, over TCP or WebSocket, is paced when both
   Hellos carry the flag.** Enforcer: a type. `MeshSeam` takes a `PacedConnection` and nothing else.
   The shared greeting puts pacing on a link when both Hellos carry the flag, and `LinkSeam` takes only what that
   greeting made.
6. **A frame of any size is cut into pieces before it is sent, and a report can go between two of them**
  . So no link is judged by how long one frame takes. Enforcer: the same type, which owns the
   only writer, and the conformance test `aLargeFrameOnASlowPathKeepsEverybody` (#4562), in both suites.

## Current design

**On a mesh link, what the far end reports decides.** Step 2b is built, and `MeshSeam` has no clock of its own.

**Elsewhere a sender judges a link by its own buffer.** `NwSeam` lets a link go when the transport has not taken one
hand-over of up to 64 KiB in 10 s (#4368, #4456). [`nw-send.md`](nw-send.md) has the rest of that design. A mesh did the same
with each `Connection.send` before (#4402, #4510).

**The buffer says too little.** A send returns when the sender's own transport has room. The far end frees
room as its app reads, but it tells the sender in large steps, not frame by frame. Until the next step the
sender sees a full buffer, whatever the reader does. With a plain socket whose reader took 100 KiB a
second, one send of 1 KiB waited 11.0 s and then went through. The slower the reader and the larger the
buffers, the longer that wait. This was seen on TCP. For Network.framework it is inferred from the same
symptom.

**So the rule cuts a slow reader, and still cannot be dropped.** Before it, one peer that stopped reading
held up every broadcast for ever.

**`LinkSeam` over a link that is not paced, and `:kuilt-nearby`, have no rule at all** (#4526). Over a WebSocket such a send never
waits, so frames for a stopped peer pile up in memory until a ping ends the session. Two kuilts of today always pace that link (#4509).

## Future

### #4546: the far end says what it has taken

The whole design, top down. Folds into `docs/usage.md` where that page speaks of slow peers.

**The idea.** Each end counts what it has taken from a link, and tells the other end the count now and
then. A sender then knows two things that its buffer never told it: that the far end is alive, and how far
behind it is.

**The rule has five parts.** Parts 1 to 4 were accepted first. Part 5 came from the check against the
code, and parts 1 and 4 changed in detail because of it.

1. **A report.** An end counts each piece of data once it has passed it on. A report carries that count,
   for the link's whole life. It is sent when something new has been counted: at once when a quarter of
   the window is unreported, and otherwise 100 ms after the first unreported piece. A writer with data in
   hand sends an owed report before its next piece. An idle link sends none.
2. **A window.** A sender keeps at most a *window* unreported on one link: 256 KiB, where each piece
   counts for its payload and 64 bytes. There is no separate limit in frames. A sender with a full window
   waits. Each end names its own window when the link opens, and keeps that much room for the link.
3. **A clock.** While anything is unreported, a clock runs. Each report that names a higher count starts
   it again, and so does one that names the same count again (#4903). When it reaches `stallBound`, 10 s, the
   link is let go, as today: cut first, then the peer leaves `peers`.
4. **Data that arrives counts too, up to a window.** What arrives from the far end buys time on the
   clock: 64 KiB buys one `stallBound`, and less buys its share. A piece
   counts here as it does in the window, with its 64 bytes. The clock is never set back past zero.
   Once a window's worth has arrived and no report with it, only a report does.
5. **Pieces**. A frame goes over the link in pieces. A full piece carries 65,472 bytes, so with
   its 64 bytes it counts for exactly 64 KiB, and a window of 256 KiB holds four. A frame of that size or
   less is one piece, and looks as it did. Reports go between pieces, in both directions.

**Why pieces.** The accepted design sent a frame whole and gave its clock more time for a large one: a
second for each 32 KiB over 64 KiB. That fails in three ways, and the model now shows each.

- *The far end has no such allowance.* Bob sends Ann a 1 MiB photo over a poor connection, 16 KiB a
  second. Ann sends Bob one small message. Bob takes it at once, but his writer is busy with the photo for
  64 s, and his report waits behind it. Nothing of the photo "arrives" at Ann until all of it has. Ann lets
  a healthy Bob go after 10 s (`windowCredit bigBothWays`). Today she keeps him.
- *The allowance is a guess at the network.* It is right at 32 KiB a second. On a slower link the sender
  itself gives up on a frame that is moving (`windowCredit bigSlow`).
- *The allowance is paid when the peer is dead.* A sender waits the whole allowance for a peer that froze:
  over eight minutes for a frame of 16 MiB (`windowCredit bigStops`).

With pieces, a report comes back for each one, and each piece that arrives buys time. A frame of any size
is then judged like any other traffic: 64 KiB in each bound. The allowance goes, and so does "a frame that
fits no window goes alone" (`pieces bigFrame`, `bigBoth`, `bigBothWays`, `bigSlow`, `bigStops`).

**Why 65,472 and not 65,536.** Each piece counts for its payload and 64 bytes, so a piece of 64 KiB
would count for 65,600, and a window of 256 KiB would hold three of them, not four. The figures on this
page come from four: a report each quarter window, 256 KiB for each round trip, and the 50 s. So the
piece gives up 64 bytes and the ruled window stays. Where the page says "64 KiB" of a piece, it means
what a full piece counts for.

**The smallest window is one full piece, 64 KiB.** With less, a full piece would never fit, nothing would
be unreported, and no clock would run: a wait with no end, chosen by the far end. So:

- an `Open`, or an `NwHello`, that names a window under 65,536 ends the link, as a bad hello does;
- our own setting cannot be made that small. The window is a type whose constructor refuses it.

A sender does not cut pieces smaller to fit a small window. That would be a second rule for the same case.

**Where a frame shows before it is whole, today.** The fault above needs a frame that shows nothing
until its last byte is in. That is true of some fabrics and not of others.

| Fabric | Can the receiver see part of a frame? | Can a report pass a frame that is under way? |
|---|---|---|
| anything on `Connection`: a mesh, `LinkSeam` | No. `incoming` gives whole frames. Under TCP, `framed()` in `:kuilt-stream` waits for the whole body before it emits. Under WebSocket, Ktor gives whole messages. | No |
| `:kuilt-nw` | Yes. The transport hands `NwFramer` raw bytes as they come, and the seam already notes that a frame has begun (`Heard.midFrame`). | No. A frame is written 64 KiB at a time, but nothing on the wire marks those writes, so nothing can go between them. |
| `:kuilt-nearby` | Its own pieces, see below | Not paced in this build |

So on `:kuilt-nw` a receiver could count arriving bytes with no change to the wire, and on `Connection` it
cannot without a new member that WebSocket could not supply. On neither can a report pass. And a report
must: arriving data buys a window's worth of time and no more, so an end that is 16 s into its own large
frame has to get its report out. That needs a boundary on the wire, on every fabric. On `:kuilt-nw` the
64 KiB write that exists becomes the piece.

**Why a code and not a header.** `:kuilt-nearby` already cuts messages up. Its `ChunkCodec` gives each
piece a message id, an index and a count, 8 bytes, because Nearby has no single writer and two messages'
pieces can mix. That header is also where #1819 came from: the count in the first piece sized an array,
a later piece named a different count, and 16 bytes from a peer left the seam deaf for good. It now needs
a cap on unfinished messages and a list of dropped ids.

A paced link has one writer and keeps order. So a piece needs no id, no index and no count, only "more
follows" or "this ends it". The receiver holds one frame being rebuilt, and nothing in a piece says how
large that frame will be. There is no field for a peer to lie in. The limits that remain are checked as
each piece is joined:

- the frame so far, with this piece, is within `maxFrameBytes`, or the link ends;
- a piece carries at most 65,472 bytes, and one with more to follow is not empty, or the link ends;
- a link that ends after a piece with more to follow, and before the piece that ends the frame, has
  failed. It is a cut-off stream and not a clean close, though it ends between two frames of the link
  below. `framed()` cannot know that, so the joining type says it. The same holds on `:kuilt-nw`;
- a bad piece ends the link with a reason. It never throws into the reading loop, which is how #1819
  made a seam deaf.

**One shared type does the joining:** a small one in `:kuilt-core` beside `LinkPace`, with no IO, used by
`PacedConnection` and by `NwSeam`. A sender cuts to 65,472 bytes, or to what the link below carries if
that is less. Nearby keeps `ChunkCodec` and its wire for now. If it moves onto `Connection` (#4526) it gets these
pieces with the rest, at the 32 KiB that Nearby carries, and `ChunkCodec` can go. Lifting `ChunkCodec`
itself into `:kuilt-core` was rejected: it solves mixing, which a paced link does not have, at the price
of the header.

**Where a piece is counted**.

| Piece | Counted when |
|---|---|
| one that ends its frame, or is the whole frame | the frame has gone into the inbox that the app collects from, as ruled |
| one with more to follow | the reading loop has joined it to the frame being rebuilt |

A piece with more to follow cannot wait for the inbox, since its frame is not whole yet. If it waited, a
frame larger than a window could never cross: the window would fill with its pieces and nothing would be
reported (`piecesAtInbox bigFrame`). So the reading loop counts it as it joins it. Joining never waits for
the app. A frozen app is still noticed, because the last piece of each frame is counted at the inbox.

**The memory for one link** at the receiver is then:

- one window of pieces that are not yet counted, 256 KiB and 64 bytes for each piece; and
- one frame being rebuilt, which `maxFrameBytes` limits. A link holds that much today while it reads a
  frame.

The reading loop joins no piece of the next frame while a whole frame waits for the inbox. So there is
never a second frame being rebuilt. A far end that sends pieces past `maxFrameBytes` with no end is cut.

**The app's inbox and each peer's [hold](nw-send.md#what-had-arrived-on-an-older-link-comes-first)** have a limit in bytes too, since #4897. With the defaults each takes
256 frames or 4 MiB, whichever comes first. All links of a mesh share one inbox. A link of two has the inbox only. One larger frame goes in when nothing else is there. Until #4897
only the frames were counted, so an app that read nothing could have 4 GiB there.

**The most that can be there for an app that reads nothing** comes with frames of 16 MiB: one in the inbox, one in each hold, and one on each link with its window.
These numbers are calculated, not measured:

| | One link for each peer | Two links for each peer, and the holds in use |
|---|---|---|
| 1 peer | 32 MiB | 65 MiB |
| 20 peers | 341 MiB | 986 MiB |

**Links that have ended come on top.** A frame that waits as its link ends goes on waiting, and nothing limits how many such links there are. So a peer that comes back
again and again to an app that reads nothing leaves one frame there for each visit ([#4914](https://github.com/tractat-us/kuilt/issues/4914)).

**The bytes follow from the frames:** 16 KiB for each frame that the app's `DeliveryPolicy` allows, and at least 4 MiB. So an app that asks for more frames has
room for more bytes, and there is one setting and not two.

**Why the window, when the ruling asked only for the report.** A report travels on the same link as
data, in the other direction. Suppose both ends send more than the other reads. Then each end's report
sits behind the other end's unread data, and arrives late by however long that data takes to read. With
1 MiB waiting and a reader taking 10 KiB a second, that is over a minute and a half. Each end would cut
the other while both were reading. The model shows this (`report bothWays`). The window ends it: an end
never sends more than the far seam has room for, so the far seam can always read its link at once, and a
report is never behind unread data. This figure is derived from the code and the model. It was not
measured.

**Why arriving data counts.** A report cannot pass what its own end has already written. Say Bob's phone
is sending Ann a long history over a poor connection, 16 KiB a second, and has a full window on its way.
Ann sends Bob one small message. Bob takes it at once, and his report goes out behind that window: 16 s at
256 KiB, and 64 s if the window were 1 MiB. With the report alone, Ann would let a healthy Bob go. The
model shows it (`window slowNet`). But Ann can see that Bob's link is moving: his history is arriving. And
she knows how much can be ahead of his report, which is one window of his. So what arrives buys time on
her clock, and no more than a window of it. Derived and modelled. When the slowest pace was measured, below, no link was let go
because that window had run out.

**The slowest pace that is kept**. Two people on a poor connection send each other photos at the same time. They need a network
twice as fast as when only one of them sends: about 13 KB a second each way, and not 6.5.

| What is slow | Kept down to | Why |
|---|---|---|
| the far app | one frame in each 9.8 s, from whichever peer | each frame that enters the inbox is reported, and while a frame waits, its sender hears that the app goes on. Each of the two can be up to 0.1 s late |
| the network, while one end sends | 64 KiB in each 10 s, about 6.5 KB a second | one piece must cross and be reported inside a bound |
| the network, while both ends send | 128 KiB in each 10 s, half of it each way: about 13 KB a second | the report can wait behind one piece of the far end's own, so one piece must cross each way inside a bound |

For the network there is one sum. A link is safe while

> the time of one piece out, and of one piece back if the far end sends too, and the round trip, are less than 10 s together.

*Why the piece back counts.* Ann and Bob have 12 KB a second each way, so a full piece takes 5.5 s. This is from a run in memory:

| Time | What happens | Ann's clock |
|---|---|---|
| 0 s | Ann sends a piece. Nothing else of hers is unreported. | 0 s |
| 4.7 s | Bob starts to send a piece of his own. | 4.7 s |
| 5.5 s | Ann's piece reaches Bob. His report has to wait behind his piece. | 5.5 s |
| 10 s | Ann lets Bob go. Nothing has come from him. | 10 s |
| 10.2 s | Bob's piece would have been in, with the report right behind it. | |

Arriving data does not help her. A piece buys time once all of it is in, and not before. Once both ends send all the time, a
piece comes in every 5.5 s and nobody is let go. The danger is when one of them starts.

*What the round trip costs.* It comes off the 10 s. At a round trip of 1 s, one end that sends needs about 7.3 KB a second, and two need 14.6.
At 5 s it is 13 and 26.

`SlowestPaceTest` holds both numbers, without a round trip. They were measured on the JVM, over links in memory on virtual time, and they were
the same for a link of two and a mesh of two, for frames from 64 KiB to 16 MiB, and whether the network held nothing or 1 MiB on its way. Real TCP
on one machine through a throttle, with both ends sending, was let go at 12 KB a second and kept at 14. No real slow network has been tried.
Smaller pieces would keep a slower one ([#4879](https://github.com/tractat-us/kuilt/issues/4879)).

*Why time is bought by the byte.* The accepted wording of part 4 said "each 64 KiB that arrives starts the clock again". Counted in whole
frames, that keeps less than it says. With frames just under 64 KiB, almost 128 KiB can arrive between
two restarts, so data that keeps arriving had to come at up to 13 KB a second. Buying time by the byte makes that 6.5 KB a second for
frames of any size. The model's pieces are all one size, so it shows the shape and not this number.

**One frame in 9.8 s is for the whole seam.** Suppose five peers flood one phone whose inbox is full. Each frame the app takes frees one place, and the
links take turns for it. So each link sees a higher count for every fifth frame only. In between, each of the five hears that the app goes on. A test
has twenty that flood an app which takes one frame in 8 s, and all twenty are kept. At one frame in 9.9 s peers are let go.

**A frame may be 16 MiB, on WebRTC too.** An app whose inbox is full still has to free a place in 10 s, so an app that
needs longer than that for one large frame is let go. Chunks of 64 KiB avoid it.

**What counts as read.** A frame counts when the seam has taken it off the link and put it in the inbox
that the app collects from. It does not wait for the app to collect it. A frame that the seam is holding
back to keep order, as `:kuilt-nw` does while a link is replaced, counts when the hold takes it. A full hold
takes none: [`nw-send.md`](nw-send.md#what-had-arrived-on-an-older-link-comes-first) has the rule.

| The far app | What happens |
|---|---|
| reads slowly but steadily | Reports keep coming. It is kept, at any pace down to one frame in 9.8 s. |
| pauses, with room in its inbox | Frames go into the inbox and are reported. Nothing happens. |
| pauses for good, and the inbox fills (256 frames or 4 MiB by default) | The next frame is not reported. 10 s later the peer is let go. It takes 13.3 s at most if frames were waiting as the app stopped. |
| is frozen with its whole process | The same, from the first piece it does not take. |

So an app that pauses for more than 10 s on a healthy device is kept for as long as its inbox has room.
After that it is let go, as it is today. What changes is the measure: the inbox, which the app chose,
and not the kernel's buffers.

**The same count again says "my app goes on, and your next piece has no room yet"** (#4903). Say Ann's inbox is full of other peers'
frames, and her app takes one every second. Bob's frame has come, and waits behind twenty of them. Its last piece is not counted before it is in the inbox,
so for 20 s Ann has no higher count to name, and Bob would let a healthy Ann go. So Ann may repeat her last report while a frame of his waits:

- **only if her app has taken something since the last one.** An app that has stopped gives no sign, and Bob finds out;
- **at most once in a third of the `stallBound`,** and of 10 s if that is less. Ann does not know Bob's bound, and with a longer one of her own she would repeat too late. On a slow network more of them would hold up Ann's own data, and Bob's reports for it. The
  model shows that this can cost a link (`piecesRepeatOften behindSlow`).

For Bob the same count starts the clock again while he has something unreported, and else it changes nothing.

| What else he counts | With the same count again |
|---|---|
| the window | makes no room |
| a link that another has replaced | its clock starts again as with any report. It is no quieter by that: what was sent on it is still unread. `drainLimit`, 30 s, still ends it |
| a link that the far end has cast doubt on (`drainBound`, 2 s) | the doubt is over, as after any report |
| a path that is out | the outage is as long as it was, and `pathBound` still ends the link |
| how long the link was good, for the back-off | good up to here |

A lower count changes nothing, as before.

**A build may rely on this from 0.8 on.** Every kuilt from 0.8 takes the same count as a sign, and no release before it sends reports at all. The rule changes
no byte, so `ProtocolVersion` stays. A mesh sends it, and so does a link that `identified` or `greeted` wove (#4897). `:kuilt-nw` does not yet.

**The reader never writes.** The loop that reads a link notes that a report is owed. The link's one
writer sends it, ahead of any data that is waiting, and between two pieces of a frame. If the reader
wrote the report itself, two ends with full windows would each wait for the other to read: the model's
`inline` rule.

**What a report costs.**

| Link | Cost |
|---|---|
| idle | Nothing. No report, no timer, no keep-alive. |
| slow traffic | One report of 9 bytes for each 100 ms in which something arrived. |
| fast traffic | One report for each quarter window, 64 KiB. |
| a large frame | One byte more for each piece, so 256 bytes for a frame of 16 MiB. |
| a phone's radio | A report follows data by 100 ms at most, while the radio is still awake for that data. Nothing wakes it. |
| speed | At most one window for each round trip of a report. At 100 ms that is 256 KiB each time, about 2.5 MiB a second, for frames of any size. On a local network it is no limit. The window is a setting. |
| memory | One window for each link at the receiver, and the frame being rebuilt. |

**The clock.**

- It starts when a link goes from nothing unreported to something. A piece sent just now has its full
  10 s, however long the link was idle before.
- It also runs while the transport has not taken what it was given: a report, a hello, a goodbye, an echo,
  or a piece of data that the far end has already reported. When the transport takes it and nothing is
  unreported, the clock stops.
- **It counts in ten slices.** A slice that took far longer than it should counts as one slice. So a
  device that was suspended wakes with one slice more on its clocks, reads the reports that came
  meanwhile, and cuts nobody for its own sleep. A clock read off the wall would cut every link at
  once (the model's `windowWall`). If that one slice would be the last, the device gets one more, once, to
  read those reports in.
- A device that sleeps for more than `stallBound` has stopped, as far as its peers can tell. They let it
  go, and it joins again.
- **While the path is out, the clock stands still.** The far end is not to blame, and it may come back. The clock then
  goes on from where it was, as in `nw-send.md`, so a path that comes and goes cannot keep a dead link. Built for every
  link whose `LinkTraits.path` is watched. On WebRTC ICE says it: `disconnected` stops the clock, `connected` starts it again.
- **A path that stays out ends the link after 30 s,** whether or not anything is on its way. A second outage has its own
  30 s. That is how long WebRTC goes on sending to a far end that does not answer (RFC 7675). `:kuilt-nw` gives 10 s,
  its `wovenPathGrace`, and brings that number as `MeshLimits.pathBound` when it moves here. A transport that knows that the path is gone
  for good says so sooner, through `LossSignalled`. WebRTC does for `failed` and `closed`.
- **When it runs out, it tells the seam directly**. If the app has stopped collecting, the loop
  that feeds the inbox is waiting there, and would never see its link end. So the clock calls the seam,
  which cuts the link and takes the peer out of `peers`. It does not wait for a loop to notice.

**A far app that sends and never reads** is the one that gains from part 4. It is let go after its
window's worth has arrived and one bound more: at the slowest pace that counts, 50 s in place of 10. A
frozen peer sends nothing, and goes in 10 s as before. Without the limit of a window it would never be let
go while it kept sending (`windowAnyData`). With large frames it is the same (`pieces bigDeaf`).

**How the window is settled.** Two things pull on it. A larger window is faster on a path with a long
delay. A smaller one bounds the 50 s above, and the memory for each link. The slowest network that is
kept does not pull on it, because of part 4. Without part 4 it would: the window could be no more than
the slowest network carries in one bound, 64 KiB, which is about 640 KB a second at 100 ms. 256 KiB is a
starting value for traffic made of messages. An app that moves large files over a long path sets it higher.

**A far end that lies.** A report that names more than was sent ends the link. The piece
that is being handed over counts as sent, because the far end can take it, and say so, before
`Connection.send` returns here. A far end that sends past its window ends the link too. A far end that reports
what it has not read gains only what a slow reader has by right: the sender waits for it. It can stretch
that to one `stallBound` for each piece the window and the transport hold, because it
cannot report what was never sent. With the same count again it can stretch it for ever (`piecesRepeat liar`). An honest peer that takes one frame every nine seconds slows a mesh
as much, for as long as it likes. Telling such a peer from a slow phone is a job for the room, not the
link.

**What it does not do.**

- **It does not time a slow network apart from a stopped reader.** A link that is too slow for one piece
  in each bound, or for one each way while both ends send, is still let go. *The slowest pace that is kept* has the numbers.
- **It finds no peer on an idle link.** With nothing unreported, no clock runs. Presence and the session's
  heartbeats do that. On a busy link the two work together. A ping cannot pass a large frame, so
  `HeartbeatPartitionDetector` takes the bytes of an unfinished frame as a sign of life (`Seam.arrivedFrom`), and
  holds no silence against a peer while a ping still waits on this device. It can afford the second because this
  rule lets a peer go that takes nothing for 10 s. `HeartbeatConfig.timeout` has the limits (#3620).
- **A frozen peer that was reading a large frame is noticed a little late on a slow network.** Reports
  that were already on their way still restart the clock as they arrive. The delay is what the network
  was holding, and no more (`pieces bigStops`).

### Where it lives

**One type counts, and one decorator applies it.** `LinkPace` in `:kuilt-core` holds the counts, the
window and the clock. It does no IO and reads no clock of its own, so it runs on virtual time.
`PacedConnection` wraps a `Connection` with it. It cuts each frame into pieces and tags them, reads the
link in its own loop into room of one window, rebuilds frames, answers reports, and makes `send` wait for
the window. It takes the place of the pump that every mesh link has today (`singleCollection`), and keeps
that pump's order at the end of a link: the frames already taken first, then the failure.

| Fabric | How it gets the rule | What it gains |
|---|---|---|
| a mesh, over TCP or WebSocket | `PacedConnection`, through `peerMesh` | A slow reader is kept. Over WebSocket, at most one window waits in Ktor's queue, and a stopped peer goes in 10 s, with or without a ping. |
| TCP between two peers (`TcpLoom`) | `PacedConnection`, through `greeted`, when both Hellos ask. Built. | The same, and `LinkSeam` gets a rule for the first time. With an older or foreign end, the link is as before. |
| WebSocket between two peers (`WebSocketSeam`) | the same `Hello` as TCP and the same flag, through `greeted` (#4565). Built. | The same as TCP. A frozen peer's messages no longer pile up (#4509). Older kuilt builds, and clients that are not kuilt, can no longer open this link. |
| `:kuilt-nw` | `NwSeam` uses `LinkPace` with its own frames | A slow reader is kept. See below for what else it needs. |
| `:kuilt-webrtc` | `PacedConnection`, through `greeted`. Built. | A slow reader is kept, and a stopped one goes in 10 s. The browser itself never holds a send back. |
| `:kuilt-nearby` | not in the first build | It is a seam straight over its SDK, and moves onto `Connection` first ([`link-layer.md`](link-layer.md)). |
| `InMemoryLoom` | not at all | It has no link. Whether it lets a member go is still #4513. |
| `CompositeSeam` | nothing to do | Its plies end their own links. "No timer in the composite" stands. |

**What the transports already give, and why it is not enough.** TCP acknowledges bytes that reached the
far kernel, not bytes that anything read. A WebSocket ping shows that the far library reads, when the
app has turned pings on, and after 30 s by default. Network.framework reports that its own stack took
the bytes. A WebRTC data channel reports its own queue. None of them says that the far app is taking
frames. What is said here of Nearby was read, not run.

**A link is paced from its `Open`, and it is used once both `Open`s are through.** The hello goes as it
does today, in the clear. Then, on every link, at construction or later:

1. **An end sends `Open` when it has let the link in and reads it.** Reading means the link's own loop,
   into the link's own room. It does not wait for anything else: not for the far `Open`, and not for a
   choice between two links.
2. **An end takes a link into the seam only once it has read the far end's `Open`.** Until then the link
   is not listed, is not sent to, and does not take part when two links join the same two peers. This is
   the step that `MeshSeam.admitOrReject` does today straight after the hello.
3. **Waiting for the far `Open` belongs to forming the link,** before the seam owns it. The caller who
   is forming the link bounds the wait and closes the link if it gives up: the accept pump's
   `handshakeTimeout`, or whoever called `peerMesh`.

So nothing is ever sent to, or waits on, a link whose far end has not opened.

- **A peer that says hello and then freezes is never in `peers`,** and holds up nobody. An earlier draft
  listed the peer at its hello and made a send wait for the `Open` with no clock, and a peer that froze
  in between held every broadcast for ever (`piecesOpenWaits openNever`).
- **A second link to a peer that is already listed changes nothing until it has opened.** Today a second
  link that wins the choice replaces the first at once, under the lock, and every broadcast goes to it
  from then on. If it did that before its far `Open`, a far end that froze there would hold every
  broadcast for ever, with the peer still listed through the old link and nothing to take it out. With
  step 2 the old link stays the live one until the new one has both `Open`s. A link that loses the choice
  has both as well, so its goodbye can always be sent.
- **The choice stays what it is:** a function of the two nonces, which both ends work out alike. An
  earlier draft tied the `Open` to that choice, which is what opened the gap above.

**The two ends take the new link at different moments,** each when it reads the other's `Open`. That is
so today too, with the hello. Read in `MeshSeam`, and not run:

- *Order.* Say Ann takes the new link first. She sends new frames on it, and on the old link what she had
  begun and then her goodbye. Bob has not taken the new link yet, so its frames wait in the link's room,
  uncounted. When Bob reads Ann's `Open` he takes the link, gives it its place behind the old one
  (`PeerArrivals`), and only then starts to read it. So the new link's frames go into the
  hold, behind the old link's last frames. The other way round is the same. Data may sit right behind
  the far `Open`: it is in the room until the reader starts, and the reader starts after the hold.
- *A goodbye that comes before our own choice.* Bob may read Ann's goodbye on the old link before he has
  taken the new one. He remembers it, so his drain ends as "goodbye" once he has taken the new link.
- *Who owns the link.* `addLink` keeps "no caller suspension after adoption". The wait for the far `Open`
  is before adoption, so a caller that is cancelled there, or an accept pump that times out, closes the
  link.
- *A link that dies between the two `Open`s.* The end that had not taken it closes it and keeps the old
  one. The end that had taken it is by then draining the old one, and loses the peer when the new link
  fails. Both then join again. That is what a second link that wins and then dies costs today, and this
  design does not make it cheaper.

**A mesh built from several links takes each one as it opens.** `buildMesh` builds the seam first, with no
links, greets them all at once, and takes each link by the steps above. `peerMesh` returns when every link has been taken or has
failed. If it waited for every far `Open` before reading any link, one far end that was slow to open
would cost another its place: that other would have listed this end, sent to it, and had nothing counted.

**No new cycle can form.** An end's `Open` on a link depends on three things: the far hello on that link,
this end's hellos on the links it was built from, and its own decisions. It never depends on a far
`Open`. Every end sends its hello before it reads anything. So `Open` waits on what the hello already
waits on, and a set of callers that could wait on each other for `Open`s would wait on each other for
hellos today. The callers in this repository, found by search:

| Caller | Shape | Cycle? |
|---|---|---|
| `MuxServerLoom`, `VoterMeshAssembly`, `HostedOverlay`, the test `MeshHarness` | a hub that starts empty, with an accept pump for each connection | No. Nothing waits for anything else to be built. |
| `KtorHubLinkLoom`, `InMemoryRoomFabric`, the test `StarHarness` | `peerMesh` over one link | No |
| the test `PartialMeshHarness` | several `peerMesh` calls at once, each over several links | No. Each sends every hello and decides for itself. |

A mesh whose accepts waited for its own dials to finish would deadlock on the hello today. None was found.

**A host that takes long to decide.** Through a hub, the accept pump gives a host's whole `addLink`,
`LinkAdmission.admit` included, `handshakeTimeout`: 10 s by default. After that it closes the link. So a
host that takes longer loses the joiner today, and still does. What changes is smaller: today the
joiner's `join` returns at the hello, and the host may still turn it away after that. Now `join` returns
when the host has let it in. `LinkAdmission.admit`'s KDoc has to say that the joiner waits outside while
it runs. That was ruled by @keddie, under *Settled*.

**Why not a clock on the wait for `Open`.** It would also end the wait (`piecesOpenClock openNever`).
But it would be a second limit beside `handshakeTimeout`, and it runs only when a send is waiting, so it
would need the peer listed before it had opened. The model shows what that costs when the two limits
differ: a far end that is alive and slow to open is cut (`piecesOpenClock openLate`). With the steps above
there is one limit, the one that exists (`pieces openLate`).

**`:kuilt-nw` has no such state.** Its window rides in `NwHello`, so its hello is its `Open`. It knows a
link's peer only from the far hello, and chooses between two links only then. It reads every link from
the start, in one loop. So no link there is listed or chosen before the far end has said its window. This
was read from `NwSeam`'s KDoc and not traced.

**None of this has a model.** The model has one link. [`nw-link-loss`](../superpowers/formal/nw-link-loss/README.md)
has two, but for `:kuilt-nw`, which lacks this state. Its `peer` variants, for step 5 of #4572, wait for each `Open`. So step 2b has these tests, on virtual time, in `MeshLinkGreetingTest` and `MeshSeamStallTest`. The last one waits for what is
not built:

- a second link that wins the choice and never opens: broadcasts go on over the first link, the peer
  stays listed, and the second link is closed at the limit. Taking a link at its hello must turn it red;
- the two ends take a new link at different moments, with frames sent across it in both directions and a
  frame right behind the `Open`: each arrives once, in order;
- a caller cancelled while it waits for the far `Open`: the link is closed, and nothing is listed;
- a link that dies between the two `Open`s: the end that had not taken it keeps its old link;
- a goodbye read before our own choice: the drain still ends;
- a mesh built from three links, one of whose far ends opens late: the other two are read meanwhile,
  and neither is let go.

This also settles two smaller things. The greeting reads the Hello with `firstOrNull()`, which ends the
collection: the Hello is not paced, so nothing has to be counted there. And the Hello of
`docs/tcp-wire.md` stays exactly `9 + idLen` bytes, since the window travels in `Open`.

**A link that is replaced, in a mesh and on `:kuilt-nw`**. When two links join the same two
peers, one is kept and the other is drained: each end writes what it had begun, then a goodbye, and the
link closes. Pacing changes two things about that.

- **Reports follow a goodbye.** Today a link's writer ends with its goodbye. But the far end may be
  part-way through a frame, and it needs reports to finish. Without them it waits for a window that never
  opens, and lets a healthy link go (`piecesByeEnds goodbye`, `bigGoodbye`). So a goodbye means "no more
  data from this end", and after it an end still reads, counts and reports until the link closes.
- **A link closes when both goodbyes are through, not on the first one read.** Built. With a window our
  last frames may still be waiting for the transport, with our goodbye behind them, so a close on the far goodbye would
  lose whole frames (`piecesCloseOnBye goodbye`). Since #4572 `MeshSeam` waits until those frames are reported as well.
  [`nw-send.md`](nw-send.md) has the limits. `:kuilt-nw` waits until our own goodbye has gone to the transport.

An earlier draft of this page said that a mesh link has no goodbye. It has: `MeshFrameType.Goodbye`.

**What `:kuilt-nw` needs besides**. Three things, each found by reading `NwSeam`.

- **The clock also covers what no report covers.** The hello, the goodbye and the echo are not data.
  Today's rule is their only limit: without one, a hello that the transport never takes blocks the loop
  that reads every link, and a goodbye that it never takes keeps a drain for ever. So the same clock runs
  while any hand-over is out. It is one clock and one rule. It is safe now because of the window: a
  sender never has more than a window on its way, so a hand-over that the transport has not taken in
  10 s is no longer a slow reader (`pieces refused`; every other `pieces` row has this clock on).
- **A goodbye means "no more data from this end", and reports follow it.** This is the rule for a
  replaced link below, as `:kuilt-nw` needs it. Invariant 1 of [`nw-send.md`](nw-send.md) becomes: hello,
  then data and reports, then goodbye, then reports only. That page changes with the code, not before.
- **Room for each link, and turns between them.** `NwSeam` has one loop and one stage of 256 frames for
  all its links, in the order frames arrived. Each link needs room of its own, one window, so that the
  loop never waits for the app. And the step that feeds the inbox must take one frame from each link in
  turn. In arrival order, one peer's single frame could wait behind another peer's whole window, about
  4,000 small frames, and a steady app would look stopped to the first peer. This part has no model: the
  model has one link.

`limitHoldBack` still uses `stallBound`, so the setting stays.

**What the model has, and where the code has it.** The model gives each end these values and events. A
worker building from this page puts each one where this table says.

| In the model | In the code | When it changes |
|---|---|---|
| `pending`, `left`: a frame in hand, and its pieces still to go | the head of the queue in `PacedConnection`, which one coroutine writes from (the writer's current work on `:kuilt-nw`) | `send` is called; a piece is handed over |
| `sent`: pieces given to the transport | `LinkPace` | just before the raw `Connection.send`, or `handOver`, is called. The clock runs from then. The model hands over in one step, so it cannot show the difference. |
| `reported`: the far end's last count | `LinkPace` | the reading loop reads a `Report` |
| `took`: pieces this end has counted | `LinkPace` | the reading loop joins a piece; or the app's inbox takes a frame (`AppInbox.deliver`, and `Spool.deliver` on `:kuilt-nw`) |
| `told`: the count last sent | `LinkPace` | the writer's hand-over of a `Report` returns |
| `stage`, `stageQ`: pieces read and not counted | the room in `PacedConnection`, one window in bytes; one for each link on `:kuilt-nw` | the reading loop reads the link; a piece is counted |
| `pipe`, `open`, `Cap`, `Step`: the transport | both kernels' buffers and the network | `Connection.send` suspends while the model says the pipe has no room |
| `clock`, `credit` | `LinkPace`, moved by one ticker for each link on the seam's scope, with a clock of its own (`LinkClock`) | each slice; a report; data arriving |
| `bye` | `NwLinkOrder` on `:kuilt-nw`; the `Drain` of a losing link in `MeshSeam` | a link is retired; a goodbye is written or read |
| `opened` | whether the seam has taken the link (`links` in `MeshSeam`) | the far end's `Open` is read |
| `cutBy` | the callback from the clock to the seam, then `Connection.abort` | the clock runs out |
| `mode`, `slept`, `lazy` | the far app and the operating system | not the seam's |
| `held`, `stale`, `stuck` | nothing: they only measure | |

The model's "app takes a frame" is the code's "the inbox takes a frame". The model has no inbox, so its
slow app stands for an inbox that is full and an app that frees one place at a time.

### The wire

**On a `Connection`,** after the hello, each frame has one leading byte.

| Frame | Bytes | Sent |
|---|---|---|
| `Open` | `0x11`, then the window in bytes (4 bytes, at least 65,536) and the largest frame this end takes in (4 bytes, at least 9). With other features on, their settings follow: [`link-layer.md`](link-layer.md) has the layout. | first after the hello, each way, when this end starts to read the link |
| `Data` | `0x12`, then up to 65,472 bytes of payload | a whole frame, or the last piece of one |
| `Report` | `0x13`, then the count of pieces (8 bytes) | as above. The same count may come again, as a sign that the app goes on |
| `More` | `0x14`, then 1 to 65,472 bytes of payload | a piece with more of the same frame to follow |

The pieces of one frame follow each other on a link, with nothing between them but reports.
A caller sees only whole frames: each is rebuilt before anybody sees it, and what a paced link says it sends is the largest
frame, not the largest piece. On
`:kuilt-nw`, a retired link's far end is "part-way through a frame" (`awaitDrainBound`) when a `More` has
come and its `Data` has not.

**A mesh has kuilt at both ends, and moves with `ProtocolVersion`.** Old and new builds do not mix. The
first frame of an older build is no `Hello`, and each refuses the other there,
and neither lists the other in `peers`: a join times out, as between protocols 20 and 21.

**A TCP link between two peers keeps wire version 1**. This part is built, and [`docs/tcp-wire.md`](../tcp-wire.md) now
says all of it. That page has been in releases since v0.7.4, and lets a program in any language join. It says how a later build adds
something optional: a flag bit in the Hello, on only when both Hellos carry it. So:

- The Hello has flag `0x0001`, "paced". Its bytes are otherwise the same, and still `9 + idLen` long.
- When both Hellos carry it, each end sends `Open` next, and the link is paced as above.
- When either does not, the link is as it was: each body is one message, and there is no stall
  rule. A version 1 end ignores the flag and sends none.
- Version 1's vectors did not change. The paced frames have a section of their own in that page, and
  vectors of their own.

Three places in `docs/tcp-wire.md` needed care.

- **Section 3 let a peer send data straight after its own Hello.** An end that sets the flag must not.
  It reads the far Hello first. If that has the flag, it sends `Open` and waits for the far one. If it
  has not, it sends data as before.
- **Section 2 said that a v1 sender MUST send `0000`,** and the `hello` and `handshake` vectors pin those
  bytes. They stay, and stay true of an end that asks for nothing: `Hello.encode` with no flag writes
  them, and `TcpWireVectorsTest` goes on checking exactly that. The sentence is now "a sender that asks
  for none sends `0000`". Section 7 already said that additions come as flag bits and not as a
  new version. New vectors beside the old ones cover the flagged Hello, the paced handshake, each paced
  frame, and a stream cut off between two pieces. A kuilt that asks for pacing writes the new
  Hello's bytes and not the old one's, which is what a flag is.
- **Section 5 calls an end of stream between two frames a clean close.** On a paced link, one that falls
  after a `More` and before its `Data` is a cut-off stream, as above.

The accepted page said that an older end would take `Open` for a peer id. It would not: it would refuse
it as a bad Hello. With the flag, no older end is ever sent one.

**A WebSocket link between two peers opens with the same `Hello` as TCP, and is paced by the same flag**
(#4565). Each WebSocket message is one frame of `docs/tcp-wire.md`, without the length prefix, which a
WebSocket does not need. This breaks the link on purpose for an older kuilt build and for a client that
is not kuilt: before, the link had no hello, and its bytes were whatever the app sent. There is no subprotocol.
It is built, with `ProtocolVersion` 27.

*Where the ids come from.* Each end was told the other's id, or read it in the request, before the link says anything.

| End | Its own id | The far end's id |
|---|---|---|
| client (`KtorClientLoom.weave`) | `Rendezvous.selfId`, or the loom's. It puts it in the URL as `?peer=`. | `WebSocketAdvertisement.serverPeerId`, which it was told beforehand |
| server (`KtorServerLoom`) | `Rendezvous.selfId`, or the loom's, known only when the app weaves | the URL's `?peer=`. With none, the `Hello`'s. |

The server also takes a principal from the HTTP request (`principalExtractor`) and attaches it to the
seam. It does not compare it with the id. Whoever lets peers in does that, by the seam's `remoteId`.

Before, the two ends could disagree and never know. The server weaves the next link to arrive, whatever id
its client was told, and it made up an `anon-` id for a client with no `?peer=`.

*Which id wins.* The Hello repeats what the opening request said, and may not differ from it.

- **Server.** The id is the URL's `?peer=`. A Hello that names another id is refused by name.
  Everything that looked at the request before the upgrade (the principal, a device proof, a proxy) saw
  the URL's id, so a Hello cannot claim an id that the server would have refused there. With no `?peer=`
  the Hello's id is taken. Nothing was checked against an id in that request, and whoever lets peers in
  still compares the principal with the id that won.
- **Client.** The id is the advertisement's. A Hello from the server that names another id is
  refused by name: the client reached a server that is not the one it was told of.
- **Both.** A Hello that names the end's own id is refused, as on TCP.

Two weaves that wait at once under different ids can still each be handed the other's client (#4182). Before, both links came up
under wrong ids. Now both clients refuse, and the weaves wait for the next ones.

*Who builds one, and whether it can wait for a Hello.* Only the two looms build a `WebSocketSeam`.

| Caller | Reaches it through | Can it suspend? |
|---|---|---|
| any app, the browser (wasmJs) and Apple included | `KtorClientLoom.weave` | Yes. It suspends for the dial already. |
| `KtorRoomHost` | `KtorServerLoom` | Yes, for each client in a coroutine of its own |
| `:kuilt-mdns`: `MDNSPeerLinkFactory`, `MDNSMultiAcceptHost` | both looms | Yes |

The server's own id is known only at the weave. So the two halves of the greeting come apart there:

- the connection's handler reads the client's Hello, with a time limit, before it offers the connection to a weave.
  A client that sends none never reaches a weave, and holds up nobody else's. The Close frame says why it is refused, and so does the log.
  The log tells a client that left from one that ran out of time. Until the Hello is read, the session's frame limit is the largest
  Hello, so a longer frame is refused by its header. A header sent right behind the upgrade request can be read before that, and
  then only the host's own `maxFrameSize` bounds it (#3145);
- the weave sends the server's Hello and its `Open`, and then waits for the client's `Open`, with the
  same limit. A link that fails there is let go, and the weave takes the next one.

**Nothing is queued.** A client that has said its Hello is offered to a weave, hand to hand. One that gives up, or that nobody takes within
the limit, is gone. A weave that comes later never hears of it. The limit runs from the Hello until a weave begins the greeting. So it
covers a room host that has taken the client and still asks who the room speaks as. A client that is not let in gets a Close frame, and
its socket is cut 2 s later if it does not answer. Ktor alone would wait for ever.

**One weave is one client at a time.** It holds that client for a round trip, and for the whole limit if the client greets and then goes
silent. So a server with many clients does not loop over weaves: at a round trip of 200 ms, the 10 s would let in about fifty of them.
It takes each client in one quick step and greets it in a coroutine of its own. `KtorRoomHost` does this, and so do
`KtorServerLoom.links()` and `MDNSMultiAcceptHost.seams()`, for an app that runs its own server. No client that has said its Hello waits
for another one's greeting. As many greetings run at once as there are clients connected.

`links()` takes nobody while its collector is busy with a link. Otherwise a client would be let in and then wait for ever, at an app that
handles each link where it collects them. This way it is told after 10 s that nobody took it. A second collector is not refused, and
each client goes to one of the two.

A client therefore waits for the server's Hello until the server's app weaves. Before, its `weave` returned
as soon as the socket was up, and it could hold a link that nobody read.

*A peer that sends no Hello.* It is refused by a time limit, on WebSocket and on TCP. On TCP that is built: the
greeting's own 10 s. When it passes with no Hello, `HelloAbsentException` is thrown, and with no `Open` after a
flagged one, `LinkNotOpenedException`. Before, a peer that connected to a `TcpLoom` and said
nothing held that `weave` until its caller gave up. A first frame that is not a Hello is refused by name, as bad magic.

*What stays unpaced.* No fabric in this repository calls `identified`. A link is unpaced only
when the far Hello lacks the flag: an older kuilt, or a program that asks for nothing. `identified` itself stays public and unpaced, for tests
(`connectionPair`) and for a fabric outside this repository that calls it directly, and so does `handshaking`, which offers no
feature. `docs/extending-fabrics.md` sends such a fabric through `greeted`.

**On `:kuilt-nw`,** the seam has its own frames already. `NwHello` gains the window. `Report` is frame
type `0x04`, which #4372 left free for it, with the same count. `More` is frame type `0x06`, and a data
frame carries at most 65,472 bytes. A window under 65,536 in an `NwHello` ends the link.
`NW_WIRE_VERSION` goes from 2 to 3.

**#4481 is put off.** If it ever numbers every data frame, the report should name the highest number
taken in place of a count for the link. A sender then knows which frames a dead link never delivered, at
most one window of them, and can send them again on the next link. That is the frame that `nw-send.md`
says can go missing while its peer stays in `peers`.

**It helps #4372 a little.** There, one end keeps a dead link and the duplicate-link rule prefers it. With
reports, the end that kept it finds out 10 s after its next send, where today it may not for minutes. The
rule that picks the survivor is still needed.

### What building `PacedConnection` settled

`PacedConnection` starts on a link that both ends have opened, and is given both windows. The greeting of
[`link-layer.md`](link-layer.md) swaps the Hellos and the `Open`s.

The first six are gaps that a check of the page against the code found. The tests named are in
`PacedConnectionTest`.

- **A report that cannot be sent costs nobody their place.** A far end may send all it had and close. Our
  report to it then fails, with its last frames still in the room. Only a piece of data that the transport
  refuses means a lost link (`aReportThatCannotBeSentCostsNoPeer`).
- **The clock stops waiting for reports when the far end's stream has ended,** since none can come. A slow
  app still gets every frame in the room. A send that waits for room then fails at once, and so does every
  later one. A hand-over that is out keeps its clock
  (`aFarStreamThatEndsFailsTheSendsAndKeepsItsFrames`).
- **A goodbye is an ordinary frame to the link.** It goes behind the data before it, counts in the window
  and is reported. `drainBound` limits the wait for it. The model sends it outside the window. To the
  model, one in the window is one more small frame at the end. That was reasoned and not run, so it
  is not modelled. `goodbye` and `bigGoodbye` are tests on two real `PacedConnection`s.
- **A goodbye read before our own choice is to be remembered,** so that the drain ends as "goodbye". That
  is the mesh's part, and it is not built. It is not modelled either: the model has one link.
- **A far end that breaks the rules is reported to the seam directly,** as a clock that runs out is. The
  app may have stopped collecting, and then nothing else would say so.
- **A link that reports a bad frame is cut, and not closed.** The far end is broken or lying, so there is
  nothing to wait for (`aFarEndThatBreaksTheRulesCostsItsLink`). The model has neither this nor the item
  before it: its far end only lies about its count.

**Cancelling a send.** A frame that waits for its turn, or for room in the window, is withdrawn. Once its
first piece has been offered to the transport, nobody can say whether that piece went, and the two ends'
counts would part if it were taken back. So the link's writer finishes the frame. The caller leaves at
once either way, on every transport. At most one frame for each link outlives its caller. It goes out whole
or its link is cut.

**How large a frame may be.** The far end says in its `Open` the largest frame it takes in, and no frame is larger than that
(ruled by @keddie, 2026-12-27). It is how a host says how much it is ready to hold for a stranger. Nor is one larger than
16 MiB, or than one message of this end's transport where that is more. `maxPayloadBytes` shows the smaller of the two.

**How large a piece may be.** With its tag, no larger than one message of this end's transport (`LinkTraits.sends`), nor than
the frame the far end takes in. So a transport with small messages has smaller pieces, and not smaller frames (#3144). A
browser's data channel is one. The one number in `Open` is enough for both limits, since a piece is never larger than the
frame that the far end takes in.

| Limit | What happens |
|---|---|
| `LinkTraits.sends` under one full piece and its tag | The pieces are cut smaller, and the frames are as large as before. Under 9 bytes the link is refused when it is wrapped, since a report would not fit. |
| `LinkTraits.receives`: a host's own limit on what it reads, such as Ktor's `maxFrameSize` | This end says it in `Open`. With no such limit it says 16 MiB, or what it may send where that is more. A far end that sends a larger frame has broken the rules, and is let go. |
| The same limit, under one full piece and its tag (65,473 bytes) | The far end cuts its pieces smaller, so that the host's transport refuses none. Under 9 bytes the link cannot be paced. |

**What time the clock reads.** The machine's steady clock, but never behind a wait that has ended
(`LinkClock`). A seam has a dispatcher and no time source. Under a test's virtual time the steady clock
hardly moves, so a clock that read it alone would never run out, and a report due in 100 ms would be due
for ever.

### The order to build it in

> **Changed 2026-12-27 (#4572):** [`link-layer.md`](link-layer.md) keeps this page's rule, numbers and tests. It replaces steps
> 2b to 5 below, the version byte in `Open`, and the first item under *Open*. Do not build those from this page.

Each step is one PR. Steps 1 to 2b are built, 2b with `ProtocolVersion` 23 and without a `MESH_WIRE_VERSION`: a mesh link has
the shared greeting. WebRTC came onto it next, with `ProtocolVersion` 24. 25 is the version range of a room's `Hello`. Step 3 is built, with `ProtocolVersion` 26, through `greeted`, and not as the table has it: `handshaking` offers
no feature. Step 4 is built, with 27. `aMemberThatReadsSlowlyIsKept` is one test of the mesh in `:kuilt-core`, and no case of the suite yet.

| Step | What | Wire |
|---|---|---|
| 1 | `LinkPace` in `:kuilt-core`, with tests on virtual time that follow the model's rows. A test `Connection` whose room comes back in steps, in `:kuilt-test`. | none |
| 2a | `PacedConnection` by itself, with its frames, its clock and its tests. No fabric uses it. | none |
| 2b | Every mesh link through it: `Open` after the hello, a link taken once both `Open`s are through, a mesh that takes each link as it opens, and a drain that closes on both goodbyes. The tests listed under *None of this has a model*. `aMemberThatReadsSlowlyIsKept` and its large-frame case in `MeshConformanceSuite`. The mesh's own timer on `Connection.send` goes. | `Open`, `Data`, `More`, `Report` on mesh links. `MESH_WIRE_VERSION` 2, `ProtocolVersion` 23. |
| 3 | `handshaking` paces a link when both Hellos carry the flag, and gets `helloBound`. `SeamConformanceSuite` gets the same cases. `docs/tcp-wire.md` gets the flag, the frames and their vectors. | Hello flag `0x0001`. TCP wire version stays 1. `ProtocolVersion` goes up by one. |
| 4 | `WebSocketSeam` through `greeted` (#4565): the Hello, the id rules above, the handler's time limit. The old wire test is replaced. | The Hello and the paced frames on a WebSocket link between two peers. `ProtocolVersion` goes up by one. |
| 5 | `NwSeam` on `LinkPace`: room for each link, turns between links, the clock on every hand-over, reports after a goodbye. `nw-send.md` follows. | `NwHello` window, `Report` `0x04`, `More` `0x06`. `NW_WIRE_VERSION` 3. `ProtocolVersion` goes up by one. |
| 6 | `docs/usage.md` says what a slow peer and a stopped one now see. | none |

Step 4 follows step 3. Step 5 depends on neither. Each PR that changes what a peer sends takes one step of
`ProtocolVersion`, so step 2b is 23, and steps 3, 4 and 5 each take the next one when they land. The flag
keeps a TCP link open to an older end. Whether a session then runs over it is still `ProtocolVersion`'s
to say. WebRTC and Nearby are not in this list: `link-layer.md` has their steps.

### What it does for the open issues

| Issue | Effect |
|---|---|
| #4526, `LinkSeam`, WebRTC and Nearby never end a link | `LinkSeam` is done over TCP and WebSocket, when both ends carry the flag. WebRTC is done. Nearby stays open. |
| #4509, WebSocket frames pile up | Done: at most one window waits for a peer, in a mesh and between two peers (#4565). |
| #4513, `InMemoryLoom` | No change. |
| #4540, the composite's limit in bytes | The case that held it back goes away on paced plies. A path that stalls with one frame on it is ended 10 s after that frame was sent, since the frame is never reported. So the 8 MiB limit is reached only by a sender that is truly that far ahead. One link can lead another by a queue and a window, 4 MiB and 256 KiB, before its caller waits. 8 MiB covers that. |

### The test that would have caught this

`MeshConformanceSuite.aMemberThatReadsSlowlyIsKept`, beside `aMemberThatStopsReading`, with the same
rig. One member takes a frame every twentieth of `StallRig.patience` and never stops. The sender
broadcasts 1 KiB frames as fast as the seam takes them, until a broadcast has had to wait, and then for
three times `patience` more. The slow member must still be in `peers`, and must have heard every frame it
was sent, in order. A second case floods in both directions, and neither member may be let go.
`SeamConformanceSuite` has the same cases for a seam of two: `slowReadersAreKept`, `aStoppedJoinerIsLetGo`, `aStoppedHostIsLetGo` and
`framesCrossOnceInOrderWhoeverHasAFeature`. `aMemberThatStopsReading` gains a case in
which the app has stopped collecting, and the peer must still leave `peers`.

**The large frame has a test of its own, for anyone who writes a transport** (#4562), and it is not built:
`aLargeFrameOnASlowPathKeepsEverybody`, in both suites. One member sends a frame that takes three times
`patience` to cross, while the far end sends small ones. Nobody leaves `peers`, and every frame arrives
once, whole and in order. A second case sends a large frame each way. The model says what the test must
get right:

- **The small frames the other way are the test.** A large frame alone, one way, passes under the
  accepted design too (`windowCredit bigFrame`). It is the far end, waiting for a report, that gives up
  (`bigBothWays`).
- **The path must stay above the floor.** A path that cannot carry 64 KiB in each `patience` is rightly
  let go. So the path carries at least two pieces in each `patience`, and the frame is six pieces or more.
- **"A member that stops part-way is let go" has two cases.** One that stops *reading* a large frame is
  let go within `patience` of the last report that was already on its way, not of the moment it stopped
  (`pieces bigStops`: `NoticedInBound` fails and `NoticedSoon` holds). One that stops *sending* a large
  frame is let go by this rule only if it also owes a report. With nothing owed no clock runs, and
  presence finds it. Either way no part of the frame is delivered.
- **Bad pieces belong to the type that joins them.** On a paced link a piece has no number, so one that
  is missing or repeated cannot be told from data. The cases that exist are a run that never ends, a piece
  that is too large, an empty one with more to follow, more than the window, and a report of more than
  was sent. Each costs that link and nothing else, and memory stays within one window and one frame of
  `maxFrameBytes` for the link. That is a property test on the joining type. A seam suite has no way to
  put bad bytes on a link.

**Its in-memory harness needs a link that reports room in steps,** or the test is green today for the
wrong reason: `ConnectionPair` frees room one frame at a time. A test `Connection` that holds a fixed
number of frames, and accepts again only when half have gone, is the model's pipe. On it the test is red
today, on virtual time. Over real TCP it is red today in real time, with `stallBound` set to 1 s.

## What was checked

[A TLA+ model](../superpowers/formal/read-report/README.md) has two ends, a link that reports room in
steps, and a reader that takes a frame at least every two ticks. It shows today's rule cutting that
reader, and the same rule keeping it once room is reported frame by frame. It then tries a report alone,
a report from a reader that writes, a report with a clock that stands still, a report with a window, and
the accepted design, which adds part 4.

Its frames now have sizes. With whole frames, the accepted design lets a healthy end go in the three ways
that *Why pieces* lists. With pieces it does not, in either direction, with a frozen peer and with a far
app that sends and never reads. The model also has a goodbye that closes one direction, and a transport
that refuses a report or a goodbye. The README has every row and its verdict.

It has a far end that says late, or never, that its end is open, and a link that closes on the first
goodbye it reads.

And it has an app that takes the frames of other peers first. Then a healthy end is let go if a report can only name a higher count, and
kept if the same count again is a sign (#4903).

Not modelled: more than one link, so the turns between links, `buildMesh`'s order, and two links to one
peer; pieces of different sizes, so the slowest pace and the smallest window; the hello; and the
agreement on a TCP link.

Read in the code for this revision, and not run: that a Hello's flags are ignored by a version 1 end;
that a mesh lets a link in after its hello, waits for that hello
with no limit of its own, and decides on `buildMesh`'s links in turn; that `endDrain` closes on the far
goodbye; that `:kuilt-nw` left frame type `0x04` free.

Run for the WebSocket link between two peers: the suite over loopback, from the OkHttp and the CIO client to a Netty server, with
pacing at both ends and at each end alone. Not run: the browser's client and Apple's.

Read for the second link to one peer, and not run: `addLink`, `admitOrReject`, `startDrain`, the read
loop's goodbye arm, and the accept pump's limit. The order argument under *The two ends take the new link
at different moments* is from that reading. It has no model and no test yet.

Steps 1 and 2a are Kotlin, with tests on virtual time and on real threads. A two-peer seam has run on them
over links in memory and, in headless Chrome, between two real WebRTC peer connections on one machine. Every mesh over TCP
and WebSocket runs on them too. No real network has been tried.

## Settled — don't reopen

Ruled by @keddie on 2026-12-26, when the design was accepted:

- **A report and a window,** not a report alone.
- **A frame counts when the seam passes it to the app's inbox.**
- **Arriving data counts, up to a window.** So a far app that sends and never reads stays for up to 50 s.
- **The numbers:** a window of 256 KiB with no limit in frames, a report each quarter window or 100 ms, and
  `stallBound` still 10 s. They are starting values.
- **WebRTC and Nearby are not in the first build.** They stay on #4526.
- **A wire change of its own,** after #4372.

Ruled by @keddie later the same day, after the check against the code. The rulings are on #4546.

- **Pieces of at most 64 KiB.** A piece before the last counts when it is joined. The last piece, and a
  frame that is one piece, still count at the inbox.
- **TCP between two peers is paced only when both Hellos carry the flag.** Its wire version stays 1.
- **WebSocket between two peers is in this build,** as its own step straight after TCP's (#4565). It
  opens with the same `Hello` and is paced by the same flag. It breaks older kuilt builds and clients that
  are not kuilt, on purpose. This replaced a ruling of the same day that left the link alone.
- **A joiner's `join` returns when the host has let it in,** and not at the hello as before. For somebody
  using an app, joining shows as "connecting" until the host has decided, and a refusal shows as a failed
  join, not as being dropped a moment later. The host has 10 s to decide, as today: the accept pump's
  limit.

Changed after those rulings, with no choice to make. These came from a review of the page against the
code.

- **A link is used once both `Open`s are through,** and not from its hello. That holds for
  a second link to a listed peer, and a mesh built from several links takes each as it opens.
- **A window is at least 64 KiB, and a full piece carries 65,472 bytes.**
- **A replaced link** has reports after a goodbye, and closes on both goodbyes, in a mesh too. From step 5 of #4572 on, what we sent there has to be reported as well.
- **Time is bought by the byte.** Part 4 as first worded kept less than it said.
- **On `:kuilt-nw`:** the clock on every hand-over, room for each link and turns between links.
- **The clock tells the seam directly.**
- **Invariant 5** says which links, and invariant 6 is new.

Rejected:

- **A report with no window.** Two ends that flood each other cut each other.
- **A report and a window, and only a report restarts the clock.** On a slow network a report waits behind
  its own end's window, and a healthy peer is cut.
- **A small window in place of part 4.** It works, at 64 KiB, and costs speed on every path with a delay.
- **A window that follows the measured pace.** It is wrong at the moment a network slows down, which is
  the moment that matters, and it needs an estimator.
- **Any data that arrives restarts the clock, with no limit.** A far app that sends and never reads stays
  for ever.
- **A report, and a clock that stands still while the sender's own reader is busy.** Nobody is cut
  wrongly. But a far app that sends and no longer reads is never let go while it sends faster than this
  end reads, and a stopped peer holds a sender for as long as this end takes to read what the peer had
  sent it.
- **The reader writes its own report.** Two full links wait for each other.
- **A clock that runs only while a sender waits.** A frozen peer with one frame unreported is never let
  go, so a composite waits for that frame until its own limit.
- **Counting a frame when the app collects it.** It is the same once the inbox is full.
- **The sender asks for a report.** A sender that needs one is the sender whose link is full.
- **Small, fixed socket buffers** (option 2 of #4546). Slower on a fast path with a long delay, and no
  help on `:kuilt-nw`.
- **A longer limit** (option 3). Still wrong for a slow enough reader.
- **A timer in the composite.** The ply knows its link, and the composite would guess. No reason was
  found to reopen that.
- **A copy of the rule in each fabric.** Two already differ.
- **A large frame sent whole, with its size said first.** It keeps the allowance, so a peer that freezes
  during a large frame holds everybody for all of it, and a slow network still fails a large frame.
- **TCP wire version 2.** It would turn away every program written against `docs/tcp-wire.md`.
- **Keeping `join` as it is.** A peer would be listed before it had opened, and that wait would need a
  clock of its own.
- **Leaving the two-peer WebSocket link unpaced,** and **a WebSocket subprotocol** to keep older clients
  working. No such client is known.
- **`ChunkCodec` lifted into `:kuilt-core`.** See *Why a code and not a header*.

## Open

- **Counting bytes as they arrive on `:kuilt-nw`.** It can, since it sees them. With pieces it has no
  need to. It would make the time that arriving data buys a little finer there.
- **The size of a piece.** With pieces of 64 KiB, a link on which both ends send needs about 13 KB a second. Pieces of 32 KiB would
  halve that. The wire allows them, since it names only the largest. What they cost in speed is not measured. That is #4879.
