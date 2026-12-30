# A slow reader, and what shows that a link moves

A sender lets a link go when the far end seems to have stopped reading. Today it judges that by its own
buffer, and cuts a peer that reads slowly but steadily (#4546). This TLA+ model shows that fault, and
then tries six ways of having the far end report what it has read, on a fast network and a slow one.
Its frames have sizes, so it also shows what a large frame does to the accepted rule, and checks the
answer: pieces.

The proposal is [`link-stall.md`](../../../architecture/link-stall.md).

## What is modelled

- **Two ends of one link, with data both ways.** Each direction is one queue: both kernels' buffers and
  the wire. It holds 3 items.
- **Room is reported in steps.** Once a queue is full, its sender is told of room again only when 3 items
  have gone. The scope `fineSteps` makes that 1.
- **Time is counted in ticks.** An end that reads takes a frame within 2 ticks of its arrival. What a seam
  does by itself happens before the next tick: reading a report, writing one, accepting a send that fits.
- **A stall clock that reaches 5 ticks cuts the link,** once everything due at that instant has happened.
- **The far end may change at any moment.** It may freeze (`stops`), go on sending while its app takes
  nothing more (`deaf`), or read nothing and report that it has (`liar`).
- **The network may be slow.** In the `slow` scopes it carries one frame a tick each way, reports included,
  the bound is 8 ticks and the window is 4. A bare round trip is then 4 ticks: one out, two for the reader,
  one back. Elsewhere a frame crosses at once.
- **The near end may be suspended for longer than the bound, and wake** (`sleeps`).
- **A frame has a size, in units.** A unit is the most that one piece carries, 64 KiB in the design. A
  frame crosses whole, or one unit at a time. A whole frame takes its size in network time. In the `big`
  scopes a frame is 6 units on the slow network, where a bound is 8 ticks. In `bigSlow` it is 12 units on
  a network three times slower, with a bound of 12.
- **A whole frame has an allowance:** 2 ticks more on its sender's clock for each unit over one. That is
  the accepted design's second for each 32 KiB.
- **The near end may retire the link** (`goodbye`, `bigGoodbye`). A goodbye says that an end writes no
  more data. The end that reads one finishes the frame it has in hand and says its own. The link ends
  when both are read.
- **The far end may say late, or never, that its end is open** (`openLate`, `openNever`). Until it has,
  the near end sends nothing on the link. In `openNever` the far end may also freeze, before or after.
- **The app may have the frames of other peers to take first** (`behind` and the scopes that begin with it). It takes three of
  them before each frame of this link, or four on the slow network. So a frame of this link waits for longer than a bound at an app that goes on.
- **The transport may refuse what is not data** (`refused`). The far end sends, then freezes. The near
  end sends no data, so its reports and its goodbye fill the queue and nothing of its own is unreported.

| Rule | The clock runs while | And |
|---|---|---|
| `today` | a send is not accepted | no reports |
| `report` | anything is unreported | the far end reports each frame it takes |
| `inline` | the same | the reader writes its own report, and reads nothing more until it is out |
| `standstill` | anything is unreported, and this end's own reader has nothing to read | |
| `window` | anything is unreported | a sender keeps at most 2 frames unreported, and the far seam has room for 2 |
| `windowWaits` | a sender waits | the same window |
| `windowCredit` | anything is unreported | the same window, and a data frame that arrives starts the clock again, a window's worth at most between reports |
| `windowAnyData` | anything is unreported | the same, with no such limit |

| `pieces` | anything is unreported, or the transport refuses a report or a goodbye | `windowCredit`, with frames cut into units, each counted as the far seam joins it and the last at the app; an end reports after its goodbye |
| `piecesAtInbox` | the same | the same, and no unit is counted before the app has the frame |
| `piecesByeEnds` | the same | `pieces`, and an end reports nothing after its goodbye |
| `piecesNoHandClock` | anything is unreported | `pieces`, without the clock on what is refused |
| `piecesCloseOnBye` | as `pieces` | `pieces`, and an end closes the link on the first goodbye it reads |
| `piecesOpenWaits` | as `pieces`, and not before the far end is open | `pieces`, but the app may send to a peer that is not open yet, and the send waits |
| `piecesRepeat` | as `pieces` | `pieces`, and an end repeats its last report when its app takes a frame of another peer while one of this link waits, at most once in a third of the bound. A sender's clock starts again for the same count |
| `piecesRepeatOften` | as `pieces` | the same, with no pause between two of them |
| `piecesOpenClock` | as `pieces`, and while a send waits for the far end to open | the same, with the clock on that wait |

Under `pieces` itself the app has no peer to send to until the far end is open.

`windowCredit` is the design as accepted, and `pieces` is the design as revised. Every rule above `pieces`
sends a frame whole. A rule with `Wall` on its name reads its clock off the wall, so a suspension counts
in full.

| Property | Says | Kind |
|---|---|---|
| `SlowIsKept` | a peer whose end keeps reading is never let go | safety |
| `HeldForBound` | an end that no longer reads holds a sender up for a bound and a read, 7 ticks, and no longer | safety, on a counted clock |
| `HeldForBacklog` | the same, plus the time the sender's own app takes to read what the far end had sent it: 13 ticks | safety, on a counted clock |
| `HeldForWindow` | one bound for each frame of a window, and one more: 17 ticks, and 42 in the slow scopes | safety, on a counted clock |
| `HeldForBuffers` | one bound for each frame the queue and the window hold: 35 ticks | safety, on a counted clock |
| `NoticedInBound` | a frozen end with something unreported is let go within 7 ticks, whether or not anybody waits | safety, on a counted clock |
| `NoticedSoon` | the same, and one tick more for each report that was on its way when it froze | safety, on a counted clock |
| `HandoverInBound` | a report or a goodbye that the transport refuses waits 7 ticks, and no longer | safety, on a counted clock |
| `ClosedClean` | a link that both goodbyes closed left no frame of either end unsent | safety |
| `ReaderIsFree` | with a window, no frame waits on the link for want of room | safety |

**"In bounded time" is a safety property here, and needs fairness outside the model.** The model counts
ticks and forbids a tick while something is due. So "let go within 7 ticks" is an invariant. In the code
it holds only if timers fire and the seam's coroutines run, which no model of this kind can show.

**Nobody else is modelled.** A third peer in a mesh waits for the sender's broadcast and for nothing else.
So what bounds the sender's wait bounds theirs.

## Results (2026-12-26, TLC 2.19 from tla2tools v1.7.4)

`expected.txt` has every verdict, 123 rows: the 57 of the earlier passes, run again on the model with
sizes, 47 more, and 19 of 2026-12-29 for the repeated report. The whole matrix ran again that day, with the repeat in the
model, and all matched. `windowCredit slowDeaf` has 37 million states. On a busy machine it ran past the limit of 600 s. With `WORKERS=4` it took 7 minutes.

| Rule | A slow reader, one way | Both ends flood | A slow network | The far end freezes | Its app goes deaf | It lies |
|---|---|---|---|---|---|---|
| `today` | **cut** (kept with `fineSteps`) | – | – | held for a bound | – | – |
| `report` | kept | **each cuts the other** | – | held for the backlog | – | – |
| `inline` | – | **each cuts the other** | – | – | – | – |
| `standstill` | kept | kept | – | held for the backlog | **held past the backlog** | held for the buffers |
| `window` | kept | kept | **cut**; kept with a window of 1 | held for a bound | held for a bound | held for the buffers |
| `windowWaits` | – | kept | – | held for a bound, **never noticed if nobody waits** | held for a bound | – |
| `windowCredit` | kept | kept | kept | held for a bound | held for a window of bounds | held for the buffers |
| `windowAnyData` | – | – | – | – | **held past a window of bounds** | – |

What each failure is:

- **`today oneWay`.** The queue fills. The reader takes two frames in five ticks, and the sender is told of
  no room, because a third has not gone yet. The clock runs out. With `fineSteps` the same rule holds, so
  the steps are the cause.
- **`report bothWays`.** Each end's report is behind the other end's unread frames, and reaches its reader
  too late.
- **`report stops`.** A report that the far end wrote before it froze is read late, and starts the clock
  again. So the hold is a bound and the backlog, not a bound.
- **`inline bothWays`.** Each reader waits to write its report on a link that the other is not reading.
- **`standstill deaf`.** The far app sends faster than this end reads, and takes nothing. This end's reader
  is never idle, so its clock never runs.
- **`window slowNet`.** One end has a window of its own data on the way. It takes a frame, and its report
  goes out behind that data. The other end's clock runs out first. A flood both ways is kept
  (`window slowBothWays`): there the reports are spread through the stream. So the first frame after a
  quiet spell is the bad case. A window of one frame is kept too (`slowNetSmall`).
- **`windowCredit deaf` against `HeldForBound`.** The far app sends and takes nothing. Each of its frames
  buys one more bound, up to a window of them. `HeldForWindow` holds, also on the slow network.
- **`windowAnyData deaf`.** With no limit, it buys a bound for as long as it sends.
- **`window liar` against `HeldForBound`.** Each false report buys one more bound, until every frame that was
  sent has been reported. `HeldForBuffers` holds: it cannot go further.
- **`windowWaits stops` against `NoticedInBound`.** One frame is unreported, nobody sends another, and no
  clock runs.
- **`standstillWall`, `windowWall`.** A device wakes, its clock shows more than the bound, and it cuts a
  peer that was reading all along.

**Large frames, a goodbye, and what is refused.**

| Scope | `windowCredit`, whole frames | `pieces` |
|---|---|---|
| `bigFrame`: two large frames one way | kept | kept |
| `bigBoth`: one large frame each way | kept | kept |
| `bigBothWays`: one large frame, and small ones the other way | **cut** | kept |
| `bigSlow`: a slower network | **cut** | kept |
| `bigStops`: the far end freezes | **held past a bound** | held for a bound; noticed soon |
| `bigDeaf`: the far app sends and never reads | – | held for a window of bounds |
| `goodbye`, `bigGoodbye` | – | kept; **cut** if reports end with the goodbye |
| `refused` | – | let go in a bound; **never** without the clock on it |
| `goodbye`, `bigGoodbye`, against `ClosedClean` | – | nothing unsent; **a frame lost** if the first goodbye closes the link |
| `openLate`: the far end opens late | – | kept; **cut** with a clock on the wait |
| `openNever`: it may freeze first | – | held for a bound; **for ever** if a send may wait with no clock |

- **`windowCredit bigBothWays`.** One end is writing a large frame. It takes a small frame from the far
  end, and its report waits behind the rest of the large one. Nothing of the large frame has arrived
  whole, so the far end's clock gets nothing, and runs out.
- **`windowCredit bigSlow`.** The frame takes 36 ticks to cross, and its sender allows 34.
- **`windowCredit bigStops` against `HeldForBound`.** The sender waits out the allowance for a peer that
  froze.
- **`piecesAtInbox bigFrame`.** A frame of 6 units and a window of 4. Nothing is counted until the app has
  the frame, the window fills with its pieces, and the sender waits for ever.
- **`pieces bigStops` against `NoticedInBound`.** Reports that were on their way when the far end froze
  still arrive, one a tick, and each starts the clock again. `NoticedSoon` allows for them and holds.
- **`piecesByeEnds goodbye`.** The near end says goodbye and reports no more. The far end has a frame in
  hand and a full window, waits for a report that never comes, and cuts a link that was working.
- **`piecesCloseOnBye goodbye`.** One end reads the other's goodbye while a frame of its own still waits
  for the window, and closes. That frame is lost.
- **`piecesOpenWaits openNever`.** The far end freezes before it has opened. A send waits for it, nothing
  is unreported, and no clock runs.
- **`piecesOpenClock openLate`.** The far end is alive and slow to open, as a host deciding on a joiner
  is. The clock on the wait runs out, and a working link is cut.
- **`piecesNoHandClock refused`.** The near end has only reports and a goodbye to send, the queue is full
  of them, and nothing of its own is unreported. No clock runs, and it waits for ever.

**A frame that waits behind those of other peers** (2026-12-29, #4903).

| Scope | `pieces` | `piecesRepeat` |
|---|---|---|
| `behind`, `behindBig`: small frames, and frames of three pieces | **cut** | kept |
| `behindBothWays`, `behindGoodbye`, `behindSleeps` | – | kept |
| `behindSlow`: on the slow network | **cut** | kept; **cut** with `piecesRepeatOften` |
| `behindStops`: the device freezes | – | held for a bound, and noticed in one |
| `behindHangs`: the app stops, and its seam goes on | – | held for a bound |
| `liar`: it repeats a report without end | held for the buffers | **held for ever** |

- **`pieces behind`.** The far app takes a frame every two ticks. Ours is the fourth, and the bound is 5 ticks. Nothing tells its sender that the app goes on.
- **`piecesRepeatOften behindSlow`.** The far end repeats its report four times in one tick, and each takes a tick to cross. Its own frame goes
  out behind them, so it reaches this end late, and the far end's clock for that frame runs out.
- **`piecesRepeat liar`.** This is the price. A peer that takes one frame every nine seconds can hold a sender as long.

**A report timer that fires late, or never** (2026-12-30, #4978). In the rules above a report goes out as soon as one is owed. In these rules it
goes out at once only for a reason that an event shows, and otherwise waits for a timer that nothing holds to a time.
A whole window unreported is always such a reason, and so is a repeat that is due.

| Rule | Also at once when | A slow reader | With a backlog (`slowNet`, `bigBothWays`) |
|---|---|---|---|
| `piecesRepeatTimer` | never | **cut**: the last piece is never reported | – |
| `piecesRepeatDrained` | the room holds nothing more for the app | kept | **cut** |
| `piecesRepeatRateOnly` | a piece is counted a tick or more after the last report | **cut**: the last piece again | – |
| `piecesRepeatRate` | either | kept | kept |

- **`piecesRepeatDrained slowNet`.** The app is slow and steady, so the room is never empty, and a window takes longer than a bound to count.
- **What it does not show.** A unit is a whole piece, which the code reports at once. The timer matters for frames far smaller than a piece,
  and `Batch` stands for those. A repeated report is never late here, though in the code it goes by a timer. And a report is handed over in no
  time, so the model cannot show reports that crowd out this end's own data. `PacedConnectionTest` has that case.

The largest run is `windowCredit slowDeaf`, 37,173,723 states, and `pieces slowDeaf` is next with 34,847,332.
`holds` means none within the scope, not a proof.

## Running it

```bash
gh release download v1.7.4 -R tlaplus/tlaplus -p tla2tools.jar -D "$SCRATCH"
shasum -a 256 "$SCRATCH/tla2tools.jar"
# 936a262061c914694dfd669a543be24573c45d5aa0ff20a8b96b23d01e050e88

export TLA2TOOLS=$SCRATCH/tla2tools.jar OUT=$SCRATCH/tlc JAVA_HOME=<a JDK 11 or later>
docs/superpowers/formal/read-report/run-tlc.sh today oneWay SlowIsKept
docs/superpowers/formal/read-report/run-tlc.sh --matrix
```

The matrix takes about 30 minutes with two runs at once and two threads each. Neither Gradle nor CI runs
it. A `VIOLATED` run leaves its trace in the log under `OUT`.

## What it leaves out

- **Sizes smaller than a piece, and mixed sizes.** All the frames of one end have one size, in whole
  units. So time bought by the byte is derived and not shown here, and neither is the slowest pace that is kept, which `SlowestPaceTest` measures. A
  whole frame takes one place in the queue, whatever its size.
- **The smallest window, and the exact size of a piece.** A window here is 2 or 4 pieces.
- **Two links to one peer.** The goodbye is modelled on one link, with nothing to move the frames to.
- **The hello, the echo, and the agreement on a link.** The clock on what is refused is shown for a
  report and a goodbye. A hello is the same case with nothing sent before it.
- **A network whose pace changes.** It is fast or slow for a whole run.
- **When a repeated report is due.** Here it is due once a third of the bound has gone since the last report, of either kind.
- **The inbox.** A frame counts as read when the app takes it. The proposal counts it when the seam passes
  it to the inbox, which is earlier. So the model is the stricter of the two. Its slow app stands for an
  inbox that is full, and an app that frees one place at a time.
- **The pause before a report.** In most rules a report is written as soon as one is owed. The `piecesRepeatTimer` group has a pause of any
  length. The 100 ms, and the quarter window, are not modelled.
- **More than one link, and a third peer.** So the turns between links on `:kuilt-nw` have no model. Dedup, a replaced link and the composite are in
  [`nw-link-loss`](../nw-link-loss/README.md) and [`composite-order`](../composite-order/README.md).
- **A path that is out,** and `:kuilt-nw`'s clock that stands still for it.
- **A far end that sends more than the window allows.** Its reader would wait, as every reader does today.
- **Liveness in the proper sense.** See above.
- **Scopes larger than these:** a queue of 3 and a window of 2, or 6 and 4 on the slow network, at most 6 frames each way, one change of the
  far end and one suspension.

## From model to code

None of this is built, so no test pins a trace yet. Each failure above is a test to write with the code:
the two `today` rows are the conformance test in `link-stall.md`, and `inline`, `report bothWays`,
`window slowNet`, `windowAnyData deaf` and the two `Wall` rows are mutants that the new type must turn red.
So are `piecesAtInbox`, `piecesByeEnds`, `piecesNoHandClock`, `piecesCloseOnBye` and `piecesOpenWaits`. `link-stall.md` has a table of each value
and event of the model, and where the code has it.
