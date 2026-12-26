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

   Simplifications, each of which gives the timer more chances to be wrong
   or the far end more ways to hold a sender up:
   - frames have no size, so a large frame is not modelled;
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
          Slices     \* a clock counts in slices, so a suspension adds one at most

VARIABLES pipe, open, pending, sent, reported, took, told, stage,
          lazy, clock, held, stale, mode, slept, cutBy, crossed, air, credit
vars == <<pipe, open, pending, sent, reported, took, told, stage,
          lazy, clock, held, stale, mode, slept, cutBy, crossed, air, credit>>

Ends == {"a", "b"}
None == "none"
Other(e) == IF e = "a" THEN "b" ELSE "a"
Sends(e) == IF e = "a" THEN SendsA ELSE SendsB
Min(x, y) == IF x < y THEN x ELSE y
Max(x, y) == IF x > y THEN x ELSE y
Windowed == Rule \in {"window", "windowWaits", "windowCredit", "windowAnyData"}
Credits == Rule \in {"windowCredit", "windowAnyData"}
Reports == Rule # "today"
(* The longest hold any property speaks of, so that `held` stays finite. *)
HeldCap == Bound * (Cap + Window + 2) + 1

D == [t |-> "D", n |-> 0]
R(n) == [t |-> "R", n |-> n]

(* "stopped": the process is frozen. "asleep": the same, and it wakes.
   "deaf": the app sends and no longer takes what arrives.
   "liar": it reads nothing, and reports that it has. *)
Awake(e) == mode[e] \notin {"stopped", "asleep"}
Reads(e) == mode[e] = "steady"
Writes(e) == mode[e] \in {"steady", "deaf"}
In(e) == pipe[Other(e)]
(* How much of what e wrote has crossed, and can be read. *)
Arrived(e) == IF Net = 0 THEN Len(pipe[e]) ELSE crossed[e]
HeadIs(e, t) == Arrived(Other(e)) > 0 /\ Head(In(e)).t = t

CanPut(e) == open[e] /\ Len(pipe[e]) < Cap
(* With a window, a sender also waits while Window frames are unreported. *)
Acceptable(e) == CanPut(e) /\ (Windowed => sent[e] - reported[e] < Window)
Outstanding(e) == sent[e] + (IF pending[e] THEN 1 ELSE 0) > reported[e]

