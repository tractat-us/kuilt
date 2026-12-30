----------------------------- MODULE ReadReport -----------------------------
(* Two ends of one link, "a" and "b", and what tells a sender that the other
   end still reads. The rules are in docs/architecture/link-stall.md; README.md
   says what is modelled and what is left out.

   pipe[e] holds what e has written and the other end has not read: both
   kernels' buffers and the wire, as one queue. It takes Cap items. Once it is
   full, e is told of room again only when Step items have gone. That is the
   large steps of #4546.

   Time is counted in ticks. An end that reads takes a frame within Period
   ticks of its arrival. Whatever a seam does by itself (reading a report,
   writing one, accepting a send that fits) happens before the next tick.
   A stall clock that reaches Bound cuts the link.

   A frame has a size, in units of the most one piece carries. It crosses
   whole, or one unit at a time. A whole frame takes its size in network time
   and one place in the pipe.

   Simplifications, each of which gives the timer more chances to be wrong
   or the far end more ways to hold a sender up:
   - all the frames of one end have one size;
   - an end may stop, go deaf or start lying at any moment;
   - an app sends whenever it likes, up to its count. *)
EXTENDS Naturals, Sequences

CONSTANTS Rule,      \* "today", "report", "inline", "standstill", "window", "windowWaits",
                     \* "windowCredit" or "windowAnyData"
          Cap, Step, Period, Bound, Window,
          Net,       \* ticks a frame takes to cross the network, one frame at a time; 0 for none
          SendsA, SendsB,  \* how many frames each app may send
          FarModes,  \* what "b" may turn into: "stopped", "deaf", "liar"
          MaySleep,  \* "a" may be suspended once, and wake
          Slices,    \* a clock counts in slices, so a suspension adds one at most
          SizeA, SizeB,  \* how many units one frame of each app has; a unit is 64 KiB
          Pieces,    \* "none": a frame goes out whole. "join": one unit at a time, and each
                     \* counts as the far seam joins it. "inbox": one at a time, counted at the inbox
          Allow,     \* a whole frame's clock has this much more for each unit over one
          MayRetire, \* "a" may say goodbye on the link at any moment
          AfterBye,  \* an end goes on reporting after its goodbye
          HandClock, \* the clock also runs while the transport refuses a goodbye or a report
          LateOpen,  \* "b" says that its end is open at a moment of its choosing, or never
          OpenRule,  \* before then, "a": "handshake" has no peer yet, so its app sends nothing;
                     \* "waits" holds a send with no clock; "clock" holds it with the clock running
          CloseOnBye, \* an end closes the link as soon as it reads a goodbye
          Ahead,     \* how many frames of other peers the app takes before each of this link's
          Gap,       \* ticks between two repeated reports, at least
          Repeat,    \* an end repeats its last report as its app takes one of those, and a
                     \* sender takes the same count again as a sign that the app goes on
          Pause,     \* "none": a report goes out as soon as one is owed. "timer": at once only when
                     \* Batch units are unreported or a repeat is due, and otherwise when a timer
                     \* fires, which may be at any moment or never (#4978). "drained": as "timer",
                     \* and also at once when the room holds nothing more for the app. "rate": as
                     \* "drained", and also at once when a piece is counted a tick or more after
                     \* this end's last report. Nothing looks at the time between two pieces.
                     \* "rateOnly": as "rate", without the empty room
          Batch      \* how many unreported units send a report at once

VARIABLES pipe, open, pending, sent, reported, took, told, stage,
          lazy, clock, held, stale, mode, slept, cutBy, crossed, air, credit,
          left, frames, stageQ, bye, stuck, opened, ahead, sign, since,
          quick      \* this end counted a piece when its last report was a tick old or more
vars == <<pipe, open, pending, sent, reported, took, told, stage,
          lazy, clock, held, stale, mode, slept, cutBy, crossed, air, credit,
          left, frames, stageQ, bye, stuck, opened, ahead, sign, since, quick>>

Ends == {"a", "b"}
None == "none"
Closed == "closed"
Other(e) == IF e = "a" THEN "b" ELSE "a"
Sends(e) == IF e = "a" THEN SendsA ELSE SendsB
Size(e) == IF e = "a" THEN SizeA ELSE SizeB
Min(x, y) == IF x < y THEN x ELSE y
Max(x, y) == IF x > y THEN x ELSE y
Windowed == Rule \in {"window", "windowWaits", "windowCredit", "windowAnyData"}
Credits == Rule \in {"windowCredit", "windowAnyData"}
Reports == Rule # "today"
Cut1 == Pieces # "none"
(* The longest hold any property speaks of, so that `held` stays finite. *)
HeldCap == Bound * (Cap + Window + 2) + 1

(* A data item is n units, and `last` says that it ends its frame. A unit is
   the most that one piece carries. A report's n is its count, in units. G is
   a goodbye. *)
D(n, last) == [t |-> "D", n |-> n, last |-> last]
R(n) == [t |-> "R", n |-> n, last |-> FALSE]
G == [t |-> "G", n |-> 0, last |-> FALSE]
Units(i) == IF i.t = "D" THEN i.n ELSE 1
(* What e hands over next: one unit of its frame, or the frame whole. *)
NextItem(e) == IF Cut1 THEN D(1, left[e] = 1) ELSE D(Size(e), TRUE)
(* A sender of whole frames allows for the size of one. *)
Limit(e) == Bound + (IF Cut1 THEN 0 ELSE Allow * (Size(e) - 1))

(* "stopped": the process is frozen. "asleep": the same, and it wakes.
   "deaf": the app sends and no longer takes what arrives.
   "liar": it reads nothing, and reports that it has. *)
Awake(e) == mode[e] \notin {"stopped", "asleep"}
Reads(e) == mode[e] = "steady"
Writes(e) == mode[e] \in {"steady", "deaf"}
SeamReads(e) == Awake(e) /\ mode[e] # "liar"
In(e) == pipe[Other(e)]
(* How much of what e wrote has crossed, and can be read. *)
Arrived(e) == IF Net = 0 THEN Len(pipe[e]) ELSE crossed[e]
HeadIs(e, t) == Arrived(Other(e)) > 0 /\ Head(In(e)).t = t

CanPut(e) == open[e] /\ Len(pipe[e]) < Cap
(* With a window, a sender also waits while a window is unreported. A whole
   frame that fits no window goes alone. *)
Acceptable(e) ==
    /\ CanPut(e) /\ opened[e]
    /\ Windowed => \/ sent[e] - reported[e] + NextItem(e).n <= Window
                   \/ ~Cut1 /\ sent[e] = reported[e]
Outstanding(e) == sent[e] + (IF pending[e] THEN 1 ELSE 0) > reported[e]
(* An end that has said goodbye reports no more, unless AfterBye. *)
MayReport(e) == AfterBye \/ bye[e] # "sent"
(* An app that goes on is a reason to repeat a report, at most once in Gap. *)
SignDue(e) == sign[e] /\ since[e] >= Gap
(* A report that waits for no timer. The rest go out when a timer fires, and nothing says when. *)
AtOnce(e) ==
    \/ Pause = "none"
    \/ SignDue(e)
    \/ took[e] - told[e] >= Batch
    \/ Pause \in {"drained", "rate"} /\ stageQ[e] = <<>>
    \/ Pause \in {"rate", "rateOnly"} /\ quick[e]
(* The transport takes nothing, and a goodbye or a report waits for it. *)
Refused(e) ==
    ~CanPut(e) /\ ((bye[e] = "pending" /\ ~pending[e]) \/ ((told[e] < took[e] \/ SignDue(e)) /\ MayReport(e)))

(* When e's stall clock runs. *)
Counting(e) ==
    IF ~opened[e] THEN OpenRule = "clock" /\ pending[e] ELSE
    \/ HandClock /\ Refused(e)
    \/ CASE Rule = "today" -> pending[e] /\ ~CanPut(e)
         [] Rule \in {"report", "inline", "window", "windowCredit", "windowAnyData"} -> Outstanding(e)
         [] Rule = "standstill" -> Outstanding(e) /\ In(e) = <<>>
         [] Rule = "windowWaits" -> pending[e] /\ ~Acceptable(e)

(* Whether e's app has a frame it could take now. Under "inline" the reader
   writes its own report, and takes nothing more until that is out. *)
CanTake(e) ==
    /\ Reads(e)
    /\ IF Windowed THEN stageQ[e] # <<>> /\ Head(stageQ[e]).last
       ELSE HeadIs(e, "D") /\ (Rule = "inline" => told[e] = took[e])

Put(e, item) ==
    /\ pipe' = [pipe EXCEPT ![e] = Append(@, item)]
    /\ open' = [open EXCEPT ![e] = Len(pipe[e]) + 1 < Cap]
    /\ crossed' = crossed
Pop(e) ==
    LET o == Other(e) IN
    /\ pipe' = [pipe EXCEPT ![o] = Tail(@)]
    /\ open' = [open EXCEPT ![o] = @ \/ Len(pipe[o]) - 1 + Step <= Cap]
    /\ crossed' = [crossed EXCEPT ![o] = IF Net = 0 THEN 0 ELSE @ - 1]

Init ==
    /\ pipe = [e \in Ends |-> <<>>]
    /\ open = [e \in Ends |-> TRUE]
    /\ pending = [e \in Ends |-> FALSE]
    /\ sent = [e \in Ends |-> 0]
    /\ reported = [e \in Ends |-> 0]
    /\ took = [e \in Ends |-> 0]
    /\ told = [e \in Ends |-> 0]
    /\ stage = [e \in Ends |-> 0]
    /\ lazy = [e \in Ends |-> 0]
    /\ clock = [e \in Ends |-> 0]
    /\ held = [e \in Ends |-> 0]
    /\ stale = [e \in Ends |-> 0]
    /\ mode = [e \in Ends |-> "steady"]
    /\ slept = [e \in Ends |-> FALSE]
    /\ cutBy = None
    /\ crossed = [e \in Ends |-> 0]
    /\ air = [e \in Ends |-> 0]
    /\ credit = [e \in Ends |-> 0]
    /\ left = [e \in Ends |-> 0]
    /\ frames = [e \in Ends |-> 0]
    /\ stageQ = [e \in Ends |-> <<>>]
    /\ bye = [e \in Ends |-> "none"]
    /\ stuck = [e \in Ends |-> 0]
    /\ opened = [e \in Ends |-> e = "b" \/ ~LateOpen]
    /\ ahead = [e \in Ends |-> Ahead]
    /\ sign = [e \in Ends |-> FALSE]
    /\ since = [e \in Ends |-> 0]
    /\ quick = [e \in Ends |-> FALSE]

(* The app hands the seam a frame. *)
Offer(e) ==
    /\ Writes(e) /\ ~pending[e] /\ frames[e] < Sends(e) /\ bye[e] = "none"
    /\ opened[e] \/ OpenRule # "handshake"
    /\ pending' = [pending EXCEPT ![e] = TRUE]
    /\ left' = [left EXCEPT ![e] = IF Cut1 THEN Size(e) ELSE 1]
    /\ frames' = [frames EXCEPT ![e] = @ + 1]
    /\ UNCHANGED <<pipe, open, crossed, sent, reported, took, told, stage, lazy, clock, held, stale, mode, slept, cutBy, air, credit, stageQ, bye, stuck, opened, ahead, sign, since>>

(* The transport takes it: the whole frame, or its next piece. *)
Accept(e) ==
    /\ Writes(e) /\ pending[e] /\ Acceptable(e)
    /\ Put(e, NextItem(e))
    /\ sent' = [sent EXCEPT ![e] = @ + NextItem(e).n]
    /\ left' = [left EXCEPT ![e] = @ - 1]
    /\ pending' = [pending EXCEPT ![e] = left[e] > 1]
    /\ clock' = [clock EXCEPT ![e] = IF Rule \in {"today", "windowWaits"} \/ ~Outstanding(e) THEN 0 ELSE @]
    /\ credit' = [credit EXCEPT ![e] = IF ~Outstanding(e) THEN 0 ELSE @]
    /\ UNCHANGED <<reported, took, told, stage, lazy, held, stale, mode, slept, cutBy, air, frames, stageQ, bye, stuck, opened, ahead, sign, since>>

(* Without a window, the app takes a frame straight from the link. *)
TakeData(e) ==
    /\ ~Windowed /\ CanTake(e)
    /\ took' = [took EXCEPT ![e] = @ + Head(In(e)).n]
    /\ Pop(e)
    /\ lazy' = [lazy EXCEPT ![e] = 0]
    /\ UNCHANGED <<pending, sent, reported, told, stage, clock, held, stale, mode, slept, cutBy, air, credit, left, frames, stageQ, bye, stuck, opened, ahead, sign, since>>

(* With one, the seam reads the link into room it has promised, and the app
   takes from there. A whole frame that fits no window is read into an empty
   one. *)
CanMove(e) ==
    /\ Windowed /\ SeamReads(e) /\ HeadIs(e, "D")
    /\ stage[e] + Head(In(e)).n <= Window \/ stage[e] = 0
MoveData(e) ==
    /\ CanMove(e)
    /\ LET i == Head(In(e))
           counts == Outstanding(e) \/ (HandClock /\ Refused(e)) IN
       /\ stage' = [stage EXCEPT ![e] = @ + i.n]
       /\ stageQ' = [stageQ EXCEPT ![e] = Append(@, i)]
       /\ IF Credits /\ counts /\ (Rule = "windowAnyData" \/ credit[e] < Window)
          THEN /\ clock' = [clock EXCEPT ![e] = 0]
               /\ credit' = [credit EXCEPT ![e] = Min(@ + i.n, Window)]
          ELSE UNCHANGED <<clock, credit>>
    /\ Pop(e)
    /\ UNCHANGED <<pending, sent, reported, took, told, lazy, held, stale, mode, slept, cutBy, air, left, frames, bye, stuck, opened, ahead, sign, since>>

(* A piece that does not end its frame is joined to the pieces before it. The
   one ahead of it in the room is never a whole frame that waits for the app,
   since that one's last piece would be at the head. "join" counts the piece
   now. "inbox" counts nothing until the app has the frame. *)
CanJoin(e) == Windowed /\ SeamReads(e) /\ stageQ[e] # <<>> /\ ~Head(stageQ[e]).last
Join(e) ==
    /\ CanJoin(e)
    /\ stageQ' = [stageQ EXCEPT ![e] = Tail(@)]
    /\ stage' = [stage EXCEPT ![e] = @ - 1]
    /\ took' = [took EXCEPT ![e] = IF Pieces = "join" THEN @ + 1 ELSE @]
    /\ UNCHANGED <<pipe, open, crossed, pending, sent, reported, told, lazy, clock, held, stale, mode, slept, cutBy, air, credit, left, frames, bye, stuck, opened, ahead, sign, since>>

TakeStage(e) ==
    /\ Windowed /\ CanTake(e) /\ ahead[e] = 0
    /\ ahead' = [ahead EXCEPT ![e] = Ahead]
    /\ LET i == Head(stageQ[e]) IN
       /\ stage' = [stage EXCEPT ![e] = @ - i.n]
       /\ took' = [took EXCEPT ![e] = @ + (IF Pieces = "inbox" THEN Size(Other(e)) ELSE i.n)]
    /\ stageQ' = [stageQ EXCEPT ![e] = Tail(@)]
    /\ lazy' = [lazy EXCEPT ![e] = 0]
    /\ UNCHANGED <<pipe, open, crossed, pending, sent, reported, told, clock, held, stale, mode, slept, cutBy, air, credit, left, frames, bye, stuck, opened, sign, since>>

(* The inbox is full of other peers' frames, and the app takes one of them.
   That is a sign for this link's far end, whose frame still waits. *)
TakeOther(e) ==
    /\ Windowed /\ CanTake(e) /\ ahead[e] > 0
    /\ ahead' = [ahead EXCEPT ![e] = @ - 1]
    /\ lazy' = [lazy EXCEPT ![e] = 0]
    /\ sign' = [sign EXCEPT ![e] = Repeat]
    /\ UNCHANGED <<pipe, open, crossed, pending, sent, reported, took, told, stage, clock, held, stale, mode, slept, cutBy, air, credit, left, frames, stageQ, bye, stuck, opened, since>>

(* A report says how much its sender has counted, in all. One that names more
   than was sent is a lie, and ends the link. With Repeat, the same count again
   shows progress too, while something is unreported. *)
TakeReport(e) ==
    /\ SeamReads(e) /\ HeadIs(e, "R")
    /\ LET n == Head(In(e)).n
           shows == n > reported[e] \/ (Repeat /\ n = reported[e] /\ Outstanding(e)) IN
       /\ Pop(e)
       /\ IF n > sent[e]
          THEN cutBy' = e /\ UNCHANGED <<reported, clock, credit>>
          ELSE /\ cutBy' = cutBy
               /\ reported' = [reported EXCEPT ![e] = Max(@, n)]
               /\ clock' = [clock EXCEPT ![e] = IF shows THEN 0 ELSE @]
               /\ credit' = [credit EXCEPT ![e] = IF shows THEN 0 ELSE @]
    /\ UNCHANGED <<pending, sent, took, told, stage, lazy, held, stale, mode, slept, air, left, frames, stageQ, bye, stuck, opened, ahead, sign, since>>

(* Something that is not data went out. If nothing else is owed to this end,
   its clock has nothing to wait for. *)
HandedOver(e) ==
    /\ clock' = [clock EXCEPT ![e] = IF HandClock /\ ~Outstanding(e) THEN 0 ELSE @]
    /\ credit' = [credit EXCEPT ![e] = IF HandClock /\ ~Outstanding(e) THEN 0 ELSE @]

CanReport(e) ==
    /\ Reports /\ (told[e] < took[e] \/ SignDue(e)) /\ CanPut(e) /\ MayReport(e)
    /\ IF Cut1 THEN SeamReads(e) ELSE Reads(e)
PutReport(e) ==
    /\ CanReport(e)
    /\ Put(e, R(took[e]))
    /\ told' = [told EXCEPT ![e] = took[e]]
    /\ sign' = [sign EXCEPT ![e] = FALSE]
    /\ since' = [since EXCEPT ![e] = 0]
    /\ HandedOver(e)
    /\ UNCHANGED <<pending, sent, reported, took, stage, lazy, held, stale, mode, slept, cutBy, air, left, frames, stageQ, bye, stuck, opened, ahead>>

Lie(e) ==
    /\ mode[e] = "liar" /\ CanPut(e) /\ told[e] <= sent[Other(e)]
    /\ \E n \in {told[e] + 1} \cup (IF Repeat THEN {told[e]} ELSE {}) :
           Put(e, R(n)) /\ told' = [told EXCEPT ![e] = n]
    /\ UNCHANGED <<pending, sent, reported, took, stage, lazy, clock, held, stale, mode, slept, cutBy, air, credit, left, frames, stageQ, bye, stuck, opened, ahead, sign, since>>

(* "a" retires the link, between two frames of its own. A goodbye says that
   its end will write no more data here. The end that reads one finishes the
   frame it has in hand and says its own. The link ends when both are read. *)
Retire ==
    /\ MayRetire /\ mode["a"] = "steady" /\ bye["a"] = "none" /\ ~pending["a"]
    /\ bye' = [bye EXCEPT !["a"] = "pending"]
    /\ UNCHANGED <<pipe, open, crossed, pending, sent, reported, took, told, stage, lazy, clock, held, stale, mode, slept, cutBy, air, credit, left, frames, stageQ, stuck, opened, ahead, sign, since>>
CanBye(e) == Awake(e) /\ bye[e] = "pending" /\ ~pending[e] /\ CanPut(e)
PutBye(e) ==
    /\ CanBye(e)
    /\ Put(e, G)
    /\ bye' = [bye EXCEPT ![e] = "sent"]
    /\ HandedOver(e)
    /\ UNCHANGED <<pending, sent, reported, took, told, stage, lazy, held, stale, mode, slept, cutBy, air, left, frames, stageQ, stuck, opened, ahead, sign, since>>
TakeBye(e) ==
    /\ SeamReads(e) /\ HeadIs(e, "G")
    /\ Pop(e)
    /\ cutBy' = IF bye[e] = "sent" \/ CloseOnBye THEN Closed ELSE cutBy
    /\ bye' = [bye EXCEPT ![e] = IF @ = "none" THEN "pending" ELSE @]
    /\ UNCHANGED <<pending, sent, reported, took, told, stage, lazy, clock, held, stale, mode, slept, air, credit, left, frames, stageQ, stuck, opened, ahead, sign, since>>

(* "b" has let the link in, and "a" learns of it. Like a report, that shows
   a far end that is alive. *)
OpenArrives ==
    /\ ~opened["a"] /\ mode["b"] = "steady"
    /\ opened' = [opened EXCEPT !["a"] = TRUE]
    /\ clock' = [clock EXCEPT !["a"] = 0]
    /\ UNCHANGED <<pipe, open, crossed, pending, sent, reported, took, told, stage, lazy, held, stale, mode, slept, cutBy, air, credit, left, frames, stageQ, bye, stuck, ahead, sign, since>>

Change(m) ==
    /\ m \in FarModes /\ mode["b"] = "steady"
    /\ mode' = [mode EXCEPT !["b"] = m]
    /\ UNCHANGED <<pipe, open, crossed, pending, sent, reported, took, told, stage, lazy, clock, held, stale, slept, cutBy, air, credit, left, frames, stageQ, bye, stuck, opened, ahead, sign, since>>

Sleep ==
    /\ MaySleep /\ mode["a"] = "steady" /\ ~slept["a"]
    /\ mode' = [mode EXCEPT !["a"] = "asleep"]
    /\ slept' = [slept EXCEPT !["a"] = TRUE]
    /\ UNCHANGED <<pipe, open, crossed, pending, sent, reported, took, told, stage, lazy, clock, held, stale, cutBy, air, credit, left, frames, stageQ, bye, stuck, opened, ahead, sign, since>>
(* It was away for longer than Bound. A clock read off the wall has run all
   that time. One counted in slices has one slice more. *)
Wake ==
    /\ mode["a"] = "asleep"
    /\ mode' = [mode EXCEPT !["a"] = "steady"]
    /\ clock' = [clock EXCEPT !["a"] =
                    IF ~Counting("a") THEN @ ELSE IF Slices THEN Min(@ + 1, Limit("a")) ELSE Limit("a")]
    /\ held' = [held EXCEPT !["b"] = 0]
    /\ stale' = [stale EXCEPT !["b"] = 0]
    /\ UNCHANGED <<pipe, open, crossed, pending, sent, reported, took, told, stage, lazy, slept, cutBy, air, credit, left, frames, stageQ, bye, stuck, opened, ahead, sign, since>>

(* The network carries one item of e's at a time, and each unit takes Net
   ticks. *)
Flying(e) == Net > 0 /\ crossed[e] < Len(pipe[e])
Due(e) == Flying(e) /\ air[e] >= Net * Units(pipe[e][crossed[e] + 1])
Cross(e) ==
    /\ Due(e)
    /\ crossed' = [crossed EXCEPT ![e] = @ + 1]
    /\ air' = [air EXCEPT ![e] = 0]
    /\ UNCHANGED <<pipe, open, pending, sent, reported, took, told, stage, lazy, clock, held, stale, mode, slept, cutBy, credit, left, frames, stageQ, bye, stuck, opened, ahead, sign, since>>

(* What a seam does by itself, before time moves on. *)
Busy(e) ==
    /\ Awake(e)
    /\ \/ SeamReads(e) /\ (HeadIs(e, "R") \/ HeadIs(e, "G"))
       \/ CanMove(e)
       \/ CanJoin(e)
       \/ Writes(e) /\ pending[e] /\ Acceptable(e)
       \/ CanReport(e) /\ AtOnce(e)
       \/ CanBye(e)
       \/ CanTake(e) /\ lazy[e] >= Period

(* A clock that runs out cuts the link, once everything that could happen at
   that instant has. So a report that arrives just in time counts. *)
Cut(e) ==
    /\ Awake(e) /\ clock[e] >= Limit(e)
    /\ \A f \in Ends : ~Busy(f) /\ ~Due(f)
    /\ cutBy' = e
    /\ UNCHANGED <<pipe, open, crossed, pending, sent, reported, took, told, stage, lazy, clock, held, stale, mode, slept, air, credit, left, frames, stageQ, bye, stuck, opened, ahead, sign, since>>

Urgent(e) == Busy(e) \/ (Awake(e) /\ clock[e] >= Limit(e))

Tick ==
    /\ \A e \in Ends : ~Urgent(e) /\ ~Due(e)
    /\ air' = [e \in Ends |-> IF Flying(e) THEN air[e] + 1 ELSE 0]
    /\ lazy' = [e \in Ends |-> IF CanTake(e) THEN lazy[e] + 1 ELSE 0]
    /\ since' = [e \in Ends |-> IF Repeat THEN Min(since[e] + 1, Gap) ELSE 0]
    /\ clock' = [e \in Ends |-> IF Awake(e) /\ Counting(e) THEN clock[e] + 1 ELSE clock[e]]
    /\ held' = [e \in Ends |->
                   IF mode[e] = "steady" /\ pending[e] /\ ~Acceptable(e) /\ mode[Other(e)] # "steady"
                   THEN Min(held[e] + 1, HeldCap) ELSE held[e]]
    /\ stale' = [e \in Ends |->
                    IF mode[e] = "steady" /\ Outstanding(e) /\ mode[Other(e)] \in {"stopped", "asleep"}
                    THEN Min(stale[e] + 1, HeldCap) ELSE stale[e]]
    /\ stuck' = [e \in Ends |->
                    IF mode[e] = "steady" /\ Refused(e) /\ mode[Other(e)] # "steady"
                    THEN Min(stuck[e] + 1, HeldCap) ELSE stuck[e]]
    /\ UNCHANGED <<pipe, open, crossed, pending, sent, reported, took, told, stage, mode, slept, cutBy, credit, left, frames, stageQ, bye, opened, ahead, sign>>

