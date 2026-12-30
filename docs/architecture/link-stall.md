# A slow reader and a stopped one: what shows that a link still moves

A room of phones keeps talking while one of them falls behind. An old phone on a poor connection takes
each message a little late, but it takes every one. It should stay in the room. A phone whose app has
frozen takes nothing, and the others should carry on without it after a few seconds. This page says how
a link tells the two apart (#4546).

> **Status: accepted 2026-12-26, and built for 0.8** on every link that kuilt itself makes: TCP, WebSocket, WebRTC, `:kuilt-nw` and
> Nearby. A link between two peers runs without it only if the far end does not offer it. *Future* holds what is left.

## What a person sees

Somebody sends a lot at once: a long history, a photo, a burst of moves. One friend's phone is slow to
take it all in. That friend stays in the room, and gets everything a little later. If the phone has frozen, the friend leaves the room
after about ten seconds, and nobody else waits longer than that.

Before 0.8 the slow phone was dropped too, and had to join again. Measured on one Mac over loopback, with 1 KiB frames and a reader that never paused for more than 0.2 s:
`:kuilt-nw` cut the reader in 10 runs of 10, and `peerMesh` over TCP in 9 of 10. The numbers are on #4546. No real network was measured.

## Invariants

1. **A peer whose end keeps taking frames is never let go for being slow.** Enforcer: `SeamConformanceSuite.slowReadersAreKept` between two peers,
   `MeshLinkGreetingTest.aMemberThatReadsSlowlyIsKept` in a mesh, and the model. The limit is under *The slowest pace that is kept*.
2. **A peer that has stopped is let go within `stallBound` of the first frame it does not take.** Enforcer:
   `MeshConformanceSuite.aMemberThatStopsReading`, `SeamConformanceSuite.aStoppedJoinerIsLetGo` and `aStoppedHostIsLetGo`, and the model. One exception: on a link that is told about its path,
   the clock stands while the path is out, and one outage ends the link after its own limit, 30 s.
3. **Nobody else waits longer than that for it.** Enforcer: `MeshConformanceSuite.aMemberThatStopsReading`.
4. **The loop that reads a link never waits for the app.** So a report is never stuck behind data that
   nobody takes. Enforcer: a type, `PacedConnection`, which owns the loop.
5. **Every link of a mesh is paced. A link between two peers is paced when both Hellos carry the flag.** Enforcer: a type. Both take a `FormedLink`,
   which only the shared greeting makes. A mesh refuses a far end that lacks the flag.
6. **A frame of any size is cut into pieces before it is sent, and a report can go between two of them.**
   So no link is judged by how long one frame takes. Enforcer: `PacedConnection`, which owns the
   only writer, and `PacedConnectionTest.aReportGoesBetweenTwoPiecesOfALargeFrame`. No conformance suite has a case for it yet (#4562).

## Current design

**On a paced link, what the far end reports decides.** A sender cannot judge by its own buffer. A send returns when the sender's own transport has room. The far end frees
room as its app reads, but it tells the sender in large steps, not frame by frame. Until the next step the
sender sees a full buffer, whatever the reader does. With a plain socket whose reader took 100 KiB a
second, one send of 1 KiB waited 11.0 s and then went through. The slower the reader and the larger the
buffers, the longer that wait. This was seen on TCP.

**A link that is not paced has no rule.** Such a link comes from a far end that does not offer it, or from `identified`, which is for tests and for
fabrics outside this repository. There a stopped peer holds up a send, or over WebSocket its frames pile up in memory (#4526).

### The far end says what it has taken

**The idea.** Each end counts what it has taken from a link, and tells the other end the count now and
then. A sender then knows two things that its buffer never told it: that the far end is alive, and how far
behind it is.

**The rule has five parts.**

1. **A report.** An end counts each piece of data once it has passed it on. A report carries that count,
   for the link's whole life. It is sent when something new has been counted: at once when a quarter of
   the window is unreported, when nothing more waits for the app, or when the last report is 100 ms old.
   Otherwise it goes 100 ms after the first unreported piece. A writer with data in
   hand sends an owed report before its next piece, and a piece between two reports. An idle link sends none.
2. **A window.** A sender keeps at most a *window* unreported on one link: 256 KiB, where each piece
   counts for its payload and 64 bytes. There is no separate limit in frames. A sender with a full window
   waits. Each end names its own window when the link opens, and keeps that much room for the link.
3. **A clock.** While anything is unreported, a clock runs. Each report that names a higher count starts
   it again, and so does one that names the same count again (#4903). When it reaches `stallBound`, 10 s, the
   link is let go: cut first, then the peer leaves `peers`.
4. **Data that arrives counts too, up to a window.** What arrives from the far end buys time on the
   clock: 64 KiB buys one `stallBound`, and less buys its share. A piece
   counts here as it does in the window, with its 64 bytes. The clock is never set back past zero.
   Once a window's worth has arrived and no report with it, only a report does.
5. **Pieces.** A frame goes over the link in pieces. A full piece carries 65,472 bytes, so with
   its 64 bytes it counts for exactly 64 KiB, and a window of 256 KiB holds four. A frame of that size or
   less is one piece. Reports go between pieces, in both directions.

**Why pieces.** Say a frame went whole, and its clock had more time for a large one: a
second for each 32 KiB over 64 KiB. That fails in three ways, and the model shows each.

- *The far end has no such allowance.* Bob sends Ann a 1 MiB photo over a poor connection, 16 KiB a
  second. Ann sends Bob one small message. Bob takes it at once, but his writer is busy with the photo for
  64 s, and his report waits behind it. Nothing of the photo "arrives" at Ann until all of it has. Ann lets
  a healthy Bob go after 10 s (`windowCredit bigBothWays`).
- *The allowance is a guess at the network.* It is right at 32 KiB a second. On a slower link the sender
  itself gives up on a frame that is moving (`windowCredit bigSlow`).
- *The allowance is paid when the peer is dead.* A sender waits the whole allowance for a peer that froze:
  over eight minutes for a frame of 16 MiB (`windowCredit bigStops`).

With pieces, a report comes back for each one, and each piece that arrives buys time. A frame of any size
is then judged like any other traffic: 64 KiB in each bound (`pieces bigFrame`, `bigBoth`, `bigBothWays`, `bigSlow`, `bigStops`).

The pieces have to be on the wire. A `Connection` gives whole frames only, so a receiver sees nothing of one that is under way, and
no report could pass it: `framed()` in `:kuilt-stream` and `NwFramer` wait for the whole body, and Ktor and the browser give whole messages.

**Why 65,472 and not 65,536.** Each piece counts for its payload and 64 bytes, so a piece of 64 KiB
would count for 65,600, and a window of 256 KiB would hold three of them, not four. The figures on this
page come from four: a report each quarter window, 256 KiB for each round trip, and the 50 s. So the
piece gives up 64 bytes and the ruled window stays. Where the page says "64 KiB" of a piece, it means
what a full piece counts for.

**The smallest window is one full piece, 64 KiB.** With less, a full piece would never fit, nothing would
be unreported, and no clock would run: a wait with no end, chosen by the far end. So:

- an `Open` that names a window under 65,536 ends the link, as a bad hello does;
- our own setting cannot be made that small. The window is a type whose constructor refuses it.

A sender does not cut pieces smaller to fit a small window. That would be a second rule for the same case.

**Why a code and not a header.** A paced link has one writer and keeps order. So a piece needs no id, no index and no count, only "more
follows" or "this ends it". The receiver holds one frame being rebuilt, and nothing in a piece says how
large that frame will be. There is no field for a peer to lie in. Nearby's own pieces had such a header before, 8 bytes, and it was
where #1819 came from: a later piece named another count than the first, and 16 bytes from a peer left the seam deaf for good. The limits that remain are checked as
each piece is joined:

- the frame so far, with this piece, is within `maxFrameBytes`, or the link ends;
- a piece carries at most 65,472 bytes, and one with more to follow is not empty, or the link ends;
- a link that ends after a piece with more to follow, and before the piece that ends the frame, has
  failed. It is a cut-off stream and not a clean close, though it ends between two frames of the link
  below. `framed()` cannot know that, so the joining type says it;
- a bad piece ends the link with a reason. It never throws into the reading loop, which is how #1819
  made a seam deaf.

**One type does the joining,** `PieceJoiner`, with no IO. A sender cuts to 65,472 bytes, or to what the link below carries if
that is less, such as the 32 KiB of Nearby.

**Where a piece is counted:**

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
- one frame being rebuilt, which `maxFrameBytes` limits. A link that is not paced holds that much too while it reads a
  frame.

The reading loop joins no piece of the next frame while a whole frame waits for the inbox. So there is
never a second frame being rebuilt. A far end that sends pieces past `maxFrameBytes` with no end is cut.

**The app's inbox and each peer's [hold](nw-send.md#what-had-arrived-on-an-older-link-comes-first)** have a limit in bytes too. With the defaults each takes
256 frames or 4 MiB, whichever comes first. All links of a mesh share one inbox. A link of two has the inbox only. One larger frame goes in when nothing else is there.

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

**Why a window as well as a report.** A report travels on the same link as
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

**The slowest pace that is kept.** Two people on a poor connection send each other photos at the same time. They need a network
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

*Why time is bought by the byte.* It would be simpler if each 64 KiB that arrives started the clock again. Counted in whole
frames, that keeps less than it says. With frames just under 64 KiB, almost 128 KiB can arrive between
two restarts, so data that keeps arriving would have to come at up to 13 KB a second. Buying time by the byte makes that 6.5 KB a second for
frames of any size. The model's pieces are all one size, so it shows the shape and not this number.

**One frame in 9.8 s is for the whole seam.** Suppose five peers flood one phone whose inbox is full. Each frame the app takes frees one place, and the
links take turns for it. So each link sees a higher count for every fifth frame only. In between, each of the five hears that the app goes on. A test
has twenty that flood an app which takes one frame in 8 s, and all twenty are kept. At one frame in 9.9 s peers are let go.

**A frame may be 16 MiB, on WebRTC too.** An app whose inbox is full still has to free a place in 10 s, so an app that
needs longer than that for one large frame is let go. Chunks of 64 KiB avoid it.

**What counts as read.** A frame counts when the seam has taken it off the link and put it in the inbox
that the app collects from. It does not wait for the app to collect it. A frame that the seam is holding
back to keep order, as a mesh does while a link is replaced, counts when the hold takes it. A full hold
takes none: [`nw-send.md`](nw-send.md#what-had-arrived-on-an-older-link-comes-first) has the rule.

| The far app | What happens |
|---|---|
| reads slowly but steadily | Reports keep coming. It is kept, at any pace down to one frame in 9.8 s. |
| pauses, with room in its inbox | Frames go into the inbox and are reported. Nothing happens. |
| pauses for good, and the inbox fills (256 frames or 4 MiB by default) | The next frame is not reported. 10 s later the peer is let go. It takes 13.3 s at most if frames were waiting as the app stopped. |
| is frozen with its whole process | The same, from the first piece it does not take. |

So an app that pauses for more than 10 s on a healthy device is kept for as long as its inbox has room.
After that it is let go. The measure is the inbox, which the app chose,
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
no byte, so `ProtocolVersion` stays. A mesh sends it, and so does a link that `greeted` wove (#4897).

**The reader never writes.** The loop that reads a link notes that a report is owed. The link's one
writer sends it, ahead of any data that is waiting, and between two pieces of a frame. If the reader
wrote the report itself, two ends with full windows would each wait for the other to read: the model's
`inline` rule.

**Why a report must not hang on a timer** (#4978). A timer says when a wait is over, and not when the app's code goes on. On a phone
whose app computes on every core, the code behind a 100 ms wait went on 10.7 s later. The last frames of a burst
had all arrived, their report was that late, and a healthy link was cut. So a report goes out while the piece that calls for it is being counted.
Of what is counted, the timer is left with one case: a piece counted soon after the last report, while more waits for the app. If the app goes on, a
piece it takes later calls for the report. If it does not, the far end is right to let it go.

One sign still goes by a timer: the last report once more, while a frame waits behind those of other peers (#4903). It is sent every few
seconds. On Apple it is in time with `Dispatchers.Default`, and with a dispatcher of the app's own it may come too late (*Where a wait
ends in time*).

A report can now be due after every piece. So a piece of this end's own data has its turn after each report. Otherwise that data would wait for as
long as the far end sends.

**What a report costs.**

| Link | Cost |
|---|---|
| idle | Nothing. No report, no timer, no keep-alive. |
| slow traffic | One report of 9 bytes for each frame, when the app takes each before the next one arrives. |
| fast traffic | One report for each quarter window, 64 KiB, and one each time the app has caught up. |
| both, as measured | Over TCP on one Mac, 60 frames a second of 100 bytes had one report each, where a timer alone made it one for five. A flood of such frames had about three reports for four frames, and took a seventh longer. With frames of 60 KB the speed was the same. |
| a large frame | One byte more for each piece, so 256 bytes for a frame of 16 MiB. One report for each piece, when the app keeps up. Over Nearby a piece is less than 32 KiB. |
| a phone's radio | A report follows data at once, or by 100 ms, while the radio is still awake for that data. Nothing wakes it. |
| speed | At most one window for each round trip of a report. At 100 ms that is 256 KiB each time, about 2.5 MiB a second, for frames of any size. On a local network it is no limit. |
| memory | One window for each link at the receiver, and the frame being rebuilt. |

**The clock.**

- It starts when a link goes from nothing unreported to something. A piece sent just now has its full
  10 s, however long the link was idle before.
- It also runs while the transport has not taken what it was given: a report,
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
  goes on from where it was, as in `nw-send.md`, so a path that comes and goes cannot keep a dead link. It does so on every
  link whose `LinkTraits.path` is watched. On WebRTC ICE says it: `disconnected` stops the clock, `connected` starts it again.
- **A path that stays out ends the link after 30 s,** whether or not anything is on its way. A second outage has its own
  30 s. That is how long WebRTC goes on sending to a far end that does not answer (RFC 7675). `:kuilt-nw` gives 10 s,
  its `wovenPathGrace`, as `MeshLimits.pathBound`. A transport that knows that the path is gone
  for good says so sooner, through `LossSignalled`. WebRTC does for `failed` and `closed`.
- **When it runs out, it tells the seam directly.** If the app has stopped collecting, the loop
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
starting value for traffic made of messages. An app that moves large files over a long path would want more, and nothing public sets it:
`LinkSettings.window` is internal.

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
the window. At the end of a link it gives the frames already taken first, and then the failure. `Paced` puts it on a link, once both ends have agreed.

| Fabric | How it gets the rule | What is its own |
|---|---|---|
| a mesh over TCP or WebSocket | the shared mesh | Over WebSocket at most one window waits in Ktor's queue. A stopped peer goes in 10 s, with or without a ping. |
| `:kuilt-nw`, `:kuilt-nearby` | the shared mesh | The radio of Nearby never holds a reader back, so its payloads go straight into the window. |
| TCP or WebSocket between two peers | `greeted`, when both Hellos ask | With a TCP end that does not ask, the link has no rule. |
| `:kuilt-webrtc` | `greeted` | The browser itself never holds a send back, so only the reports show a stopped reader. |
| `InMemoryLoom` | not at all | It has no link, and a member that stops reading holds up a broadcast (#4513). |
| `CompositeSeam` | nothing to do | Its plies end their own links, so it has no timer. |

**What the transports already give, and why it is not enough.** TCP acknowledges bytes that reached the
far kernel, not bytes that anything read. A WebSocket ping shows that the far library reads, when the
app has turned pings on, and after 30 s by default. Network.framework reports that its own stack took
the bytes. A WebRTC data channel reports its own queue. None of them says that the far app is taking
frames.

### How a link opens

**A link is paced from its `Open`, and it is used once both `Open`s are through.** The Hello goes in the clear. Then, on every link:

1. **An end sends `Open` when it has let the link in and reads it.** Reading means the link's own loop,
   into the link's own room. It does not wait for anything else: not for the far `Open`, and not for a
   choice between two links.
2. **An end takes a link into the seam only once it has read the far end's `Open`.** Until then the link
   is not listed, is not sent to, and does not take part when two links join the same two peers.
3. **Waiting for the far `Open` belongs to forming the link,** before the seam owns it. The caller who
   is forming the link bounds the wait and closes the link if it gives up: the accept pump's
   `handshakeTimeout`, or whoever called `peerMesh`.

So nothing is ever sent to, or waits on, a link whose far end has not opened.

- **A peer that says hello and then freezes is never in `peers`,** and holds up nobody. If the peer were listed at its hello, and a send
  waited for the `Open` with no clock, a peer that froze
  in between would hold every broadcast for ever (`piecesOpenWaits openNever`).
- **A second link to a peer that is already listed changes nothing until it has opened.** A second
  link that wins the choice replaces the first at once, under the lock, and every broadcast goes to it
  from then on. If it did that before its far `Open`, a far end that froze there would hold every
  broadcast for ever, with the peer still listed through the old link and nothing to take it out. With
  step 2 the old link stays the live one until the new one has both `Open`s. A link that loses the choice
  has both as well, so its goodbye can always be sent.
- **The choice between two links does not wait for anything either.** `LinkRank` makes it from what both ends said, so both work it out alike.

**The two ends take the new link at different moments,** each when it reads the other's `Open`.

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
  fails. Both then join again.

**A mesh built from several links takes each one as it opens.** `buildMesh` builds the seam first, with no
links, greets them all at once, and takes each link by the steps above. `peerMesh` returns when every link has been taken or has
failed. If it waited for every far `Open` before reading any link, one far end that was slow to open
would cost another its place: that other would have listed this end, sent to it, and had nothing counted.

**No cycle can form.** An end's `Open` on a link depends on three things: the far hello on that link,
this end's hellos on the links it was built from, and its own decisions. It never depends on a far
`Open`. Every end sends its hello before it reads anything. So a set of callers that could wait on each other for `Open`s would wait on each other for
hellos too. One shape can: a mesh whose accepts wait for its own dials to finish. No caller in this repository does that.

**A host that takes long to decide.** Through a hub, the accept pump gives a host's whole `addLink`,
`LinkAdmission.admit` included, `handshakeTimeout`: 10 s by default. After that it closes the link. The joiner's `join` returns
when the host has let it in, and waits outside until then.

**Why no clock on the wait for `Open`.** It would also end the wait (`piecesOpenClock openNever`).
But it would be a second limit beside `handshakeTimeout`, and it would run only when a send is waiting, so it
would need the peer listed before it had opened. The model shows what that costs when the two limits
differ: a far end that is alive and slow to open is cut (`piecesOpenClock openLate`). With the steps above
there is one limit (`pieces openLate`).

**Two links to one peer have no model of their own.** The model here has one link. `MeshLinkGreetingTest` has these on virtual time:

| Case | Test |
|---|---|
| a second link that wins the choice and never opens | `aSecondLinkThatNeverOpensLeavesTheFirstAlone` |
| frames right behind the `Open` | `whatComesRightBehindTheOpenIsDeliveredInOrder` |
| a caller cancelled while it waits for the far `Open` | `aCallerWhoGivesUpWhileALinkOpensCutsThatLinkOnly` |
| a link that dies between the two `Open`s | `aLinkThatDiesBetweenTheTwoOpensLeavesTheFirstAlone` |
| a goodbye read before our own choice | `aGoodbyeThatComesBeforeOurOwnChoiceEndsNothing` |
| a mesh built from three links, one of which opens late | `aFarEndThatIsAsleepDoesNotCostUsTheOthers` |

### How a link that was replaced ends

When two links join the same two
peers, one is kept and the other is drained: each end writes what it had begun, then a goodbye, and the
link closes. Pacing asks for two things there.

- **Reports follow a goodbye.** The far end may be
  part-way through a frame, and it needs reports to finish. Without them it waits for a window that never
  opens, and lets a healthy link go (`piecesByeEnds goodbye`, `bigGoodbye`). So a goodbye means "no more
  data from this end", and after it an end still reads, counts and reports until the link closes.
- **A link closes when both goodbyes are through and our last frames are reported, not on the first goodbye read.** With a window our
  last frames may still be waiting for the transport, with our goodbye behind them, so a close on the far goodbye would
  lose whole frames (`piecesCloseOnBye goodbye`). [`nw-send.md`](nw-send.md) has the limits on how long that may take.

### What else a paced link does

`PacedConnection` starts on a link that both ends have opened, and is given both windows. The greeting of
[`link-layer.md`](link-layer.md) swaps the Hellos and the `Open`s. The tests named are in
`PacedConnectionTest`.

- **A report that cannot be sent costs nobody their place.** A far end may send all it had and close. Our
  report to it then fails, with its last frames still in the room. Only a piece of data that the transport
  refuses means a lost link (`aReportThatCannotBeSentCostsNoPeer`).
- **The clock stops waiting for reports when the far end's stream has ended,** since none can come. A slow
  app still gets every frame in the room. A send that waits for room then fails at once, and so does every
  later one. A hand-over that is out keeps its clock
  (`aFarStreamThatEndsFailsTheSendsAndKeepsItsFrames`).
- **A goodbye is an ordinary frame to the link.** It goes behind the data before it, counts in the window
  and is reported. `drainBound` limits the wait for it. The model sends it outside the window. `goodbye` and `bigGoodbye` are tests on two real `PacedConnection`s.
- **A far end that breaks the rules is reported to the seam directly,** as a clock that runs out is. The
  app may have stopped collecting, and then nothing else would say so.
- **A link that reports a bad frame is cut, and not closed.** The far end is broken or lying, so there is
  nothing to wait for (`aFarEndThatBreaksTheRulesCostsItsLink`).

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

**Where a wait ends in time.** An app may compute on every core. On Apple, with `Dispatchers.Default`, a coroutine that has
waited then gets no turn until the app is done. libdispatch gives its default queue only as many threads as there are cores, and
the wake-up has a lower priority than work that the app started from its main thread. Then a clock does not run out, a heartbeat does
not go out, and what the far end has reported is not read (#4978).

So on Apple a link does not wait there. Its reading loop, writer and clock run on a serial dispatch queue of their own
(`keepingTime` in `:kuilt-core`), which gets a thread even when every core is taken. The reading loop has to be there with the
clock. If only the clock kept time, a busy device would let go a peer whose reports it had not read. The bytes that `:kuilt-nw`
takes from its sockets come in on such a queue too, for the same reason. So does the word that a connection has closed, 100 ms behind
its last bytes. If that is late, the clock ends the link instead, once its path has been out for `pathBound`, and a peer that has come
back waits as long until the app reads it. Both timers that tell a far end that the app goes on run
there as well: `AppProgress.giveSigns` and `PeerArrivals.awaitRoom`.

A room's pings, the Raft leader's heartbeats and those of `LeasedPresence` only wait there, and go on where they always ran. A loop
that ran there as a whole would fill the Raft engine's queue with ticks while the engine gets no turn, and then send them all at once.

The rule for work that waits:

- **No report that keeps a peer waits on a timer alone.**
- **Other timed work assumes that a wait ends within a tenth of `stallBound`.** On Apple, with `Dispatchers.Default`, kuilt ensures
  this for what the two paragraphs above name, and for nothing else. Election timeouts, `Quilter`'s resends and redials may be late
  there. With your own dispatcher, check that `delay(100)` on it resumes within 1.1 s under your heaviest load.

A view of the default dispatcher, such as `Dispatchers.Default.limitedParallelism(n)`, counts as your own and gets no help. So no
loom that runs on Apple makes one.

**Only an app that suspends or yields now and then is covered in full.** If its work never does, nothing on its dispatcher goes on:

- The far end's reports are still read. So this end keeps a peer that reports.
- What comes in is counted only once a reader on the app's dispatcher has taken it. So a far end that sends gets no report, and lets
  this end go after its `stallBound`.
- Pings and heartbeats do not go out.

**One link's work shares one thread.** A `Connection` that an app wrote is called there too. If its `send` blocks the thread, which it
must not, the clock that would cut the link stops with it, and a stopped peer is never let go.

Measured on a Mac with 36 cores, with twice as many coroutines computing: `delay(100)` on `Dispatchers.Default` mostly did not end
in 2 s, and on such a queue it ended after 102 to 116 ms. A leader that sends a heartbeat every 50 ms left at most 59 ms between two,
in 3 runs of 2 s, and a follower stands for election after 150 ms at the earliest. The queue has timers of its own for that. With
those of the coroutines library, whose one timer thread has to wait for a core too, the longest gap was 117 to 155 ms. Other work ran
on the Mac meanwhile. The `*AppLoadTest` classes hold this. They take the whole machine, so only `apple-nightly` runs them.

**Two waits have strict timers.** Apple's systems hold a timer back to wake the processor once for several, even when nothing computes. A strict
timer is exempt. kuilt asks for one where a tenth of a second counts:

- *The Raft leader's wait between two heartbeats* (`RaftEngine`). A follower may stand for election 100 ms after one is due.
- *This clock.* It counts a late slice as one, so a stopped peer is kept longer by as much as the slices are late.

| Longest of 4 rounds, on a virtual Mac with 3 cores | Ordinary timers | Strict ones |
|---|---|---|
| gap between two Raft heartbeats, 50 ms apart | 209 ms | 61 ms |
| a stopped peer is let go, with a `stallBound` of 1 s | 2.20 s | 1.03 s |

**That costs some battery,** since the system cannot group these wake-ups with others. The clock runs only while the far end owes something or the
path is gone, and then wakes ten times in each `stallBound`. On an idle link it has no timer at all, and a ping that is reported within a slice
stops it before it fires. A Raft leader wakes 20 times a second with the default interval, idle or not. A longer `heartbeatInterval` wakes it less often.

Pings, presence, reports and the signs that the app goes on have ordinary timers. With the default settings they have seconds to spare.

### From model to code

[The model](../superpowers/formal/read-report/README.md) gives each end these values and events. This is where the code has each.

| In the model | In the code | When it changes |
|---|---|---|
| `pending`, `left`: a frame in hand, and its pieces still to go | the head of the queue in `PacedConnection`, which one coroutine writes from | `send` is called; a piece is handed over |
| `sent`: pieces given to the transport | `LinkPace` | just before the raw `Connection.send` is called. The clock runs from then. The model hands over in one step. |
| `reported`: the far end's last count | `LinkPace` | the reading loop reads a `Report` |
| `took`: pieces this end has counted | `LinkPace` | the reading loop joins a piece; or the app's inbox takes a frame (`AppInbox.deliver`) |
| `told`: the count last sent | `LinkPace` | the writer's hand-over of a `Report` returns |
| `stage`, `stageQ`: pieces read and not counted | the room in `PacedConnection`, one window in bytes | the reading loop reads the link; a piece is counted |
| `pipe`, `open`, `Cap`, `Step`: the transport | both kernels' buffers and the network | `Connection.send` suspends while the model says the pipe has no room |
| `clock`, `credit` | `LinkPace`, moved by one ticker for each link on the seam's scope, with a clock of its own (`LinkClock`) | each slice; a report; data arriving |
| `bye` | the `Drain` of a losing link in `MeshSeam` | a link is retired; a goodbye is written or read |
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
frame, not the largest piece.

**A mesh has kuilt at both ends, and moves with `ProtocolVersion`.** An end from before pacing says no `Hello` that a mesh takes. Each refuses the other there,
and neither lists the other in `peers`.

**A TCP link between two peers keeps wire version 1.** [`docs/tcp-wire.md`](../tcp-wire.md)
says all of it. That page has been in releases since v0.7.4, and lets a program in any language join. It says how a later build adds
something optional: a flag bit in the Hello, on only when both Hellos carry it. So:

- The Hello has flag `0x0001`, "paced". Its bytes are otherwise the same, and still `9 + idLen` long.
- When both Hellos carry it, each end sends `Open` next, and the link is paced as above.
- When either does not, each body is one message, and there is no stall
  rule.
- An end that sets the flag sends no data straight after its own Hello. It reads the far Hello first, since that decides whether `Open` comes next.
- The bytes of a link without the flag are the ones of v0.7.4, and `TcpWireVectorsTest` has both kinds.

**A WebSocket link between two peers opens with the same `Hello` as TCP, and is paced by the same flag**
(#4565). Each WebSocket message is one frame of `docs/tcp-wire.md`, without the length prefix, which a
WebSocket does not need. A kuilt from before 0.8 and a client that is not kuilt cannot open this link. There is no subprotocol.

*Where the ids come from.* Each end was told the other's id, or read it in the request, before the link says anything.

| End | Its own id | The far end's id |
|---|---|---|
| client (`KtorClientLoom.weave`) | `Rendezvous.selfId`, or the loom's. It puts it in the URL as `?peer=`. | `WebSocketAdvertisement.serverPeerId`, which it was told beforehand |
| server (`KtorServerLoom`) | `Rendezvous.selfId`, or the loom's, known only when the app weaves | the URL's `?peer=`. With none, the `Hello`'s. |

The server also takes a principal from the HTTP request (`principalExtractor`) and attaches it to the
seam. It does not compare it with the id. Whoever lets peers in does that, by the seam's `remoteId`.

*Which id wins.* The Hello repeats what the opening request said, and may not differ from it.

- **Server.** The id is the URL's `?peer=`. A Hello that names another id is refused by name.
  Everything that looked at the request before the upgrade (the principal, a device proof, a proxy) saw
  the URL's id, so a Hello cannot claim an id that the server would have refused there. With no `?peer=`
  the Hello's id is taken. Nothing was checked against an id in that request, and whoever lets peers in
  still compares the principal with the id that won.
- **Client.** The id is the advertisement's. A Hello from the server that names another id is
  refused by name: the client reached a server that is not the one it was told of.
- **Both.** A Hello that names the end's own id is refused, as on TCP.

Two weaves that wait at once under different ids can still each be handed the other's client (#4182). Then both clients
refuse, and the weaves wait for the next ones.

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

A client therefore waits for the server's Hello until the server's app weaves.

*A peer that sends no Hello.* It is refused by a time limit, on WebSocket and on TCP: the
greeting's own 10 s. When it passes with no Hello, `HelloAbsentException` is thrown, and with no `Open` after a
flagged one, `LinkNotOpenedException`. A first frame that is not a Hello is refused by name, as bad magic.

*What stays unpaced.* No fabric in this repository calls `identified`. A link is unpaced only
when the far Hello lacks the flag: a program that asks for nothing. `identified` itself stays public and unpaced, for tests
(`connectionPair`) and for a fabric outside this repository that calls it directly, and so does `handshaking`, which offers no
feature. `docs/extending-fabrics.md` sends such a fabric through `greeted`.

### The tests that hold it

- **`MeshConformanceSuite` and `SeamConformanceSuite` ask every fabric.** `aMemberThatStopsReading` is the mesh's case. A seam of two has `slowReadersAreKept`, `aStoppedJoinerIsLetGo`,
  `aStoppedHostIsLetGo` and `framesCrossOnceInOrderWhoeverHasAFeature`. In `slowReadersAreKept` both ends send as fast as the seam takes it, while both apps read slowly.
- **`MeshLinkGreetingTest.aMemberThatReadsSlowlyIsKept`** is the slow reader in a mesh, on virtual time. The suite has no such case.
- **`LinkPaceTest` and `LinkPaceRowsTest` have the counts and the clock.** The second follows the model's rows.
- **`PacedConnectionTest`, `PieceJoinerTest` and `SlowestPaceTest`** have the link, the pieces and the two numbers for a slow network.
- **`steppedConnectionPair` frees room in steps, as a real transport does.** `connectionPair` frees one frame at a time, and a rule that judges by the sender's
  buffer passes there.

## Future

- **A conformance case for a large frame on a slow path** (#4562), for anyone who writes a transport: `aLargeFrameOnASlowPathKeepsEverybody`, in both suites. One member sends a frame that takes three times
  `patience` to cross, while the far end sends small ones. Nobody leaves `peers`, and every frame arrives
  once, whole and in order. A second case sends a large frame each way. The model says what the test must get right:
  - *The small frames the other way are the test.* A large frame alone, one way, passes without pieces too (`windowCredit bigFrame`). It is the far end,
    waiting for a report, that gives up (`bigBothWays`).
  - *The path must stay above the floor.* It carries at least two pieces in each `patience`, and the frame is six pieces or more.
  - *"A member that stops part-way is let go" has two cases.* One that stops reading a large frame is
    let go within `patience` of the last report that was already on its way, not of the moment it stopped
    (`pieces bigStops`: `NoticedInBound` fails and `NoticedSoon` holds). One that stops sending a large
    frame is let go by this rule only if it also owes a report. With nothing owed no clock runs, and
    presence finds it. Either way no part of the frame is delivered.
- **Smaller pieces** (#4879). With pieces of 64 KiB, a link on which both ends send needs about 13 KB a second. Pieces of 32 KiB would
  halve that. The wire allows them, since it names only the largest. What they cost in speed is not measured.
- **A setting for the window,** once an app needs one.
- **A limit on links that have ended** while a frame of theirs waits for the app (#4914).
- **`InMemoryLoom`** holds up a broadcast for a member that stops reading (#4513).
- **A number on every data frame** (#4481). A report should then name the highest number
  taken in place of a count for the link. A sender would know which frames a dead link never delivered, at
  most one window of them, and could send them again on the next link.

## What was checked

[A TLA+ model](../superpowers/formal/read-report/README.md) has two ends, a link that reports room in
steps, and a reader that takes a frame at least every two ticks. It shows a rule that goes by the sender's own buffer cutting that
reader, and the same rule keeping it once room is reported frame by frame. It then tries a report alone,
a report from a reader that writes, a report with a clock that stands still, a report with a window, and
the accepted design, which adds part 4.

Its frames have sizes. With whole frames, the rule lets a healthy end go in the three ways
that *Why pieces* lists. With pieces it does not, in either direction, with a frozen peer and with a far
app that sends and never reads. The model also has a goodbye that closes one direction, and a transport
that refuses a report or a goodbye. The README has every row and its verdict.

It has a far end that says late, or never, that its end is open, and a link that closes on the first
goodbye it reads.

And it has an app that takes the frames of other peers first. Then a healthy end is let go if a report can only name a higher count, and
kept if the same count again is a sign (#4903).

Last, it has a report that waits for a timer which may end late or never (#4978). A slow reader is then let go. It is kept once a report
goes out at once for an empty room and for a last report that is a tick old. Either one alone is not enough.

Not modelled: more than one link, so the turns between links, `buildMesh`'s order, and two links to one
peer; pieces of different sizes, so the slowest pace and the smallest window; the hello; the
agreement on a TCP link; and a far end that breaks another rule than the one on counts.

Run: the tests above, on virtual time and on real threads, the suites over TCP and WebSocket on one machine, and two real WebRTC peer connections on one
machine in headless Chrome. For the WebSocket link between two peers, that was from the OkHttp and the CIO client to a Netty server, with
pacing at both ends and at each end alone. Not run: the browser's WebSocket client and Apple's. No real slow network has been tried.

## Settled — don't reopen

Ruled by @keddie on 2026-12-26, when the design was accepted:

- **A report and a window,** not a report alone.
- **A frame counts when the seam passes it to the app's inbox.**
- **Arriving data counts, up to a window.** So a far app that sends and never reads stays for up to 50 s.
- **The numbers:** a window of 256 KiB with no limit in frames, a report each quarter window or 100 ms, and
  `stallBound` still 10 s. They are starting values. Since #4978 a report also goes at once in two more cases (*Why a report must not hang on a timer*).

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
- **The clock runs on every hand-over,** each link has room of its own, and links take turns at the inbox.
- **The clock tells the seam directly.**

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
