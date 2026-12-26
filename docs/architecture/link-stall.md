# A slow reader and a stopped one: what shows that a link still moves

A room of phones keeps talking while one of them falls behind. An old phone on a poor connection takes
each message a little late, but it takes every one. It should stay in the room. A phone whose app has
frozen takes nothing, and the others should carry on without it after a few seconds. This page says how
a link tells the two apart (#4546).

> **Status: proposed.** Nothing on this page is built except what *Current design* describes. The
> proposal is under *Future*, and the questions that need a ruling are under *Open*. The page becomes
> the living doc for this rule when the proposal is accepted.

## What a person sees today

Somebody sends a lot at once: a long history, a photo, a burst of moves. One friend's phone is slow to
take it all in. After ten seconds or so that friend drops out of the room, and has to join again. The
phone was working the whole time.

Measured on one Mac over loopback, with 1 KiB frames and a reader that never paused for more than 0.2 s:
`:kuilt-nw` cut the reader in 10 runs of 10, and `peerMesh` over TCP in 9 of 10. Runs in which the sender
kept to the reader's pace were never cut. The numbers are on #4546. No real network was measured.

## Invariants

These are the proposal's. None has an enforcer yet: each names the one it would get, under *Future*.

1. **A peer whose end keeps taking frames is never let go for being slow.** Enforcer: the conformance test
   `aMemberThatReadsSlowlyIsKept`, and the model.
2. **A peer that has stopped is let go within `stallBound` of the first frame it does not take.** Enforcer:
   `aMemberThatStopsReading`, which exists, and the model.
3. **Nobody else waits longer than that for it.** Enforcer: the same test.
4. **The loop that reads a link never waits for the app.** So a report is never stuck behind data that
   nobody takes. Enforcer: a type, `PacedConnection`, which owns the loop.
5. **Every link of a seam is paced.** Enforcer: a type. `MeshSeam` and `LinkSeam` take a `PacedConnection`
   and nothing else.

## Current design

**A sender judges a link by its own buffer.** `MeshSeam` lets a link go when one `Connection.send` has not
returned for `stallBound`, 10 s, and longer for a frame over 64 KiB (#4402, #4510). `NwSeam` does the same
with each hand-over of up to 64 KiB (#4368, #4456). [`nw-send.md`](nw-send.md) has the rest of that design.

**The buffer says too little.** A send returns when the sender's own transport has room. The far end frees
room as its app reads, but it tells the sender in large steps, not frame by frame. Until the next step the
sender sees a full buffer, whatever the reader does. With a plain socket whose reader took 100 KiB a
second, one send of 1 KiB waited 11.0 s and then went through. The slower the reader and the larger the
buffers, the longer that wait. This was seen on TCP. For Network.framework it is inferred from the same
symptom.

**So the rule cuts a slow reader, and still cannot be dropped.** Before it, one peer that stopped reading
held up every broadcast for ever.

**`LinkSeam`, `:kuilt-webrtc` and `:kuilt-nearby` have no rule at all** (#4526). Over WebSocket a send never
waits, so frames for a stopped peer pile up in memory until a ping ends the session (#4509).

## Future

### #4546: the far end says what it has taken

The whole proposal, top down. Folds into `docs/usage.md` where that page speaks of slow peers.

**The idea.** Each end counts the frames it has taken from a link, and tells the other end the count now
and then. A sender then knows two things that its buffer never told it: that the far end is alive, and
how far behind it is.

**The rule has four parts.**

1. **A report.** An end counts each data frame once it has passed the frame on toward its app. A report
   carries that count, for the link's whole life. It is sent when something new has been taken: at once
   when a quarter of the window is unreported, and otherwise 100 ms after the first unreported frame. A
   writer with data in hand sends an owed report before its next data frame. An idle link sends none.
2. **A window.** A sender keeps at most a *window* unreported on one link: 256 KiB, where each frame
   counts for its payload and 64 bytes. There is no separate limit in frames. A frame that fits no window
   goes alone. A sender with a full window waits. Each end names its own window when the link opens, and
   keeps that much room for the link.
3. **A clock.** While anything is unreported, a clock runs. Each report that names a higher count starts
   it again. When it reaches `stallBound`, 10 s, the link is let go, as today: cut first, then the peer
   leaves `peers`.
4. **Data that arrives counts too, up to a window.** Each 64 KiB that arrives from the far end starts the
   clock again, as a report would. Once a window's worth has arrived and no report with it, only a report
   does.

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
she knows how much can be ahead of his report, which is one window of his. So what arrives restarts her
clock, and no more than a window of it. Derived and modelled, not measured.

**The slowest network that is kept** is then the same in every case: one that carries 64 KiB in each
`stallBound`, about 6.5 KB a second, in each direction, with one busy or both. The model has frames and no
sizes, so the number is derived, and what the model shows is the shape: one frame in each bound is enough.

**What counts as read.** A frame counts when the seam has taken it off the link and put it in the inbox
that the app collects from. It does not wait for the app to collect it.

| The far app | What happens |
|---|---|
| reads slowly but steadily | Reports keep coming. It is kept, at any pace down to one frame in 10 s. |
| pauses, with room in its inbox | Frames go into the inbox and are reported. Nothing happens. |
| pauses for good, and the inbox fills (256 frames by default) | The next frame is not reported. 10 s later the peer is let go. |
| is frozen with its whole process | The same, from the first frame it does not take. |

So an app that pauses for more than 10 s on a healthy device is kept for as long as its inbox has room.
After that it is let go, as it is today. What changes is the measure: the inbox, which the app chose,
and not the kernel's buffers.

**The reader never writes.** The loop that reads a link notes that a report is owed. The link's one
writer sends it, ahead of any data that is waiting. If the reader wrote the report itself, two ends with
full windows would each wait for the other to read: the model's `inline` rule.

**What a report costs.**

| Link | Cost |
|---|---|
| idle | Nothing. No report, no timer, no keep-alive. |
| slow traffic | One report of 9 bytes for each 100 ms in which something arrived. |
| fast traffic | One report for each quarter window, 64 KiB. |
| a phone's radio | A report follows data by 100 ms at most, while the radio is still awake for that data. Nothing wakes it. |
| speed | At most one window for each round trip of a report. At 100 ms that is 256 KiB each time, about 2.5 MiB a second, for frames of any size. On a local network it is no limit. The window is a setting. |
| memory | Up to one window for each link at the receiver. A mesh link already has that buffer. |

**The clock.**

- It starts when a link goes from nothing unreported to something. A frame sent just now has its full
  10 s, however long the link was idle before.
- The frame that the clock is waiting for may be large. It gets the same allowance as today: one second
  more for each 32 KiB over 64 KiB.
- **It counts in ten slices.** A slice that took far longer than it should counts as one slice. So a
  device that was suspended wakes with one slice more on its clocks, reads the reports that came
  meanwhile, and cuts nobody for its own sleep. A clock read off the wall would cut every link at
  once (the model's `windowWall`).
- A device that sleeps for more than `stallBound` has stopped, as far as its peers can tell. They let it
  go, and it joins again.
- On `:kuilt-nw` the clock still stands while the path is out, as in `nw-send.md`.

**A far app that sends and never reads** is the one that gains from part 4. It is let go after its
window's worth has arrived and one bound more: at the slowest pace that counts, 50 s in place of 10. A
frozen peer sends nothing, and goes in 10 s as before. Without the limit of a window it would never be let
go while it kept sending (`windowAnyData`).

**How the window is settled.** Two things pull on it. A larger window is faster on a path with a long
delay. A smaller one bounds the 50 s above, and the memory for each link. The slowest network that is
kept does not pull on it, because of part 4. Without part 4 it would: the window could be no more than
the slowest network carries in one bound, 64 KiB, which is about 640 KB a second at 100 ms. 256 KiB is a
starting value for traffic made of messages. An app that moves large files over a long path sets it higher.

**A far end that lies.** A report that names more frames than were sent ends the link. A far end that
reports frames it has not read gains only what a slow reader has by right: the sender waits for it. It
can stretch that to one `stallBound` for each frame the window and the transport hold, and no further,
because it cannot report what was never sent. An honest peer that takes one frame every nine seconds
slows a mesh as much, for as long as it likes. Telling such a peer from a slow phone is a job for the
room, not the link.

**What it does not do.**

- **It does not time a slow network apart from a stopped reader.** A report counts whole frames. A link
  that cannot carry 64 KiB in each bound, about 6.5 KB a second, is still let go. That is today's stated
  limit, in both directions.
- **It finds no peer on an idle link.** With nothing unreported, no clock runs. Presence and the session's
  heartbeats do that.

### Where it lives

**One type counts, and one decorator applies it.** `LinkPace` in `:kuilt-core` holds both counts, the
window and the clock. It does no IO and reads no clock of its own, so it runs on virtual time.
`PacedConnection` wraps a `Connection` with it: it tags each frame, reads the link in its own loop into
room of one window, answers reports, and makes `send` wait for the window. It takes the place of the
pump that every mesh link has today (`singleCollection`).

| Fabric | How it gets the rule | What it gains |
|---|---|---|
| TCP, in a mesh or alone | `PacedConnection`, through `meshSeam` and `handshaking` | A slow reader is kept. `LinkSeam` gets a rule for the first time. |
| WebSocket | the same | The same. Also a limit on what waits in Ktor's queue: one window, whoever installed the plugin. A stopped peer goes in 10 s, with or without a ping. |
| `:kuilt-nw` | `NwSeam` uses `LinkPace` with its own frames | A slow reader is kept. It needs room for each link of its own where it has one stage for all links today, or a slow app would hold up every peer's reports. |
| `:kuilt-webrtc`, `:kuilt-nearby` | not in the first build | Each is a seam straight over its SDK. Either can take `LinkPace`, or move onto `Connection` first (#4526). |
| `InMemoryLoom` | not at all | It has no link. Whether it lets a member go is still #4513. |
| `CompositeSeam` | nothing to do | Its plies end their own links. "No timer in the composite" stands. |

**What the transports already give, and why it is not enough.** TCP acknowledges bytes that reached the
far kernel, not bytes that anything read. A WebSocket ping shows that the far library reads, when the
app has turned pings on, and after 30 s by default. Network.framework reports that its own stack took
the bytes. A WebRTC data channel reports its own queue. None of them says that the far app is taking
frames. What is said here of WebRTC and Nearby was read, not run.

### The wire

**On a `Connection`,** each frame gains one leading byte, below the mesh's own frame type.

| Frame | Bytes | Sent |
|---|---|---|
| `Open` | `0x11`, a version (1), the window in bytes (4 bytes) | first, each way |
| `Data` | `0x12`, then the payload | |
| `Report` | `0x13`, then the count (8 bytes) | as above |

`Connection.maxFrameBytes` goes down by one. The codes avoid `0x00` to `0x03`, which are how an older
build's first frame begins.

**On `:kuilt-nw`,** the seam has its own frames already. `NwHello` gains the window,
`Report` is frame type `0x04` with the same count, and `NW_WIRE_VERSION` becomes 2. A data frame is no
longer.

**Old and new builds do not mix.** An older mesh refuses a newer peer's first frame as an unknown type,
and a newer one refuses an older peer's as "not paced". Neither lists the other in `peers`, so a join
times out, as between protocols 20 and 21. An older two-peer link over TCP would take the `Open` frame for
a peer id, so `ProtocolVersion` goes up by one with this change, and a session between the two is
refused there.

**It can share one change with #4372 and #4481.** Those change the same hello and the same data frames on
`:kuilt-nw`. One `NW_WIRE_VERSION` and one `ProtocolVersion` step can carry all three if they land
together. If #4481 numbers every data frame, the report should name the highest number taken in place of
a count for the link. A sender then knows which frames a dead link never delivered, at most one window
of them, and can send them again on the next link. That is the frame that `nw-send.md` says can go
missing while its peer stays in `peers`.

**It helps #4372 a little.** There, one end keeps a dead link and the duplicate-link rule prefers it. With
reports, the end that kept it finds out 10 s after its next send, where today it may not for minutes. The
rule that picks the survivor is still needed.

### What it does for the open issues

| Issue | Effect |
|---|---|
| #4526, `LinkSeam`, WebRTC and Nearby never end a link | `LinkSeam` is done by the decorator. WebRTC and Nearby have a type to use, and stay open. |
| #4509, WebSocket frames pile up | Done: at most one window waits for a peer. |
| #4513, `InMemoryLoom` | No change. |
| #4540, the composite's limit in bytes | The case that held it back goes away on paced plies. A path that stalls with one frame on it is ended 10 s after that frame was sent, since the frame is never reported. So the 8 MiB limit is reached only by a sender that is truly that far ahead. One link can lead another by a queue and a window, 4 MiB and 256 KiB, before its caller waits. 8 MiB covers that. |

### The test that would have caught this

`MeshConformanceSuite.aMemberThatReadsSlowlyIsKept`, beside `aMemberThatStopsReading`, with the same
rig. One member takes a frame every twentieth of `StallRig.patience` and never stops. The sender
broadcasts 1 KiB frames as fast as the seam takes them, until a broadcast has had to wait, and then for
three times `patience` more. The slow member must still be in `peers`, and must have heard every frame it
was sent, in order. A second case floods in both directions, and neither member may be let go.
`SeamConformanceSuite` gets the same two cases for a seam of two.

**Its in-memory harness needs a link that reports room in steps,** or the test is green today for the
wrong reason: `ConnectionPair` frees room one frame at a time. A test `Connection` that holds a fixed
number of frames, and accepts again only when half have gone, is the model's pipe. On it the test is red
today, on virtual time. Over real TCP it is red today in real time, with `stallBound` set to 1 s.

## What was checked

[A TLA+ model](../superpowers/formal/read-report/README.md) has two ends, a link that reports room in
steps, and a reader that takes a frame at least every two ticks. It shows today's rule cutting that
reader, and the same rule keeping it once room is reported frame by frame. It then tries a report alone,
a report from a reader that writes, a report with a clock that stands still, a report with a window, and the proposal, which adds part 4.
Only the proposal keeps a slow reader on a fast network and a fast reader on a slow one, lets a frozen
peer go in one bound, and does so when the two ends flood each other.

No Kotlin was written or run for this page.

## Settled — don't reopen

Nothing yet. If the proposal is accepted, these go here:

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
- **Counting a frame when the app collects it.** It needs a hook in `Spool`, and it is the same once the
  inbox is full.
- **The sender asks for a report.** A sender that needs one is the sender whose link is full.
- **Small, fixed socket buffers** (option 2 of #4546). Slower on a fast path with a long delay, and no
  help on `:kuilt-nw`.
- **A longer limit** (option 3). Still wrong for a slow enough reader.
- **A timer in the composite.** The ply knows its link, and the composite would guess. No reason was
  found to reopen that.
- **A copy of the rule in each fabric.** Two already differ.

## Open

For @keddie, on #4546:

- **Report and window, or the report alone?** Proposed: both.
- **Does a frame count when the seam passes it on, or when the app collects it?** Proposed: when the seam
  passes it on.
- **Does arriving data count, up to a window?** Proposed: yes. It keeps a healthy peer on a poor
  connection, and a far app that sends and never reads stays for up to 50 s in place of 10.
- **The numbers:** a window of 256 KiB with no limit in frames, a report each quarter window or 100 ms,
  `stallBound` still 10 s. All are starting values.
- **One wire change for this, #4372 and #4481, or one each?**
- **WebRTC and Nearby:** take `LinkPace` as they are, or move onto `Connection` first (#4526)?
- **Should a report count bytes inside a large frame on `:kuilt-nw`?** That would end the floor of 6.5 KB a
  second there. Not proposed: `Connection` could not do the same.