Next ==
    /\ cutBy = None
    /\ \/ \E e \in Ends : \/ Offer(e) \/ Accept(e) \/ TakeData(e) \/ MoveData(e) \/ Join(e) \/ TakeStage(e) \/ TakeOther(e)
                          \/ TakeReport(e) \/ PutReport(e) \/ Lie(e) \/ Cut(e) \/ Cross(e)
                          \/ PutBye(e) \/ TakeBye(e)
       \/ \E m \in FarModes : Change(m)
       \/ Sleep \/ Wake \/ Retire \/ OpenArrives \/ Tick
    \* Last, since it reads what the step has made of took and told.
    /\ quick' = [e \in Ends |->
                    IF told'[e] = took'[e] THEN FALSE
                    ELSE IF took'[e] > took[e] THEN quick[e] \/ since[e] >= 1
                    ELSE quick[e]]

Spec == Init /\ [][Next]_vars

(* A peer whose end keeps reading is never let go for being slow, and neither
   is one that has said goodbye. An end that was suspended for longer than
   Bound had stopped, and may be let go. *)
SlowIsKept ==
    cutBy \in Ends =>
        \/ mode[cutBy] # "steady"
        \/ mode[Other(cutBy)] # "steady"
        \/ slept[Other(cutBy)]

(* A sender is held up by an end that no longer reads for so long, and no
   longer. A third peer waits for this sender and for nothing else. *)