(* When e's stall clock runs. *)
Counting(e) ==
    CASE Rule = "today" -> pending[e] /\ ~CanPut(e)
      [] Rule \in {"report", "inline", "window", "windowCredit", "windowAnyData"} -> Outstanding(e)
      [] Rule = "standstill" -> Outstanding(e) /\ In(e) = <<>>
      [] Rule = "windowWaits" -> pending[e] /\ ~Acceptable(e)

(* Whether e's app has a frame it could take now. Under "inline" the reader
   writes its own report, and takes nothing more until that is out. *)
CanTake(e) ==
    /\ Reads(e)
    /\ IF Windowed THEN stage[e] > 0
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

(* The app hands the seam a frame. *)
Offer(e) ==
    /\ Writes(e) /\ ~pending[e] /\ sent[e] < Sends(e)
    /\ pending' = [pending EXCEPT ![e] = TRUE]
    /\ UNCHANGED <<pipe, open, crossed, sent, reported, took, told, stage, lazy, clock, held, stale, mode, slept, cutBy, air, credit>>

(* The transport takes it. *)
Accept(e) ==
    /\ Writes(e) /\ pending[e] /\ Acceptable(e)
    /\ Put(e, D)
    /\ sent' = [sent EXCEPT ![e] = @ + 1]
    /\ pending' = [pending EXCEPT ![e] = FALSE]
    /\ clock' = [clock EXCEPT ![e] = IF Rule \in {"today", "windowWaits"} \/ ~Outstanding(e) THEN 0 ELSE @]
    /\ credit' = [credit EXCEPT ![e] = IF ~Outstanding(e) THEN 0 ELSE @]
    /\ UNCHANGED <<reported, took, told, stage, lazy, held, stale, mode, slept, cutBy, air>>

(* Without a window, the app takes a frame straight from the link. *)
TakeData(e) ==
    /\ ~Windowed /\ CanTake(e)
    /\ Pop(e)
    /\ took' = [took EXCEPT ![e] = @ + 1]
    /\ lazy' = [lazy EXCEPT ![e] = 0]
    /\ UNCHANGED <<pending, sent, reported, told, stage, clock, held, stale, mode, slept, cutBy, air, credit>>

(* With one, the seam reads the link into room it has promised, and the app
   takes from there. *)
MoveData(e) ==
    /\ Windowed /\ Awake(e) /\ mode[e] # "liar" /\ HeadIs(e, "D") /\ stage[e] < Window
    /\ Pop(e)
    /\ stage' = [stage EXCEPT ![e] = @ + 1]
    /\ IF Credits /\ Outstanding(e) /\ (Rule = "windowAnyData" \/ credit[e] < Window)
       THEN /\ clock' = [clock EXCEPT ![e] = 0]
            /\ credit' = [credit EXCEPT ![e] = Min(@ + 1, Window)]
       ELSE UNCHANGED <<clock, credit>>
    /\ UNCHANGED <<pending, sent, reported, took, told, lazy, held, stale, mode, slept, cutBy, air>>
TakeStage(e) ==
    /\ Windowed /\ CanTake(e)
    /\ stage' = [stage EXCEPT ![e] = @ - 1]
    /\ took' = [took EXCEPT ![e] = @ + 1]
    /\ lazy' = [lazy EXCEPT ![e] = 0]
    /\ UNCHANGED <<pipe, open, crossed, pending, sent, reported, told, clock, held, stale, mode, slept, cutBy, air, credit>>

(* A report says how many frames its sender has taken, in all. One that
   names more than was sent is a lie, and ends the link. *)
TakeReport(e) ==
    /\ Awake(e) /\ mode[e] # "liar" /\ HeadIs(e, "R")
    /\ LET n == Head(In(e)).n IN
       /\ Pop(e)
       /\ IF n > sent[e]
          THEN cutBy' = e /\ UNCHANGED <<reported, clock, credit>>
          ELSE /\ cutBy' = cutBy
               /\ reported' = [reported EXCEPT ![e] = Max(@, n)]
               /\ clock' = [clock EXCEPT ![e] = IF n > reported[e] THEN 0 ELSE @]
               /\ credit' = [credit EXCEPT ![e] = IF n > reported[e] THEN 0 ELSE @]
    /\ UNCHANGED <<pending, sent, took, told, stage, lazy, held, stale, mode, slept, air>>

PutReport(e) ==
    /\ Reports /\ Reads(e) /\ told[e] < took[e] /\ CanPut(e)
    /\ Put(e, R(took[e]))
    /\ told' = [told EXCEPT ![e] = took[e]]
    /\ UNCHANGED <<pending, sent, reported, took, stage, lazy, clock, held, stale, mode, slept, cutBy, air, credit>>

Lie(e) ==
    /\ mode[e] = "liar" /\ CanPut(e) /\ told[e] <= sent[Other(e)]
    /\ Put(e, R(told[e] + 1))
    /\ told' = [told EXCEPT ![e] = @ + 1]
    /\ UNCHANGED <<pending, sent, reported, took, stage, lazy, clock, held, stale, mode, slept, cutBy, air, credit>>

Change(m) ==
    /\ m \in FarModes /\ mode["b"] = "steady"
    /\ mode' = [mode EXCEPT !["b"] = m]
    /\ UNCHANGED <<pipe, open, crossed, pending, sent, reported, took, told, stage, lazy, clock, held, stale, slept, cutBy, air, credit>>

Sleep ==
    /\ MaySleep /\ mode["a"] = "steady" /\ ~slept["a"]
    /\ mode' = [mode EXCEPT !["a"] = "asleep"]
    /\ slept' = [slept EXCEPT !["a"] = TRUE]
    /\ UNCHANGED <<pipe, open, crossed, pending, sent, reported, took, told, stage, lazy, clock, held, stale, cutBy, air, credit>>
(* It was away for longer than Bound. A clock read off the wall has run all
   that time. One counted in slices has one slice more. *)
Wake ==
    /\ mode["a"] = "asleep"
    /\ mode' = [mode EXCEPT !["a"] = "steady"]
    /\ clock' = [clock EXCEPT !["a"] =
                    IF ~Counting("a") THEN @ ELSE IF Slices THEN Min(@ + 1, Bound) ELSE Bound]
    /\ held' = [held EXCEPT !["b"] = 0]
    /\ stale' = [stale EXCEPT !["b"] = 0]
    /\ UNCHANGED <<pipe, open, crossed, pending, sent, reported, took, told, stage, lazy, slept, cutBy, air, credit>>

