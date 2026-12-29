------------------------------ MODULE LinkRank ------------------------------
\* Which of two links between the same two peers is kept, and does the pair always get back together? See README.md.
EXTENDS Naturals, FiniteSets

CONSTANTS
  Rule,      \* "sum": protocol 23 to 29 | "past": the sum, and a redial counts past it | "later": the later of two counts, and a
             \* drop or redial counts past both | "fresh": as "later", and an end that has no link it trusts says so, which is
             \* the rule that was chosen | "newest": as "fresh", but an end keeps the link that it opened last
  N,         \* how many links are ever opened
  Faults,    \* how often a link dies unnoticed, an end starts again, or an end forgets its count
  Restarts,  \* TRUE: an end can start again
  Forgets,   \* "never" | "idle": the other end falls out of an end's memory, while no link is opening | "any": at any time
  Doubts,    \* how often an end redials a peer it lists
  Keeps,     \* what an end's count is kept in. "loom": a number of its own | "links": only the
             \* rank of the link it holds, or of the last one it let go
  Early      \* TRUE: an end reads its count as the dial begins. FALSE: as it writes its Open

Ends == {"a", "b"}
Other(p) == IF p = "a" THEN "b" ELSE "a"
Links == 1..N
None == 0
Max(x, y) == IF x > y THEN x ELSE y

VARIABLES
  used,      \* links 1..used have been dialled
  own,       \* own[p]: p's count for the other end
  heard,     \* heard[p]: the highest count p has read from the other end, which it repeats ("sum" and "past")
  began,     \* began[p][l]: what p read as l began
  said,      \* said[p][l]: the count p wrote on l
  told,      \* told[p][l]: heard[p] as p wrote it on l
  fresh,     \* fresh[p][l]: p wrote that it has no link it trusts
  before,    \* before[p][l]: the link that p had lost last, as it wrote its Open on l
  wrote,     \* wrote[p]: the links on which p has written its Open
  took,      \* took[p]: the links that p has read an Open on, or gave up
  cur,       \* cur[p]: p's live link
  lost,      \* lost[p]: the last live link that p let go, and None
  alive, nonce, redial, faults, doubts,
  left,      \* left[p]: links that p has given up for another. They close once both ends have
  held,      \* ghost: held[l], the live links of both ends as l was dialled
  beaten     \* ghost: dials that lost to a dead link that an end already had when they began

vars == <<used, own, heard, began, said, told, fresh, before, wrote, took, cur, lost, alive, nonce, redial, faults, doubts, left, held, beaten>>

NoL(x) == [p \in Ends |-> [l \in Links |-> x]]
Init ==
  /\ used = 0 /\ own = [p \in Ends |-> 0] /\ heard = [p \in Ends |-> 0]
  /\ began = NoL(0) /\ said = NoL(0) /\ told = NoL(0) /\ fresh = NoL(FALSE) /\ before = NoL(None)
  /\ wrote = [p \in Ends |-> {}] /\ took = [p \in Ends |-> {}] /\ cur = [p \in Ends |-> None] /\ lost = [p \in Ends |-> None]
  /\ alive = {} /\ nonce \in {f \in [Links -> Links] : \A x, y \in Links : x # y => f[x] # f[y]}
  /\ redial = [l \in Links |-> "no"] /\ faults = 0 /\ doubts = 0 /\ beaten = {}
  /\ left = [p \in Ends |-> {}] /\ held = [l \in Links |-> {}]

\* ---- the rank
Count(l) ==
  CASE Rule \in {"sum", "past"} -> said["a"][l] + said["b"][l]
    [] Rule = "later" -> Max(said["a"][l], said["b"][l])
    [] Rule \in {"fresh", "newest"} -> Max(said["a"][l], said["b"][l]) + (IF fresh["a"][l] \/ fresh["b"][l] THEN 1 ELSE 0)
Beats(l, k) == Count(l) > Count(k) \/ (Count(l) = Count(k) /\ nonce[l] < nonce[k])

\* What p knows of the count.
OfLinks(p) == IF cur[p] # None THEN Count(cur[p]) ELSE IF lost[p] # None THEN Count(lost[p]) ELSE 0
Known(p) == IF Keeps = "links" THEN OfLinks(p) ELSE own[p]
\* What a drop of link k, or a redial over it, makes of p's count.
Past(p, k) ==
  CASE Rule = "sum" -> own[p] + 1
    [] Rule \in {"past", "later"} -> Max(own[p], Count(k)) + 1
    [] Rule \in {"fresh", "newest"} -> Max(own[p], Count(k))

\* ---- the links
\* p dials: because it has no link, or over a link that it doubts.
Dial(p) ==
  /\ used < N
  /\ LET l == used + 1 IN
     /\ used' = l /\ alive' = alive \cup {l}
     /\ \/ cur[p] = None /\ redial' = [redial EXCEPT ![l] = p] /\ UNCHANGED <<own, doubts>>
        \/ /\ cur[p] # None /\ doubts < Doubts /\ doubts' = doubts + 1
           /\ redial' = [redial EXCEPT ![l] = p] /\ own' = [own EXCEPT ![p] = IF Keeps = "links" THEN 0 ELSE Past(p, cur[p])]
        \* p does not doubt it: somebody sighted the other end, say
        \/ cur[p] # None /\ doubts < Doubts /\ doubts' = doubts + 1 /\ UNCHANGED <<own, redial>>
     /\ held' = [held EXCEPT ![l] = {cur["a"], cur["b"]} \ {None}]
     /\ began' = [q \in Ends |-> [began[q] EXCEPT ![l] = Max(own'[q], Known(q))]]
  /\ UNCHANGED <<heard, said, told, fresh, before, wrote, took, cur, lost, nonce, faults, left, beaten>>