HeldForBound == \A e \in Ends : held[e] <= Bound + Period
(* ... or for that, and the time the sender's own app takes to read what the
   far end had sent it. *)
HeldForBacklog == \A e \in Ends : held[e] <= Bound + Period * (Cap + 1)
(* ... or for one Bound for each unit of a window, and one more. *)
HeldForWindow == \A e \in Ends : held[e] <= Bound * (Window + 1) + Period
(* ... or for one Bound for each frame the transport and the window hold. *)
HeldForBuffers == \A e \in Ends : held[e] <= Bound * (Cap + Window + 2)

(* A frozen end that has not reported everything is let go, whether or not
   anybody waits for it. *)
NoticedInBound == \A e \in Ends : stale[e] <= Bound + Period

(* ... or soon after, where reports were on their way when it froze. *)
NoticedSoon == \A e \in Ends : stale[e] <= Bound + Period + Net * Cap

(* A goodbye or a report that the transport will not take waits no longer
   than data would. *)
HandoverInBound == \A e \in Ends : stuck[e] <= Bound + Period

(* A link that both goodbyes have closed left no frame of either end unsent. *)
ClosedClean == cutBy = Closed => \A e \in Ends : ~pending[e]

(* With a window, a report is never behind data that nobody reads. *)
ReaderIsFree ==
    Windowed => \A e \in Ends : (SeamReads(e) /\ HeadIs(e, "D")) => CanMove(e)

(* Controls. Each must be VIOLATED, to show that the search gets there. *)
NeverCut == cutBy \notin Ends
NeverClosed == cutBy # Closed
NeverFull == \A e \in Ends : Len(pipe[e]) < Cap
NeverBothFull == \E e \in Ends : Len(pipe[e]) < Cap
NeverAllHeard == ~(\A e \in Ends : took[e] = Sends(Other(e)) * Size(Other(e)) /\ reported[e] = sent[e])
NeverWoke == ~(slept["a"] /\ mode["a"] = "steady")
NeverRepeated == ~(\E e \in Ends : HeadIs(e, "R") /\ Head(In(e)).n = reported[e] /\ Outstanding(e))
NeverStuck == \A e \in Ends : stuck[e] = 0
=============================================================================
