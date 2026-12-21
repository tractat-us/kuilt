---------------------------- MODULE NwLinkOrder ----------------------------
(* The order of what NwSeam writes on a link. README.md says which function each action stands for, how to
   run this, and what it leaves out.
   Two peers, two links between them (both dialled). Each peer runs three coroutines, as NwSeam does:
   the opened loop (sends our hello), the bytes loop (reads every link), and one app coroutine that
   sends one message and reads what arrives. A goodbye that waited for that message has a coroutine of
   its own. Link 1 has the smaller nonce, so it is always the winner and link 2 the one to retire.
   The link's far end is reliable and ordered; nothing here fails or redials.                       *)
EXTENDS Naturals, Sequences, FiniteSets
CONSTANTS
  HelloFix,     \* "asBuilt" (before #4369) | "gateSends" | "demuxWaits" | "claimNoWait" | "helloFirst" (shipped)
  ByeFix,       \* "asBuilt" | "noPreempt" (assume route and write are one step)
                \* | "neverOnWriting" | "laterCloses" | "firstCloses" (shipped)
  OpenedLossy,  \* the peers that may miss an opened event (RealNwApi reports it with tryEmit)
  Fillers       \* how many times the opened loop must first hand an item to the bounded stage
Peers == {"a", "b"}
Links == {1, 2}
Other(p) == IF p = "a" THEN "b" ELSE "a"
VARIABLES opn, evq, opc, dpc, apc, gpc, hs, res, live, win, drn, stage, wire, fill, got, inflight, bye, theirs, badOrder, lost, cut, dropped
vars == <<opn, evq, opc, dpc, apc, gpc, hs, res, live, win, drn, stage, wire, fill, got, inflight, bye, theirs, badOrder, lost, cut, dropped>>
noBye == <<gpc, bye, theirs, cut>>  \* what only the goodbye's steps change
Idle == [st |-> "idle", l |-> 0]
At(s, l) == [st |-> s, l |-> l]
Init ==
  /\ opn = [p \in Peers |-> {}]            /\ evq = [p \in Peers |-> <<>>]
  /\ opc = [p \in Peers |-> Idle]          /\ dpc = [p \in Peers |-> Idle]
  /\ apc = [p \in Peers |-> Idle]          /\ gpc = [p \in Peers |-> "idle"]
  /\ hs = [p \in Peers |-> [l \in Links |-> "none"]]
  /\ res = [p \in Peers |-> {}]            /\ live = [p \in Peers |-> Links]
  /\ win = [p \in Peers |-> 0]             /\ drn = [p \in Peers |-> {}]
  /\ stage = [p \in Peers |-> <<>>]        /\ wire = [p \in Peers |-> [l \in Links |-> <<>>]]
  /\ fill = [p \in Peers |-> Fillers]      /\ got = [p \in Peers |-> FALSE]
  /\ inflight = [p \in Peers |-> 0]        /\ bye = [p \in Peers |-> "notDue"]
  /\ theirs = [p \in Peers |-> "notCome"]  /\ cut = {}
  /\ badOrder = FALSE /\ lost = FALSE      /\ dropped = [p \in Peers |-> {}]
Put(p, l, f) == [wire EXCEPT ![Other(p)][l] = Append(@, f)]
Drop(p, l) == live' = [live EXCEPT ![p] = @ \ {l}]
\* Did p's message reach the far end's queue and stay there unread? A close now could destroy it.
Unread(p, l) == \E i \in 1..Len(wire[Other(p)][l]) : wire[Other(p)][l][i] = "data"

\* ---- the binding: the link opens at p, and only then are its bytes read
Open(p, l) ==
  /\ l \notin opn[p]
  /\ opn' = [opn EXCEPT ![p] = @ \cup {l}]
  /\ \/ evq' = [evq EXCEPT ![p] = Append(@, l)] /\ UNCHANGED dropped
     \/ p \in OpenedLossy /\ l \notin dropped[Other(p)] /\ dropped' = [dropped EXCEPT ![p] = @ \cup {l}] /\ UNCHANGED evq
  /\ UNCHANGED <<opc, dpc, apc, hs, res, live, win, drn, stage, wire, fill, got, inflight, badOrder, lost>> /\ UNCHANGED noBye

\* ---- the opened loop
\* reconcileStates -> removeByConn -> settleDrain can wait for room on the delivery stage
OFill(p) ==
  /\ \/ /\ opc[p].st = "idle" /\ fill[p] > 0 /\ evq[p] # <<>>
        /\ opc' = [opc EXCEPT ![p] = At("fill", 0)] /\ fill' = [fill EXCEPT ![p] = @ - 1] /\ UNCHANGED stage
     \/ /\ opc[p].st = "fill" /\ stage[p] = <<>>
        /\ stage' = [stage EXCEPT ![p] = <<"fill">>] /\ opc' = [opc EXCEPT ![p] = Idle] /\ UNCHANGED fill
  /\ UNCHANGED <<opn, evq, dpc, apc, hs, res, live, win, drn, wire, got, inflight, badOrder, lost, dropped>> /\ UNCHANGED noBye
OTake(p) ==
  /\ opc[p].st = "idle" /\ evq[p] # <<>>
  /\ LET l == Head(evq[p]) IN
     /\ evq' = [evq EXCEPT ![p] = Tail(@)]
     /\ IF hs[p][l] = "none"
        THEN hs' = [hs EXCEPT ![p][l] = "claimed"] /\ opc' = [opc EXCEPT ![p] = At("send", l)]
        ELSE UNCHANGED <<hs, opc>>
  /\ UNCHANGED <<opn, dpc, apc, res, live, win, drn, stage, wire, fill, got, inflight, badOrder, lost, dropped>> /\ UNCHANGED noBye
OSend(p) ==
  /\ opc[p].st = "send"
  /\ LET l == opc[p].l IN
     /\ wire' = IF l \in live[p] THEN Put(p, l, "hello") ELSE wire
     /\ hs' = [hs EXCEPT ![p][l] = "sent"]
  /\ opc' = [opc EXCEPT ![p] = Idle]
  /\ UNCHANGED <<opn, evq, dpc, apc, res, live, win, drn, stage, fill, got, inflight, badOrder, lost, dropped>> /\ UNCHANGED noBye

\* ---- the bytes loop, one frame at a time over every link
DTake(p, l) ==
  /\ dpc[p].st = "idle" /\ l \in opn[p] /\ wire[p][l] # <<>>
  /\ LET f == Head(wire[p][l])
         rest == [wire EXCEPT ![p][l] = Tail(@)]
     IN
     IF l \notin live[p]
     THEN \* tombstoned: late bytes are dropped
          /\ wire' = rest /\ lost' = (lost \/ f = "data")
          /\ UNCHANGED <<dpc, live, win, drn, badOrder>>
     ELSE CASE f = "hello" ->
              /\ wire' = rest /\ dpc' = [dpc EXCEPT ![p] = At("hello", l)]
              /\ UNCHANGED <<live, win, drn, badOrder, lost>>
          [] f = "data" /\ l \in res[p] ->
              /\ wire' = rest /\ dpc' = [dpc EXCEPT ![p] = At("stage", l)]
              /\ UNCHANGED <<live, win, drn, badOrder, lost>>
          [] f = "data" /\ l \notin res[p] ->
              /\ wire' = [rest EXCEPT ![Other(p)][l] = Append(@, "close")] /\ Drop(p, l)
              /\ badOrder' = TRUE /\ lost' = TRUE /\ UNCHANGED <<dpc, win, drn>>
          [] f = "bye" ->
              LET when == CASE bye[p] \in {"notDue", "owed"} -> "before" [] bye[p] = "writing" -> "crossed" [] OTHER -> "after"
                  closes == IF ByeFix \in {"asBuilt", "noPreempt"} THEN l \in drn[p] ELSE bye[p] = "written"
              IN /\ theirs' = [theirs EXCEPT ![p] = when] /\ badOrder' = (badOrder \/ l \notin res[p])
                 /\ IF closes  \* endDrain: disconnect
                    THEN /\ wire' = [rest EXCEPT ![Other(p)][l] = Append(@, "close")] /\ Drop(p, l)
                         /\ drn' = [drn EXCEPT ![p] = @ \ {l}] /\ cut' = cut \cup (IF Unread(p, l) THEN {when} ELSE {})
                    ELSE wire' = rest /\ UNCHANGED <<live, drn, cut>>
                 /\ UNCHANGED <<dpc, win, lost>>
          [] f = "close" ->
              /\ wire' = rest /\ Drop(p, l) /\ drn' = [drn EXCEPT ![p] = @ \ {l}]
              /\ win' = IF win[p] = l THEN [win EXCEPT ![p] = 0] ELSE win
              /\ UNCHANGED <<dpc, badOrder, lost>>
  /\ UNCHANGED <<opn, evq, opc, apc, gpc, hs, res, stage, fill, got, inflight, bye, dropped>>
  /\ IF l \in live[p] /\ Head(wire[p][l]) = "bye" THEN TRUE ELSE UNCHANGED <<theirs, cut>>
\* A remote hello is in hand. What must be true of our own before this link is published?
DHello(p) ==
  /\ dpc[p].st = "hello"
  /\ LET l == dpc[p].l IN
     CASE HelloFix \in {"asBuilt", "gateSends"} ->
            dpc' = [dpc EXCEPT ![p] = At("resolve", l)] /\ UNCHANGED <<hs, wire>>
       [] HelloFix = "demuxWaits" ->
            hs[p][l] = "sent" /\ dpc' = [dpc EXCEPT ![p] = At("resolve", l)] /\ UNCHANGED <<hs, wire>>
       [] HelloFix \in {"helloFirst", "claimNoWait"} ->
            IF hs[p][l] = "none"
            THEN hs' = [hs EXCEPT ![p][l] = "claimed"] /\ dpc' = [dpc EXCEPT ![p] = At("ownhello", l)] /\ UNCHANGED wire
            ELSE /\ HelloFix = "claimNoWait" \/ hs[p][l] = "sent"
                 /\ dpc' = [dpc EXCEPT ![p] = At("resolve", l)] /\ UNCHANGED <<hs, wire>>
  /\ UNCHANGED <<opn, evq, opc, apc, res, live, win, drn, stage, fill, got, inflight, badOrder, lost, dropped>> /\ UNCHANGED noBye
DOwnHello(p) ==
  /\ dpc[p].st = "ownhello"
  /\ LET l == dpc[p].l IN
     /\ wire' = Put(p, l, "hello") /\ hs' = [hs EXCEPT ![p][l] = "sent"]
     /\ dpc' = [dpc EXCEPT ![p] = At("resolve", l)]
  /\ UNCHANGED <<opn, evq, opc, apc, res, live, win, drn, stage, fill, got, inflight, badOrder, lost, dropped>> /\ UNCHANGED noBye
DResolve(p) ==
  /\ dpc[p].st = "resolve" /\ (ByeFix = "noPreempt" => inflight[p] = 0)
  /\ LET l == dpc[p].l
         loser == IF l < win[p] THEN win[p] ELSE l IN
     /\ res' = [res EXCEPT ![p] = @ \cup {l}]
     /\ IF win[p] = 0
        THEN win' = [win EXCEPT ![p] = l] /\ dpc' = [dpc EXCEPT ![p] = Idle] /\ UNCHANGED drn
        ELSE /\ win' = [win EXCEPT ![p] = IF l < win[p] THEN l ELSE win[p]]
             /\ drn' = [drn EXCEPT ![p] = @ \cup {loser}]
             /\ dpc' = [dpc EXCEPT ![p] = At("bye", loser)]
  /\ UNCHANGED <<opn, evq, opc, apc, hs, live, stage, wire, fill, got, inflight, badOrder, lost, dropped>> /\ UNCHANGED noBye
DRetire(p) ==  \* no send will choose this link again: who writes the goodbye?
  /\ dpc[p].st = "bye"
  /\ IF ByeFix \notin {"asBuilt", "noPreempt"} /\ inflight[p] = dpc[p].l
     THEN bye' = [bye EXCEPT ![p] = "owed"] /\ dpc' = [dpc EXCEPT ![p] = Idle]
     ELSE bye' = [bye EXCEPT ![p] = "writing"] /\ dpc' = [dpc EXCEPT ![p] = At("byeWrite", dpc[p].l)]
  /\ UNCHANGED <<opn, evq, opc, apc, gpc, hs, res, live, win, drn, stage, wire, fill, got, inflight, theirs, badOrder, lost, cut, dropped>>

\* ---- the goodbye itself, in two steps: on the link, then recorded as written
WriteBye(p, l) ==
  /\ HelloFix = "gateSends" => hs[p][l] = "sent"
  /\ wire' = IF l \in live[p] THEN Put(p, l, "bye") ELSE wire
RecordBye(p, l) ==
  /\ bye' = [bye EXCEPT ![p] = "written"]
  /\ LET closes == \/ ByeFix = "firstCloses" /\ theirs[p] = "crossed"
                   \/ ByeFix = "laterCloses" /\ theirs[p] # "notCome" IN
     IF closes /\ l \in live[p]
     THEN /\ wire' = Put(p, l, "close") /\ Drop(p, l) /\ drn' = [drn EXCEPT ![p] = @ \ {l}]
          /\ cut' = cut \cup (IF Unread(p, l) THEN {theirs[p]} ELSE {})
     ELSE UNCHANGED <<wire, live, drn, cut>>
DByeWrite(p) ==
  /\ dpc[p].st = "byeWrite" /\ WriteBye(p, dpc[p].l) /\ dpc' = [dpc EXCEPT ![p] = At("byeRecord", dpc[p].l)]
  /\ UNCHANGED <<opn, evq, opc, apc, gpc, hs, res, live, win, drn, stage, fill, got, inflight, bye, theirs, badOrder, lost, cut, dropped>>
DByeRecord(p) ==
  /\ dpc[p].st = "byeRecord" /\ RecordBye(p, dpc[p].l) /\ dpc' = [dpc EXCEPT ![p] = Idle]
  /\ UNCHANGED <<opn, evq, opc, apc, gpc, hs, res, win, stage, fill, got, inflight, theirs, badOrder, lost, dropped>>
GWrite(p) ==
  /\ gpc[p] = "write" /\ WriteBye(p, 2) /\ gpc' = [gpc EXCEPT ![p] = "record"]
  /\ UNCHANGED <<opn, evq, opc, dpc, apc, hs, res, live, win, drn, stage, fill, got, inflight, bye, theirs, badOrder, lost, cut, dropped>>
GRecord(p) ==
  /\ gpc[p] = "record" /\ RecordBye(p, 2) /\ gpc' = [gpc EXCEPT ![p] = "idle"]
  /\ UNCHANGED <<opn, evq, opc, dpc, apc, hs, res, win, stage, fill, got, inflight, theirs, badOrder, lost, dropped>>
DStage(p) ==
  /\ dpc[p].st = "stage" /\ stage[p] = <<>>
  /\ stage' = [stage EXCEPT ![p] = <<"data">>] /\ dpc' = [dpc EXCEPT ![p] = Idle]
  /\ UNCHANGED <<opn, evq, opc, apc, hs, res, live, win, drn, wire, fill, got, inflight, badOrder, lost, dropped>> /\ UNCHANGED noBye

\* ---- the app: one coroutine, so it reads nothing while a send is suspended
ARoute(p) == \* sendTo picks the link under the lock ...
  /\ apc[p].st = "idle" /\ win[p] # 0
  /\ apc' = [apc EXCEPT ![p] = At("send", win[p])] /\ inflight' = [inflight EXCEPT ![p] = win[p]]
  /\ UNCHANGED <<opn, evq, opc, dpc, hs, res, live, win, drn, stage, wire, fill, got, badOrder, lost, dropped>> /\ UNCHANGED noBye
AWrite(p) == \* ... writes to it outside the lock ...
  /\ apc[p].st = "send"
  /\ LET l == apc[p].l IN
     /\ HelloFix = "gateSends" => hs[p][l] = "sent"
     /\ IF l \in live[p] THEN wire' = Put(p, l, "data") /\ UNCHANGED lost ELSE lost' = TRUE /\ UNCHANGED wire
     /\ apc' = [apc EXCEPT ![p] = At("end", l)]
  /\ UNCHANGED <<opn, evq, opc, dpc, hs, res, live, win, drn, stage, fill, got, inflight, badOrder, dropped>> /\ UNCHANGED noBye
AEnd(p) ==   \* ... and says that it has finished, taking on the goodbye if one is owed
  /\ apc[p].st = "end" /\ inflight' = [inflight EXCEPT ![p] = 0] /\ apc' = [apc EXCEPT ![p] = At("sent", 0)]
  /\ IF bye[p] = "owed"
     THEN bye' = [bye EXCEPT ![p] = "writing"] /\ gpc' = [gpc EXCEPT ![p] = "write"]
     ELSE UNCHANGED <<bye, gpc>>
  /\ UNCHANGED <<opn, evq, opc, dpc, hs, res, live, win, drn, stage, wire, fill, got, theirs, badOrder, lost, cut, dropped>>
ARead(p) ==
  /\ apc[p].st \notin {"send", "end"} /\ stage[p] # <<>>
  /\ got' = [got EXCEPT ![p] = @ \/ Head(stage[p]) = "data"] /\ stage' = [stage EXCEPT ![p] = <<>>]
  /\ UNCHANGED <<opn, evq, opc, dpc, apc, hs, res, live, win, drn, wire, fill, inflight, badOrder, lost, dropped>> /\ UNCHANGED noBye

Opened(p) == OFill(p) \/ OTake(p) \/ OSend(p)
Bytes(p) == (\E l \in Links : DTake(p, l)) \/ DHello(p) \/ DOwnHello(p) \/ DResolve(p) \/ DRetire(p) \/ DByeWrite(p) \/ DByeRecord(p) \/ DStage(p)
Late(p) == GWrite(p) \/ GRecord(p)
App(p) == ARoute(p) \/ AWrite(p) \/ AEnd(p) \/ ARead(p)
Next == \E p \in Peers : (\E l \in Links : Open(p, l)) \/ Opened(p) \/ Bytes(p) \/ Late(p) \/ App(p)
Spec == Init /\ [][Next]_vars /\ \A p \in Peers :
          /\ \A l \in Links : WF_vars(Open(p, l)) /\ WF_vars(DTake(p, l))
          /\ WF_vars(Opened(p)) /\ WF_vars(Bytes(p)) /\ WF_vars(Late(p))
          /\ WF_vars(ARoute(p)) /\ WF_vars(AWrite(p)) /\ WF_vars(AEnd(p)) /\ WF_vars(ARead(p))
HelloFirst == ~badOrder        \* nothing reaches a peer on a link before our hello has
NothingLost == ~lost           \* no message is dropped while a link between the two is up
\* The model's link delivers what was written ahead of a close. Apple's need not, so note who closed over what:
LastWordKept == "before" \notin cut  \* an end that had read the other's goodbye first never closes over its own message
NoneCutOff == cut = {}               \* no end ever does, crossed goodbyes included
Delivered == <>(\A p \in Peers : got[p])
Settled == <>[](win["a"] = win["b"] /\ \A p \in Peers : win[p] # 0 /\ drn[p] = {})
=============================================================================
