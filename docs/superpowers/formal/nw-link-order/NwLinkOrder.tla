---------------------------- MODULE NwLinkOrder ----------------------------
(* The order of what NwSeam writes on a link. README.md says which function each action stands for, how to
   run this, and what it leaves out.
   Two peers, two links between them (both dialled). Each peer runs three coroutines, as NwSeam does:
   the opened loop (sends our hello), the bytes loop (reads every link), and one app coroutine that
   sends one message and reads what arrives. Link 1 has the smaller nonce, so it is always the winner.
   The link's far end is reliable and ordered; nothing here fails or redials.                       *)
EXTENDS Naturals, Sequences, FiniteSets
CONSTANTS
  HelloFix,     \* "asBuilt" (before #4369) | "gateSends" | "demuxWaits" | "claimNoWait" | "helloFirst" (shipped)
  ByeFix,       \* "asBuilt" | "noPreempt" (assume route and write are one step) | "lastWriter" (shipped)
  OpenedLossy,  \* the peers that may miss an opened event (RealNwApi reports it with tryEmit)
  Fillers       \* how many times the opened loop must first hand an item to the bounded stage
Peers == {"a", "b"}
Links == {1, 2}
Other(p) == IF p = "a" THEN "b" ELSE "a"
VARIABLES opn, evq, opc, dpc, apc, hs, res, live, win, drn, stage, wire, fill, got, inflight, byeOwed, theirBye, badOrder, lost, dropped
vars == <<opn, evq, opc, dpc, apc, hs, res, live, win, drn, stage, wire, fill, got, inflight, byeOwed, theirBye, badOrder, lost, dropped>>
Idle == [st |-> "idle", l |-> 0]
At(s, l) == [st |-> s, l |-> l]
Init ==
  /\ opn = [p \in Peers |-> {}]            /\ evq = [p \in Peers |-> <<>>]
  /\ opc = [p \in Peers |-> Idle]          /\ dpc = [p \in Peers |-> Idle]
  /\ apc = [p \in Peers |-> Idle]
  /\ hs = [p \in Peers |-> [l \in Links |-> "none"]]
  /\ res = [p \in Peers |-> {}]            /\ live = [p \in Peers |-> Links]
  /\ win = [p \in Peers |-> 0]             /\ drn = [p \in Peers |-> {}]
  /\ stage = [p \in Peers |-> <<>>]        /\ wire = [p \in Peers |-> [l \in Links |-> <<>>]]
  /\ fill = [p \in Peers |-> Fillers]      /\ got = [p \in Peers |-> FALSE]
  /\ inflight = [p \in Peers |-> 0]        /\ byeOwed = [p \in Peers |-> FALSE] /\ theirBye = [p \in Peers |-> FALSE]
  /\ badOrder = FALSE /\ lost = FALSE      /\ dropped = [p \in Peers |-> {}]
Put(p, l, f) == [wire EXCEPT ![Other(p)][l] = Append(@, f)]

\* ---- the binding: the link opens at p, and only then are its bytes read
Open(p, l) ==
  /\ l \notin opn[p]
  /\ opn' = [opn EXCEPT ![p] = @ \cup {l}]
  /\ \/ evq' = [evq EXCEPT ![p] = Append(@, l)] /\ UNCHANGED dropped
     \/ p \in OpenedLossy /\ l \notin dropped[Other(p)] /\ dropped' = [dropped EXCEPT ![p] = @ \cup {l}] /\ UNCHANGED evq
  /\ UNCHANGED <<opc, dpc, apc, hs, res, live, win, drn, stage, wire, fill, got, inflight, byeOwed, theirBye, badOrder, lost>>

\* ---- the opened loop
\* reconcileStates -> removeByConn -> settleDrain can wait for room on the delivery stage
OFill(p) ==
  /\ \/ /\ opc[p].st = "idle" /\ fill[p] > 0 /\ evq[p] # <<>>
        /\ opc' = [opc EXCEPT ![p] = At("fill", 0)] /\ fill' = [fill EXCEPT ![p] = @ - 1] /\ UNCHANGED stage
     \/ /\ opc[p].st = "fill" /\ stage[p] = <<>>
        /\ stage' = [stage EXCEPT ![p] = <<"fill">>] /\ opc' = [opc EXCEPT ![p] = Idle] /\ UNCHANGED fill
  /\ UNCHANGED <<opn, evq, dpc, apc, hs, res, live, win, drn, wire, got, inflight, byeOwed, theirBye, badOrder, lost, dropped>>
OTake(p) ==
  /\ opc[p].st = "idle" /\ evq[p] # <<>>
  /\ LET l == Head(evq[p]) IN
     /\ evq' = [evq EXCEPT ![p] = Tail(@)]
     /\ IF hs[p][l] = "none"
        THEN hs' = [hs EXCEPT ![p][l] = "claimed"] /\ opc' = [opc EXCEPT ![p] = At("send", l)]
        ELSE UNCHANGED <<hs, opc>>
  /\ UNCHANGED <<opn, dpc, apc, res, live, win, drn, stage, wire, fill, got, inflight, byeOwed, theirBye, badOrder, lost, dropped>>
OSend(p) ==
  /\ opc[p].st = "send"
  /\ LET l == opc[p].l IN
     /\ wire' = IF l \in live[p] THEN Put(p, l, "hello") ELSE wire
     /\ hs' = [hs EXCEPT ![p][l] = "sent"]
  /\ opc' = [opc EXCEPT ![p] = Idle]
  /\ UNCHANGED <<opn, evq, dpc, apc, res, live, win, drn, stage, fill, got, inflight, byeOwed, theirBye, badOrder, lost, dropped>>

\* ---- the bytes loop, one frame at a time over every link
Drop(p, l) == live' = [live EXCEPT ![p] = @ \ {l}]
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
          [] f = "bye" /\ l \in drn[p] /\ ByeFix = "lastWriter" /\ (inflight[p] = l \/ dpc[p].st = "bye") ->
              \* our own last write is still owed: whoever makes it also ends the drain
              /\ wire' = rest /\ theirBye' = [theirBye EXCEPT ![p] = TRUE] /\ UNCHANGED <<dpc, live, win, drn, badOrder, lost>>
          [] f = "bye" /\ l \in drn[p] /\ ~(ByeFix = "lastWriter" /\ (inflight[p] = l \/ dpc[p].st = "bye")) -> \* endDrain: disconnect
              /\ wire' = [rest EXCEPT ![Other(p)][l] = Append(@, "close")] /\ Drop(p, l)
              /\ drn' = [drn EXCEPT ![p] = @ \ {l}] /\ UNCHANGED <<dpc, win, badOrder, lost>>
          [] f = "bye" /\ l \notin drn[p] ->
              /\ wire' = rest /\ badOrder' = (badOrder \/ l \notin res[p])
              /\ UNCHANGED <<dpc, live, win, drn, lost>>
          [] f = "close" ->
              /\ wire' = rest /\ Drop(p, l) /\ drn' = [drn EXCEPT ![p] = @ \ {l}]
              /\ win' = IF win[p] = l THEN [win EXCEPT ![p] = 0] ELSE win
              /\ UNCHANGED <<dpc, badOrder, lost>>
  /\ UNCHANGED <<opn, evq, opc, apc, hs, res, stage, fill, got, inflight, byeOwed, dropped>>
  /\ (theirBye' = theirBye \/ (ByeFix = "lastWriter" /\ theirBye' = [theirBye EXCEPT ![p] = TRUE] /\ Head(wire[p][l]) = "bye" /\ l \in drn[p] /\ l \in live[p] /\ inflight[p] = l))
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
  /\ UNCHANGED <<opn, evq, opc, apc, res, live, win, drn, stage, fill, got, inflight, byeOwed, theirBye, badOrder, lost, dropped>>
DOwnHello(p) ==
  /\ dpc[p].st = "ownhello"
  /\ LET l == dpc[p].l IN
     /\ wire' = Put(p, l, "hello") /\ hs' = [hs EXCEPT ![p][l] = "sent"]
     /\ dpc' = [dpc EXCEPT ![p] = At("resolve", l)]
  /\ UNCHANGED <<opn, evq, opc, apc, res, live, win, drn, stage, fill, got, inflight, byeOwed, theirBye, badOrder, lost, dropped>>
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
  /\ UNCHANGED <<opn, evq, opc, apc, hs, live, stage, wire, fill, got, inflight, byeOwed, theirBye, badOrder, lost, dropped>>
DBye(p) ==
  /\ dpc[p].st = "bye"
  /\ LET l == dpc[p].l IN
     /\ HelloFix = "gateSends" => hs[p][l] = "sent"
     /\ IF ByeFix = "lastWriter" /\ inflight[p] = l
        THEN byeOwed' = [byeOwed EXCEPT ![p] = TRUE] /\ UNCHANGED wire
        ELSE wire' = Put(p, l, "bye") /\ UNCHANGED byeOwed
  /\ dpc' = [dpc EXCEPT ![p] = Idle]
  /\ UNCHANGED <<opn, evq, opc, apc, hs, res, live, win, drn, stage, fill, got, inflight, theirBye, badOrder, lost, dropped>>
DStage(p) ==
  /\ dpc[p].st = "stage" /\ stage[p] = <<>>
  /\ stage' = [stage EXCEPT ![p] = <<"data">>] /\ dpc' = [dpc EXCEPT ![p] = Idle]
  /\ UNCHANGED <<opn, evq, opc, apc, hs, res, live, win, drn, wire, fill, got, inflight, byeOwed, theirBye, badOrder, lost, dropped>>

\* ---- the app: one coroutine, so it reads nothing while a send is suspended
ARoute(p) == \* sendTo picks the link under the lock ...
  /\ apc[p].st = "idle" /\ win[p] # 0
  /\ apc' = [apc EXCEPT ![p] = At("send", win[p])] /\ inflight' = [inflight EXCEPT ![p] = win[p]]
  /\ UNCHANGED <<opn, evq, opc, dpc, hs, res, live, win, drn, stage, wire, fill, got, byeOwed, theirBye, badOrder, lost, dropped>>
ASend(p) ==  \* ... and writes to it outside the lock
  /\ apc[p].st = "send"
  /\ LET l == apc[p].l
         tail == IF ~byeOwed[p] THEN <<"data">> ELSE IF theirBye[p] THEN <<"data", "bye", "close">> ELSE <<"data", "bye">> IN
     /\ HelloFix = "gateSends" => hs[p][l] = "sent"
     /\ IF l \in live[p]
        THEN wire' = [wire EXCEPT ![Other(p)][l] = @ \o tail] /\ UNCHANGED lost
        ELSE lost' = TRUE /\ UNCHANGED wire
     /\ IF byeOwed[p] /\ theirBye[p] THEN Drop(p, l) /\ drn' = [drn EXCEPT ![p] = @ \ {l}] ELSE UNCHANGED <<live, drn>>
  /\ byeOwed' = [byeOwed EXCEPT ![p] = FALSE] /\ inflight' = [inflight EXCEPT ![p] = 0]
  /\ apc' = [apc EXCEPT ![p] = At("sent", 0)]
  /\ UNCHANGED <<opn, evq, opc, dpc, hs, res, win, stage, fill, got, theirBye, badOrder, dropped>>
ARead(p) ==
  /\ apc[p].st # "send" /\ stage[p] # <<>>
  /\ got' = [got EXCEPT ![p] = @ \/ Head(stage[p]) = "data"] /\ stage' = [stage EXCEPT ![p] = <<>>]
  /\ UNCHANGED <<opn, evq, opc, dpc, apc, hs, res, live, win, drn, wire, fill, inflight, byeOwed, theirBye, badOrder, lost, dropped>>

Opened(p) == OFill(p) \/ OTake(p) \/ OSend(p)
Bytes(p) == (\E l \in Links : DTake(p, l)) \/ DHello(p) \/ DOwnHello(p) \/ DResolve(p) \/ DBye(p) \/ DStage(p)
App(p) == ARoute(p) \/ ASend(p) \/ ARead(p)
Next == \E p \in Peers : (\E l \in Links : Open(p, l)) \/ Opened(p) \/ Bytes(p) \/ App(p)
Spec == Init /\ [][Next]_vars /\ \A p \in Peers :
          /\ \A l \in Links : WF_vars(Open(p, l)) /\ WF_vars(DTake(p, l))
          /\ WF_vars(Opened(p)) /\ WF_vars(Bytes(p)) /\ WF_vars(ARoute(p)) /\ WF_vars(ASend(p)) /\ WF_vars(ARead(p))
HelloFirst == ~badOrder        \* nothing reaches a peer on a link before our hello has
NothingLost == ~lost           \* no message is dropped while a link between the two is up
Delivered == <>(\A p \in Peers : got[p])
Settled == <>[](win["a"] = win["b"] /\ \A p \in Peers : win[p] # 0 /\ drn[p] = {})
=============================================================================