\* p writes its Open on l.
Write(p, l) ==
  /\ l \in alive \ wrote[p] /\ l \notin took[p]
  /\ wrote' = [wrote EXCEPT ![p] = @ \cup {l}]
  /\ said' = [said EXCEPT ![p][l] = IF Early THEN began[p][l] ELSE Known(p)]
  /\ told' = [told EXCEPT ![p][l] = heard[p]]
  /\ fresh' = [fresh EXCEPT ![p][l] = cur[p] = None \/ redial[l] = p]
  /\ before' = [before EXCEPT ![p][l] = lost[p]]
  /\ UNCHANGED <<used, own, heard, began, took, cur, lost, alive, nonce, redial, faults, doubts, left, held, beaten>>

\* p has both Opens of l, and chooses.
Read(p, l) ==
  /\ l \in alive /\ l \in wrote["a"] \cap wrote["b"] /\ l \notin took[p]
  /\ LET q == Other(p)
         theirs == said[q][l]
         h == heard[p]
         k == cur[p]
         forgot == Rule \in {"sum", "past"} /\ told[q][l] > own[p]
         base == IF forgot THEN told[q][l] + 1 ELSE own[p]
         \* "later" and "fresh": p has now seen the rank of l, and of the link that it keeps or has lost
         seen == IF Rule \in {"later", "fresh", "newest"} THEN Max(Max(base, Count(l)), IF k # None THEN Count(k) ELSE IF lost[p] # None THEN Count(lost[p]) ELSE 0) ELSE base
         \* p lost its link while l was opening, and the other end may still keep that one
         stale == k = None /\ lost[p] # None /\ ~Beats(l, lost[p])
                    /\ (IF Rule \in {"fresh", "newest"} THEN before[p][l] # lost[p] ELSE said[p][l] < own[p])
     IN
     /\ took' = [took EXCEPT ![p] = @ \cup {l}]
     /\ heard' = [heard EXCEPT ![p] = Max(h, theirs)]
     /\ own' = [own EXCEPT ![p] = IF Keeps = "links" THEN 0 ELSE seen]
     /\ LET dead == ({IF k # None THEN k ELSE lost[p]} \cap held[l]) \ alive IN
        IF stale THEN alive' = alive \ {l} /\ beaten' = (IF dead # {} /\ redial[l] # "no" THEN beaten \cup {l} ELSE beaten) /\ UNCHANGED <<cur, left>>
        ELSE IF k = None \/ Beats(l, k) \/ Rule = "newest"
        THEN cur' = [cur EXCEPT ![p] = l] /\ left' = (IF k = None THEN left ELSE [left EXCEPT ![p] = @ \cup {k}]) /\ UNCHANGED <<alive, beaten>>
        ELSE left' = [left EXCEPT ![p] = @ \cup {l}] /\ beaten' = (IF dead # {} /\ redial[l] # "no" THEN beaten \cup {l} ELSE beaten) /\ UNCHANGED <<alive, cur>>
  /\ UNCHANGED <<used, began, said, told, fresh, before, wrote, lost, nonce, redial, faults, doubts, held>>

\* A link that an end has given up closes, once the other end has read all that is under way.
Close(l) ==
  /\ l \in alive /\ \E p \in Ends : l \in left[p]
  /\ (\A p \in Ends : l # cur[p]) \/ (\A k \in alive : k \in took["a"] \cap took["b"])
  /\ alive' = alive \ {l}
  /\ UNCHANGED <<used, own, heard, began, said, told, fresh, before, wrote, took, cur, lost, nonce, redial, faults, doubts, left, held, beaten>>

\* p finds its live link dead, or closed, and lets the other end go.
Notice(p) ==
  /\ cur[p] # None /\ cur[p] \notin alive
  /\ own' = [own EXCEPT ![p] = IF Keeps = "links" THEN 0 ELSE Past(p, cur[p])]
  /\ lost' = [lost EXCEPT ![p] = cur[p]] /\ cur' = [cur EXCEPT ![p] = None]
  /\ UNCHANGED <<used, heard, began, said, told, fresh, before, wrote, took, alive, nonce, redial, faults, doubts, left, held, beaten>>

\* ---- faults
Die(l) == /\ l \in alive /\ faults < Faults /\ faults' = faults + 1 /\ alive' = alive \ {l}
          /\ UNCHANGED <<used, own, heard, began, said, told, fresh, before, wrote, took, cur, lost, nonce, redial, doubts, left, held, beaten>>
Restart(p) ==
  /\ Restarts /\ faults < Faults /\ faults' = faults + 1 /\ alive' = {}
  /\ own' = [own EXCEPT ![p] = 0] /\ heard' = [heard EXCEPT ![p] = 0]
  /\ cur' = [cur EXCEPT ![p] = None] /\ lost' = [lost EXCEPT ![p] = None]
  /\ UNCHANGED <<used, began, said, told, fresh, before, wrote, took, nonce, redial, doubts, left, held, beaten>>
\* p's seam ends, and its loom makes a new one. The old links are closed, and the other end hears of that later. Only what the loom keeps is left.
NewSeam(p) ==
  /\ Restarts /\ faults < Faults /\ faults' = faults + 1 /\ (cur[p] # None \/ alive # {})
  /\ LET open == {l \in alive : l \in took[p] \/ l \in wrote[p]} IN
     /\ alive' = open /\ left' = [left EXCEPT ![p] = @ \cup open] /\ took' = [took EXCEPT ![p] = @ \cup open]
  /\ own' = [own EXCEPT ![p] = IF Keeps = "links" THEN 0 ELSE Known(p)]
  /\ cur' = [cur EXCEPT ![p] = None] /\ lost' = [lost EXCEPT ![p] = None]
  /\ UNCHANGED <<used, heard, began, said, told, fresh, before, wrote, nonce, redial, doubts, held, beaten>>
\* The other end falls out of p's memory, while p may still hold a link to it.
Forget(p) ==
  /\ Forgets # "never" /\ (Forgets = "idle" => \A l \in alive : l \in took["a"] \cap took["b"])
  /\ faults < Faults /\ faults' = faults + 1 /\ (own[p] > 0 \/ lost[p] # None)
  /\ own' = [own EXCEPT ![p] = 0] /\ heard' = [heard EXCEPT ![p] = 0] /\ lost' = [lost EXCEPT ![p] = None]
  /\ UNCHANGED <<used, began, said, told, fresh, before, wrote, took, cur, alive, nonce, redial, doubts, left, held, beaten>>

Next == \/ \E p \in Ends : Dial(p) \/ Notice(p) \/ Restart(p) \/ NewSeam(p) \/ Forget(p) \/ \E l \in Links : Write(p, l) \/ Read(p, l)
        \/ \E l \in Links : Die(l) \/ Close(l)
Spec == Init /\ [][Next]_vars

\* ---- what has to hold
Quiet == /\ \A l \in alive : l \in took["a"] \cap took["b"] /\ l \notin left["a"] \cup left["b"]
         /\ \A p \in Ends : cur[p] = None \/ cur[p] \in alive
\* Once nothing is under way, both ends are on the same link or on none.
Agree == Quiet => cur["a"] = cur["b"]
\* Once both ends have seen every link that is open, they have not chosen differently. Each would close the other's.
SameChoice == (/\ \A l \in alive : l \in took["a"] \cap took["b"]
               /\ cur["a"] \in alive /\ cur["b"] \in alive) => cur["a"] = cur["b"]
\* A dial by an end that doubts its link, or has none, never loses to a dead link.
NeverBeaten == beaten = {}
\* No count is higher than the number of dials so far.
Small == \A p \in Ends : Known(p) <= used
\* ---- controls: each is violated, or the search does not reach what it is about
\* No link ever takes the place of another.
NeverReplaced == \A p \in Ends : cur[p] = None \/ cur[p] \in alive => \A k \in left[p] : ~(k < cur[p] /\ k # None)
\* No link that opens is ever from before the drop of a link that it does not outrank.
NeverStale == \A p \in Ends, l \in Links : (cur[p] = None /\ lost[p] # None /\ l \in alive /\ l \in wrote["a"] \cap wrote["b"] /\ l \notin took[p]
                                          /\ before[p][l] # lost[p]) => Beats(l, lost[p])
=============================================================================