(* The network carries one frame of e's at a time, and each takes Net ticks. *)
Due(e) == Net > 0 /\ crossed[e] < Len(pipe[e]) /\ air[e] >= Net
Cross(e) ==
    /\ Due(e)
    /\ crossed' = [crossed EXCEPT ![e] = @ + 1]
    /\ air' = [air EXCEPT ![e] = 0]
    /\ UNCHANGED <<pipe, open, pending, sent, reported, took, told, stage, lazy, clock, held, stale, mode, slept, cutBy, credit>>

(* What a seam does by itself, before time moves on. *)
Busy(e) ==
    /\ Awake(e)
    /\ \/ mode[e] # "liar" /\ HeadIs(e, "R")
       \/ Windowed /\ mode[e] # "liar" /\ HeadIs(e, "D") /\ stage[e] < Window
       \/ Writes(e) /\ pending[e] /\ Acceptable(e)
       \/ Reports /\ Reads(e) /\ told[e] < took[e] /\ CanPut(e)
       \/ CanTake(e) /\ lazy[e] >= Period

(* A clock that runs out cuts the link, once everything that could happen at
   that instant has. So a report that arrives just in time counts. *)
Cut(e) ==
    /\ Awake(e) /\ clock[e] >= Bound
    /\ \A f \in Ends : ~Busy(f) /\ ~Due(f)
    /\ cutBy' = e
    /\ UNCHANGED <<pipe, open, crossed, pending, sent, reported, took, told, stage, lazy, clock, held, stale, mode, slept, air, credit>>

Urgent(e) == Busy(e) \/ (Awake(e) /\ clock[e] >= Bound)

Tick ==
    /\ \A e \in Ends : ~Urgent(e) /\ ~Due(e)
    /\ air' = [e \in Ends |-> IF Net > 0 /\ crossed[e] < Len(pipe[e]) THEN air[e] + 1 ELSE 0]
    /\ lazy' = [e \in Ends |-> IF CanTake(e) THEN lazy[e] + 1 ELSE 0]
    /\ clock' = [e \in Ends |-> IF Awake(e) /\ Counting(e) THEN clock[e] + 1 ELSE clock[e]]
    /\ held' = [e \in Ends |->
                   IF mode[e] = "steady" /\ pending[e] /\ ~Acceptable(e) /\ mode[Other(e)] # "steady"
                   THEN Min(held[e] + 1, HeldCap) ELSE held[e]]
    /\ stale' = [e \in Ends |->
                    IF mode[e] = "steady" /\ Outstanding(e) /\ mode[Other(e)] \in {"stopped", "asleep"}
                    THEN Min(stale[e] + 1, HeldCap) ELSE stale[e]]
    /\ UNCHANGED <<pipe, open, crossed, pending, sent, reported, took, told, stage, mode, slept, cutBy, credit>>

Next ==
    /\ cutBy = None
    /\ \/ \E e \in Ends : \/ Offer(e) \/ Accept(e) \/ TakeData(e) \/ MoveData(e) \/ TakeStage(e)
                          \/ TakeReport(e) \/ PutReport(e) \/ Lie(e) \/ Cut(e) \/ Cross(e)
       \/ \E m \in FarModes : Change(m)
       \/ Sleep \/ Wake \/ Tick

Spec == Init /\ [][Next]_vars

(* A peer whose end keeps reading is never let go for being slow. An end that
   was suspended for longer than Bound had stopped, and may be let go. *)
SlowIsKept ==
    cutBy # None =>
        \/ mode[cutBy] # "steady"
        \/ mode[Other(cutBy)] # "steady"
        \/ slept[Other(cutBy)]

(* A sender is held up by an end that no longer reads for so long, and no
   longer. A third peer waits for this sender and for nothing else. *)
HeldForBound == \A e \in Ends : held[e] <= Bound + Period
(* ... or for that, and the time the sender's own app takes to read what the
   far end had sent it. *)
HeldForBacklog == \A e \in Ends : held[e] <= Bound + Period * (Cap + 1)
(* ... or for one Bound for each frame of a window, and one more. *)
HeldForWindow == \A e \in Ends : held[e] <= Bound * (Window + 1) + Period
(* ... or for one Bound for each frame the transport and the window hold. *)
HeldForBuffers == \A e \in Ends : held[e] <= Bound * (Cap + Window + 2)

(* A frozen end that has not reported everything is let go, whether or not
   anybody waits for it. *)
NoticedInBound == \A e \in Ends : stale[e] <= Bound + Period

(* With a window, a report is never behind data that nobody reads. *)
ReaderIsFree ==
    Windowed => \A e \in Ends :
        (Awake(e) /\ mode[e] # "liar" /\ HeadIs(e, "D")) => stage[e] < Window

(* Controls. Each must be VIOLATED, to show that the search gets there. *)
NeverCut == cutBy = None
NeverFull == \A e \in Ends : Len(pipe[e]) < Cap
NeverBothFull == \E e \in Ends : Len(pipe[e]) < Cap
NeverAllHeard == ~(\A e \in Ends : took[e] = Sends(Other(e)) /\ reported[e] = sent[e])
NeverWoke == ~(slept["a"] /\ mode["a"] = "steady")
=============================================================================
