---------------------------- MODULE NwLinkLoss ----------------------------
(* Links that fail, redials, and the order of frames in NwSeam (#4368). README.md says which function each
   action stands for, how to run this, and what it leaves out.
   Two peers, a and b, and up to three links between them. A link's number is its nonce, and links open
   in any order. Peer a sends Msgs frames of two pieces each; b only reads. Heartbeats are not frames
   here: an end "hears heartbeats" on a link for as long as the link is up and is the far end's live one.
   Time is abstract: a timer is an action that may happen whenever its condition holds.               *)
EXTENDS Naturals, Sequences, FiniteSets
CONSTANTS
  Links,        \* the nonces, e.g. {1, 2, 3}
  M,            \* how many frames a sends
  MaxFail,      \* how many links may fail by themselves
  Drain,        \* "anyHeard": anything heard restarts the drain bound | "f1": only a frame in progress extends it
  Hold,         \* "nonce" (as first reviewed) | "genLocal" (F2: each end's own eviction count, then nonce)
                \* | "liveWaits" (the merged code: the live link waits for every draining link; the nonce orders those)
                \* | "main" (the live link waits for every draining link; a draining link never waits)
                \* | "numbered" (every frame carries its number, and b delivers in number order)
                \* | "genWire" (both ends' counts, carried in the hellos, then nonce)
  Cap,          \* TRUE: a replaced link that holds back its winner may be cut off (replacementBound)
  Mutant,       \* "none" | "dropChain": a second replacement does not re-point the oldest link at the new winner
  RefuseStale,  \* TRUE: an end refuses a link whose hello it wrote before it last evicted the peer
  EvictCuts,    \* TRUE: an end that evicts the peer cuts its draining links before it takes a new link
  Stalls,       \* TRUE: a dead live link may be found by the stall timer, which refuses the peer for a back-off
  StartMark,    \* numbered: a link's first write says the lowest number that may come on it
  GapBound,     \* numbered: a frame held above a gap may be let go at any time, by a timer
  ResendLast,   \* numbered: a frame whose last piece was handed over is sent again too
  OneSided,     \* FALSE: no link is resolved while one end has evicted more often than the other. Safety rows only.
  LateHello,    \* TRUE: b may read data on one link before the hello on another that a has already used
  WaitBye,      \* TRUE: a link's writer waits for the far end's goodbye on each link it replaced
  Watch         \* a loss tag, for NeverLostAs
Peers == {"a", "b"}
Msgs == 1..M
Other(p) == IF p = "a" THEN "b" ELSE "a"
Bye == <<0, 0>>
VARIABLES
  opened, alive, cutBy, fails,          \* the links themselves; cutBy says why a link went, for the loss tags
  mgen,                                 \* each end's eviction count when it wrote its hello on a link
  conns, res, lgen, win, drn, gen, refusing, saidBye, heardBye,   \* each end's registry
  byeToA, wire,                         \* in flight: b's goodbyes, and a's pieces and goodbyes, per link
  queue, started, out, follows, follower, ended, next,            \* a's NwOutbox for each link
  partial, awaiting, held, got, seen,   \* b's framer, ordering hold, what it delivered, the highest number on each link
  excuse                                \* ghost: why a frame may be lost
\* What forgetting a link changes.
rv == <<conns, win, drn, gen, awaiting, held, got, seen, partial, wire, queue, started, out, follows, follower, ended, excuse>>
ov == <<opened, fails, mgen, res, lgen, refusing, saidBye, heardBye, byeToA, next>>
vars == <<rv, ov, alive, cutBy>>
outbox == <<queue, started, out, follows, follower, ended>>
hold == <<awaiting, held, got, seen>>

Init ==
  /\ opened = {} /\ alive = {} /\ cutBy = [l \in Links |-> "none"] /\ fails = 0
  /\ mgen = [p \in Peers |-> [l \in Links |-> 0]] /\ lgen = [p \in Peers |-> [l \in Links |-> 0]]
  /\ conns = [p \in Peers |-> {}] /\ res = [p \in Peers |-> {}] /\ win = [p \in Peers |-> 0]
  /\ drn = [p \in Peers |-> {}] /\ gen = [p \in Peers |-> 0] /\ refusing = [p \in Peers |-> FALSE]
  /\ saidBye = [p \in Peers |-> {}] /\ heardBye = [p \in Peers |-> {}]
  /\ byeToA = {} /\ wire = [l \in Links |-> <<>>]
  /\ queue = [l \in Links |-> <<>>] /\ started = [l \in Links |-> 0] /\ out = [l \in Links |-> 0]
  /\ follows = [l \in Links |-> 0] /\ follower = [l \in Links |-> 0] /\ ended = {} /\ next = 1
  /\ partial = [l \in Links |-> 0] /\ seen = [l \in Links |-> 0] /\ awaiting = {} /\ held = <<>> /\ got = <<>>
  /\ excuse = [m \in Msgs |-> {}]

\* ---- the order of links. Earlier(p, d, l): p believes the far end wrote on d before it wrote on l.
Earlier(p, d, l) ==
  CASE Hold \in {"nonce", "numbered"} -> d > l
    \* the live link is the newest, and the nonce orders the draining links among themselves
    [] Hold \in {"liveWaits", "main"} -> IF p = "b" /\ win["b"] \in {d, l} THEN l = win["b"] ELSE d > l
    [] Hold = "genLocal" -> lgen[p][d] < lgen[p][l] \/ (lgen[p][d] = lgen[p][l] /\ d > l)
    [] Hold = "genWire" -> LET g(x) == mgen["a"][x] + mgen["b"][x] IN g(d) < g(l) \/ (g(d) = g(l) /\ d > l)
\* The dedup: does l replace the live link w? Under genLocal both are of p's current count, so it is the nonce.
Beats(p, l, w) == IF Hold = "genWire" THEN Earlier(p, w, l) ELSE l < w
\* "main": only the live link's frames ever wait, as before #4368
MustWait(l, aw) == (Hold = "main" => l = win["b"]) /\ \E d \in aw \ {l} : Earlier("b", d, l)
Rank(l) == Cardinality({d \in Links \ {l} : Earlier("b", d, l)})
Keep(aw) == SelectSeq(held, LAMBDA f : MustWait(f[1], aw))
Flush(aw) ==  \* OrderingHold.takeReady: what need wait no longer, in the order the peer wrote it
  LET rdy == SelectSeq(held, LAMBDA f : ~MustWait(f[1], aw))
      R(r) == SelectSeq(rdy, LAMBDA f : Rank(f[1]) = r)
      all == R(0) \o R(1) \o R(2)
  IN [i \in DOMAIN all |-> all[i][2]]
Range(s) == {s[i] : i \in DOMAIN s}
Num == Hold = "numbered"
KeepH(aw) == IF Num THEN held ELSE Keep(aw)
FlushH(aw) == IF Num THEN <<>> ELSE Flush(aw)
\* ---- numbered: b delivers in number order, and holds a frame above a gap while a link might still bring the gap
Hw == IF got = <<>> THEN 0 ELSE got[Len(got)]
HeldNums == {held[i][2] : i \in DOMAIN held}
MinHeld == CHOOSE m \in HeldNums : \A n \in HeldNums : m <= n
\* A link's numbers only rise. So it may bring a number below mn only if it has shown nothing that high yet.
Might(x, mn) == x \notin heardBye["b"] /\ (seen[x] < mn - 1 \/ (partial[x] # 0 /\ partial[x] < mn))

\* ---- p forgets link l: forgetConnLocked, the end of its drain, the eviction if it was the live link
Remove(p, l, cut) ==
  LET evict == win[p] = l
      aw2 == awaiting \ {l}
      f == follower[l]
      fLive == f # 0 /\ f \notin ended
      unfinished == started[l] # 0 /\ (out[l] < 2 \/ ResendLast)
      tag == IF evict \/ win[p] = 0 THEN {"lastLink"} ELSE IF lgen[p][l] < gen[p] THEN {"orphanDrain"} ELSE {}
      dropped == Range(queue[l]) \cup (IF started[l] # 0 /\ ~(unfinished /\ fLive) THEN {started[l]} ELSE {})
      why(m) == IF m = started[l] /\ out[l] = 2 /\ fLive THEN {"lastPiece"} ELSE tag
  IN
  /\ conns' = [conns EXCEPT ![p] = @ \ {l}] /\ drn' = [drn EXCEPT ![p] = @ \ {l}]
  /\ win' = [win EXCEPT ![p] = IF evict THEN 0 ELSE @] /\ gen' = [gen EXCEPT ![p] = IF evict THEN @ + 1 ELSE @]
  /\ IF p = "b"
     THEN /\ partial' = [partial EXCEPT ![l] = 0] /\ wire' = [wire EXCEPT ![l] = <<>>]
          /\ awaiting' = aw2 /\ held' = KeepH(aw2) /\ got' = got \o FlushH(aw2) /\ seen' = [seen EXCEPT ![l] = 0]
          /\ excuse' = [m \in Msgs |-> excuse[m] \cup
                          (IF \E i \in DOMAIN wire[l] : wire[l][i] = <<m, 2>> THEN {cut} ELSE {})]
          /\ UNCHANGED outbox
     ELSE \* NwOutbox.end
          /\ ended' = ended \cup {l} /\ started' = [started EXCEPT ![l] = 0] /\ out' = [out EXCEPT ![l] = 0]
          /\ queue' = IF unfinished /\ fLive THEN [queue EXCEPT ![l] = <<>>, ![f] = <<started[l]>> \o @]
                      ELSE [queue EXCEPT ![l] = <<>>]
          /\ follows' = IF f # 0 THEN [follows EXCEPT ![f] = 0] ELSE follows
          /\ follower' = [follower EXCEPT ![l] = 0]
          /\ excuse' = [m \in Msgs |-> excuse[m] \cup (IF m \in dropped THEN why(m) ELSE {})]
          /\ UNCHANGED <<partial, wire, hold>>
Disconnect(p, l, cause) ==
  /\ alive' = alive \ {l} /\ cutBy' = [cutBy EXCEPT ![l] = IF l \in alive THEN cause ELSE @]
  /\ Remove(p, l, IF l \in alive THEN cause ELSE cutBy[l])

\* ---- the links
Open(l) ==  \* NwLoom dials while the peer is not settled
  /\ l \notin opened /\ \E p \in Peers : win[p] = 0 /\ ~refusing[p]
  /\ opened' = opened \cup {l} /\ alive' = alive \cup {l}
  /\ conns' = [p \in Peers |-> conns[p] \cup {l}] /\ mgen' = [p \in Peers |-> [mgen[p] EXCEPT ![l] = gen[p]]]
  /\ UNCHANGED <<cutBy, fails, res, lgen, win, drn, gen, refusing, saidBye, heardBye, byeToA, wire, outbox, next, partial, hold, excuse>>
LinkDie(l) ==
  /\ l \in alive /\ fails < MaxFail
  /\ alive' = alive \ {l} /\ cutBy' = [cutBy EXCEPT ![l] = "linkDied"] /\ fails' = fails + 1
  /\ UNCHANGED <<rv, opened, mgen, res, lgen, refusing, saidBye, heardBye, byeToA, next>>
\* p learns that l is dead: a close event, a Closed state, the path grace, or the stall timer, which also refuses the peer
Notice(p, l, stalled) ==
  /\ l \in conns[p] /\ l \notin alive /\ (stalled => Stalls /\ win[p] = l)
  /\ refusing' = [refusing EXCEPT ![p] = @ \/ stalled]
  /\ Remove(p, l, cutBy[l])
  /\ UNCHANGED <<alive, cutBy, opened, fails, mgen, res, lgen, saidBye, heardBye, byeToA, next>>
BackOffOver(p) ==
  /\ refusing[p] /\ refusing' = [refusing EXCEPT ![p] = FALSE]
  /\ UNCHANGED <<rv, alive, cutBy, opened, fails, mgen, res, lgen, saidBye, heardBye, byeToA, next>>

\* ---- resolveIdentity
Stale(p, l) == RefuseStale /\ mgen[p][l] < gen[p]
ResolveRefuse(p, l) ==
  /\ l \in conns[p] \ res[p] /\ (refusing[p] \/ Stale(p, l))
  /\ Disconnect(p, l, "refused")
  /\ UNCHANGED ov
MoveTo(w, l) ==  \* NwOutbox.moveTo
  LET ahead == IF started[w] # 0 THEN w ELSE follows[w] IN
  /\ queue' = [queue EXCEPT ![l] = queue[w] \o @, ![w] = <<>>]
  /\ follows' = [follows EXCEPT ![w] = 0, ![l] = ahead]
  /\ follower' = IF ahead = 0 \/ (Mutant = "dropChain" /\ ahead # w) THEN follower ELSE [follower EXCEPT ![ahead] = l]
\* The start mark: the lowest number that may still be written on l, as l becomes a's live link.
Mark(l, n) == IF StartMark /\ l \in alive THEN [wire EXCEPT ![l] = Append(@, <<n, 0>>)] ELSE wire
ResolveOk(p, l) ==
  /\ l \in conns[p] \ res[p] /\ ~refusing[p] /\ ~Stale(p, l)
  /\ EvictCuts => (win[p] # 0 \/ drn[p] = {})
  /\ OneSided \/ gen["a"] = gen["b"]
  /\ res' = [res EXCEPT ![p] = @ \cup {l}] /\ lgen' = [lgen EXCEPT ![p][l] = gen[p]]
  /\ LET w == win[p] IN
     IF w = 0
     THEN /\ win' = [win EXCEPT ![p] = l] /\ UNCHANGED <<drn, awaiting, queue, follows, follower>>
          /\ wire' = IF p = "a" THEN Mark(l, next) ELSE wire
     ELSE IF Beats(p, l, w)
     THEN /\ win' = [win EXCEPT ![p] = l] /\ drn' = [drn EXCEPT ![p] = @ \cup {w}]
          /\ awaiting' = IF p = "b" /\ w \notin heardBye["b"] THEN awaiting \cup {w} ELSE awaiting
          /\ IF p = "a" THEN MoveTo(w, l) ELSE UNCHANGED <<queue, follows, follower>>
          /\ wire' = IF p = "a" THEN Mark(l, LET ahead == IF started[w] # 0 THEN w ELSE follows[w]
                                                   q == queue[w] \o queue[l]
                                               IN IF ahead # 0 THEN started[ahead] ELSE IF q # <<>> THEN Head(q) ELSE next)
                      ELSE wire
     ELSE /\ drn' = [drn EXCEPT ![p] = @ \cup {l}]
          /\ awaiting' = IF p = "b" THEN awaiting \cup {l} ELSE awaiting
          /\ UNCHANGED <<win, queue, follows, follower, wire>>
  /\ UNCHANGED <<alive, cutBy, opened, fails, mgen, conns, gen, refusing, saidBye, heardBye, byeToA,
                 started, out, ended, next, partial, held, got, seen, excuse>>
CutOrphan(p, l) ==
  /\ EvictCuts /\ win[p] = 0 /\ l \in drn[p]
  /\ Disconnect(p, l, "evictCut") /\ UNCHANGED ov

\* ---- a's app and a's writers
Offer ==  \* sendTo: onto the queue of the peer's live link
  /\ next <= M /\ win["a"] # 0
  /\ queue' = [queue EXCEPT ![win["a"]] = Append(@, next)] /\ next' = next + 1
  /\ UNCHANGED <<alive, cutBy, opened, fails, mgen, conns, res, lgen, win, drn, gen, refusing, saidBye, heardBye,
                 byeToA, wire, started, out, follows, follower, ended, partial, hold, excuse>>
Writes(l) == l \in conns["a"] /\ l \in res["a"] /\ l \notin ended
wvx == <<alive, cutBy, opened, fails, mgen, conns, res, lgen, win, drn, gen, refusing, heardBye, byeToA, ended,
        next, partial, hold>>
wv == <<wvx, excuse>>
Take(l) ==  \* NwOutbox.next
  /\ Writes(l) /\ started[l] = 0 /\ follows[l] = 0 /\ queue[l] # <<>>
  /\ WaitBye => \A w \in (drn["a"] \cap conns["a"]) \ heardBye["a"] : ~Earlier("a", w, l)
  /\ started' = [started EXCEPT ![l] = Head(queue[l])] /\ queue' = [queue EXCEPT ![l] = Tail(@)]
  /\ UNCHANGED <<wv, saidBye, wire, out, follows, follower>>
Piece(l) ==  \* startPiece and handOver. A dead link's transport still takes the bytes, or Notice(stalled) follows.
  /\ Writes(l) /\ started[l] # 0 /\ out[l] < 2
  /\ out' = [out EXCEPT ![l] = @ + 1]
  /\ wire' = IF l \in alive THEN [wire EXCEPT ![l] = Append(@, <<started[l], out[l] + 1>>)] ELSE wire
  /\ excuse' = IF l \notin alive /\ out[l] = 1 THEN [excuse EXCEPT ![started[l]] = @ \cup {cutBy[l]}] ELSE excuse
  /\ UNCHANGED <<wvx, saidBye, queue, started, follows, follower>>
Finish(l) ==  \* NwOutbox.finished
  /\ Writes(l) /\ out[l] = 2
  /\ started' = [started EXCEPT ![l] = 0] /\ out' = [out EXCEPT ![l] = 0]
  /\ follows' = IF follower[l] # 0 THEN [follows EXCEPT ![follower[l]] = 0] ELSE follows
  /\ follower' = [follower EXCEPT ![l] = 0]
  /\ UNCHANGED <<wv, saidBye, queue, wire>>
CapCut(l) ==  \* limitHoldBack: the 30 s are up, or the last piece would begin too late
  /\ Cap /\ Writes(l) /\ started[l] # 0 /\ out[l] < 2 /\ follower[l] # 0 /\ follower[l] \notin ended
  /\ Disconnect("a", l, "cap") /\ UNCHANGED ov

\* ---- goodbyes
ByeA(l) ==
  /\ Writes(l) /\ l \in drn["a"] \ saidBye["a"] /\ started[l] = 0 /\ queue[l] = <<>>
  /\ saidBye' = [saidBye EXCEPT !["a"] = @ \cup {l}]
  /\ wire' = IF l \in alive THEN [wire EXCEPT ![l] = Append(@, Bye)] ELSE wire
  /\ UNCHANGED <<wv, queue, started, out, follows, follower>>
ByeB(l) ==
  /\ l \in drn["b"] \ saidBye["b"]
  /\ saidBye' = [saidBye EXCEPT !["b"] = @ \cup {l}]
  /\ byeToA' = IF l \in alive THEN byeToA \cup {l} ELSE byeToA
  /\ UNCHANGED <<rv, alive, cutBy, opened, fails, mgen, res, lgen, refusing, heardBye, next>>
ReadByeA(l) ==  \* the end that said goodbye first closes, on reading the other's
  /\ l \in byeToA /\ l \in conns["a"] /\ l \in res["a"]
  /\ byeToA' = byeToA \ {l} /\ heardBye' = [heardBye EXCEPT !["a"] = @ \cup {l}]
  /\ IF l \in drn["a"] /\ l \in saidBye["a"]
     THEN Disconnect("a", l, "byeClose")
     ELSE UNCHANGED <<rv, alive, cutBy>>
  /\ UNCHANGED <<opened, fails, mgen, res, lgen, refusing, saidBye, next>>

\* ---- b's bytes loop
Reads(l) == l \in conns["b"] /\ l \in res["b"] /\ wire[l] # <<>>
ReadData(l) ==
  /\ Reads(l) /\ Head(wire[l]) # Bye
  /\ LateHello \/ (conns["b"] \cap res["a"]) \subseteq res["b"]
  /\ LET m == Head(wire[l])[1]
         k == Head(wire[l])[2]
         last == k = 2 IN
     /\ wire' = [wire EXCEPT ![l] = Tail(@)]
     /\ partial' = [partial EXCEPT ![l] = IF k = 1 THEN m ELSE IF k = 2 THEN 0 ELSE @]
     /\ seen' = [seen EXCEPT ![l] = IF k = 0 THEN (IF m - 1 > @ THEN m - 1 ELSE @) ELSE IF m > @ THEN m ELSE @]
     /\ IF ~last THEN UNCHANGED <<held, got, excuse>>
        ELSE IF Num
        THEN /\ UNCHANGED got
             /\ held' = IF m <= Hw \/ m \in HeldNums THEN held ELSE Append(held, <<l, m>>)
             \* below what was delivered, and never delivered itself: its gap was given up
             /\ excuse' = IF m <= Hw /\ ~\E i \in DOMAIN got : got[i] = m THEN [excuse EXCEPT ![m] = @ \cup {"gapLost"}] ELSE excuse
        ELSE IF MustWait(l, awaiting) THEN held' = Append(held, <<l, m>>) /\ UNCHANGED <<got, excuse>>
        ELSE got' = Append(got, m) /\ UNCHANGED <<held, excuse>>
  /\ UNCHANGED <<alive, cutBy, ov, conns, win, drn, gen, awaiting, outbox>>
Unhold ==  \* numbered: the next number is here, or no link might still bring the gap, or the timer ran out
  /\ Num /\ held # <<>>
  /\ MinHeld = Hw + 1 \/ GapBound \/ ~\E x \in conns["b"] : Might(x, MinHeld)
  /\ got' = Append(got, MinHeld) /\ held' = SelectSeq(held, LAMBDA f : f[2] # MinHeld)
  /\ UNCHANGED <<alive, cutBy, ov, conns, win, drn, gen, awaiting, seen, partial, wire, outbox, excuse>>
ReadBye(l) ==
  /\ Reads(l) /\ Head(wire[l]) = Bye
  /\ heardBye' = [heardBye EXCEPT !["b"] = @ \cup {l}]
  /\ IF l \in drn["b"] /\ l \in saidBye["b"]
     THEN Disconnect("b", l, "byeClose")
     ELSE /\ wire' = [wire EXCEPT ![l] = Tail(@)]
          /\ awaiting' = awaiting \ {l} /\ held' = KeepH(awaiting \ {l}) /\ got' = got \o FlushH(awaiting \ {l})
          /\ UNCHANGED <<alive, cutBy, conns, win, drn, gen, partial, seen, outbox, excuse>>
  /\ UNCHANGED <<opened, fails, mgen, res, lgen, refusing, saidBye, byeToA, next>>

\* ---- drainBound (awaitDrainBound). May it run out?
DrainExpire(p, l) ==
  LET busy == IF p = "a" THEN started[l] # 0 \/ l \notin saidBye["a"] ELSE l \notin saidBye["b"]
      hearingFrame == p = "b" /\ partial[l] # 0 /\ l \in alive /\ Writes(l) /\ started[l] # 0
      heartbeats == l \in alive /\ win[Other(p)] = l
  IN
  /\ l \in drn[p] /\ ~busy /\ ~hearingFrame /\ (Drain = "anyHeard" => ~heartbeats)
  /\ Disconnect(p, l, "drainBound") /\ UNCHANGED ov

PerLink(l) == Open(l) \/ LinkDie(l) \/ Take(l) \/ Piece(l) \/ Finish(l) \/ CapCut(l) \/ ByeA(l) \/ ByeB(l)
                \/ ReadByeA(l) \/ ReadData(l) \/ ReadBye(l)
PerEnd(p, l) == ResolveRefuse(p, l) \/ ResolveOk(p, l) \/ CutOrphan(p, l) \/ DrainExpire(p, l)
                  \/ \E s \in BOOLEAN : Notice(p, l, s)
Next == Offer \/ Unhold \/ (\E p \in Peers : BackOffOver(p)) \/ (\E l \in Links : PerLink(l) \/ \E p \in Peers : PerEnd(p, l))
\* Fairness: everything but a link's failure happens if it stays possible. So a dead link is noticed, by each end.
FairLink(l) == /\ WF_vars(Open(l)) /\ WF_vars(Take(l)) /\ WF_vars(Piece(l)) /\ WF_vars(Finish(l)) /\ WF_vars(CapCut(l))
               /\ WF_vars(ByeA(l)) /\ WF_vars(ByeB(l)) /\ WF_vars(ReadByeA(l)) /\ WF_vars(ReadData(l)) /\ WF_vars(ReadBye(l))
FairEnd(p, l) == /\ WF_vars(ResolveRefuse(p, l)) /\ WF_vars(ResolveOk(p, l)) /\ WF_vars(CutOrphan(p, l))
                 /\ WF_vars(DrainExpire(p, l)) /\ WF_vars(Notice(p, l, FALSE))
Spec == /\ Init /\ [][Next]_vars /\ WF_vars(Offer) /\ WF_vars(Unhold)
        /\ \A x \in Links : FairLink(x)
        /\ \A p \in Peers : WF_vars(BackOffOver(p))
        /\ \A p \in Peers : \A x \in Links : FairEnd(p, x)

\* ---- what is checked
NoReorder == \A i, j \in DOMAIN got : i < j => got[i] <= got[j]
NoDup == \A i, j \in DOMAIN got : i # j => got[i] # got[j]
Got(m) == \E i \in DOMAIN got : got[i] = m
Pending(m) ==  \* still on its way somewhere
  \/ \E l \in Links : (\E i \in DOMAIN queue[l] : queue[l][i] = m) \/ started[l] = m
  \/ \E l \in conns["b"] : \E i \in DOMAIN wire[l] : wire[l][i] = <<m, 2>>
  \/ \E i \in DOMAIN held : held[i][2] = m
Lost(m) == m < next /\ ~Got(m) /\ ~Pending(m)
NothingLost == \A m \in Msgs : Lost(m) => excuse[m] # {}       \* no loss but those nw-send.md admits
NeverLostAs == \A m \in Msgs : Lost(m) => Watch \notin excuse[m]  \* one admitted loss; VIOLATED means it is reached
DrainsEnd == <>[](drn["a"] = {} /\ drn["b"] = {})
Agree == <>[]((alive # {}) => (win["a"] = win["b"] /\ win["a"] \in alive))
Accounted == <>[](\A m \in Msgs : m < next => Got(m) \/ excuse[m] # {})  \* nothing waits for ever
=============================================================================
