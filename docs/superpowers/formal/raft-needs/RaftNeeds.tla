----------------------------- MODULE RaftNeeds -----------------------------
(***************************************************************************)
(* A Raft group in which some nodes run an older build (#4572, step 9b).   *)
(* An entry says in `needs` what a reader has to know.  A node that knows  *)
(* less is too old for it: it keeps the entry and passes it on, and gives  *)
(* its app nothing from there on.  What may such a node do in an election? *)
(*                                                                         *)
(* The variants, the scopes, what is left out and how to run it are in     *)
(* README.md.  The design is docs/architecture/session.md.                 *)
(*                                                                         *)
(* There is no temporal property.  Every step that a healthy group takes   *)
(* by itself (Quiet) moves something forward, or starts an election, and   *)
(* that raises a term.  So `Room` (no term reaches MaxTerm) says that      *)
(* elections cannot go round for ever, and `NoDeadEnd` says that where     *)
(* they end, a leader that is not too old has committed.                   *)
(***************************************************************************)
EXTENDS Naturals, Sequences, FiniteSets

CONSTANTS
    Nodes, Old, Mid,              \* Old nodes know 0, Mid nodes 1, the others 2
    FirstVoters, NextVoters,      \* the voters, and those after a membership change
    Learners,                     \* get copies without a vote, unless a config makes them voters
    Cut,                          \* pairs of nodes that never hear each other
    MaxMoves, MaxCrashes, MaxFlaps, MaxLosses, MaxCompacts, MaxChanges, MaxTerm,
    Stand,          \* a node that is too old: "caretaker", "never", "neverOnceCommitted", "leadsOn"
    LetsGo,         \* a caretaker: "hands", or "stepsDown" and lets anybody stand
    HandCaughtUp,   \* it hands over only to a node that has its whole log
    HandToNewer,    \* it hands over only to a node that is not too old itself
    HandToOne,      \* it hands over to a second node only once an election timeout has passed
    GoesRound,      \* it hands over to each such voter once before it tries any of them again
    StandsLate,     \* a node that is too old does not stand while one that is not could be elected
    AddsNoOp,       \* it adds an entry of its own term, as any new leader does, and so commits, and finishes a change of voters
    SnapSays,       \* a snapshot says what a reader of it has to know
    ForwardSays,    \* so does a forwarded proposal, and a leader that knows less refuses it
    LogCheck,       \* a vote goes only to a log as good as the voter's
    VotesOnce,      \* a voter gives one vote in a term
    OwnTermOnly,    \* a leader counts copies only of entries of its own term
    Gate,           \* whom a node lets lead it: "anyone"; "own", a voter of its own configuration; or "vouched", also one that such a voter follows and has in its own configuration
    Begun,          \* the leader that the group has when the search begins, with an entry that only the newest know; or NoNode
    NoNode

VARIABLES
    term, voted, log, base, snap, \* durable.  base: how much of log is only in the snapshot.  snap: what that says it needs
    up, role, votes, commit,      \* lost in a crash
    tried,                        \* tried[i]: whom caretaker i has handed over to since a leader that was none
    tn,                           \* tn[j]: the term of the TimeoutNow on its way to j, or 0
    hears,                        \* hears[j]: whose messages j has taken in its term.  Kept only where Gate is not "anyone".
    chosen, lost,                 \* ghosts: the longest log ever committed, and whether another one was
    moves, crashes, flaps, losses, compacts, changes

raft == <<term, voted, log, base, snap, up, role, votes, commit, tn, tried, chosen, lost, hears>>
budgets == <<moves, crashes, flaps, losses, compacts, changes>>
vars == <<raft, budgets>>

Max(S) == CHOOSE x \in S : \A y \in S : y <= x
Min(a, b) == IF a < b THEN a ELSE b
Knows(i) == IF i \in Old THEN 0 ELSE IF i \in Mid THEN 1 ELSE 2

-----------------------------------------------------------------------------
(* Entries and configurations *)

NoCfg == [o |-> {}, w |-> {}]
FirstCfg == [o |-> {}, w |-> FirstVoters]
\* n is what the entry says it needs, r what it does need
Entry(t, n, r, cf) == [t |-> t, n |-> n, r |-> r, cf |-> cf]
NoOp(t) == Entry(t, 0, 0, NoCfg)

CfgIdx(l) == {k \in 1..Len(l) : l[k].cf # NoCfg}
CfgOf(l) == IF CfgIdx(l) = {} THEN FirstCfg ELSE l[Max(CfgIdx(l))].cf
VotersOf(c) == c.o \cup c.w
Majority(S, V) == 2 * Cardinality(S \cap V) > Cardinality(V)
Quorum(S, c) == Majority(S, c.w) /\ (c.o = {} \/ Majority(S, c.o))
Targets(i) == (VotersOf(CfgOf(log[i])) \cup Learners) \ {i}
Reach(i) == {j \in Nodes : {i, j} \notin Cut}

\* RaftEngine.promotable: named by the latest committed configuration, or by one after it
Promotable(i) ==
    LET l == log[i] IN
    \/ \E k \in CfgIdx(l) : i \in VotersOf(l[k].cf) /\ \A k2 \in CfgIdx(l) : k2 > k => k2 > commit[i]
    \/ i \in FirstVoters /\ \A k \in CfgIdx(l) : k > commit[i]

(* Whom a node lets lead it (#4899) *)

Up == {i \in Nodes : up[i]}
Names(v, l) == l \in VotersOf(CfgOf(log[v]))
\* v takes a message of l now
Takes(l, v) ==
    \/ Gate = "anyone" \/ Names(v, l)
    \/ Gate = "vouched" /\ \E k \in (VotersOf(CfgOf(log[v])) \cap Reach(v)) \ {v} : up[k] /\ term[k] = term[l] /\ hears[k] = l /\ Names(k, l)
\* Those that would come to take l's messages if it led: of those that it sends to, whoever knows it, whoever knows one of those, and so on
More(l, S) == S \cup {v \in Up \cap Targets(l) \cap Reach(l) : Names(v, l) \/ \E k \in (S \cap Reach(v)) \ {l} : Names(v, k) /\ Names(k, l)}
WouldFollow(l) == IF Gate = "anyone" THEN {v \in Reach(l) : up[v]} ELSE More(l, More(l, More(l, {l})))
Answer(l) == IF Gate = "own" THEN {l} \cup {v \in Reach(l) : up[v] /\ Names(v, l)} ELSE WouldFollow(l)
Heard(j, i) == IF Gate = "anyone" THEN hears ELSE [hears EXCEPT ![j] = i]

LastTerm(l) == IF l = <<>> THEN 0 ELSE l[Len(l)].t
LogOk(i, v) ==
    \/ ~LogCheck
    \/ LastTerm(log[i]) > LastTerm(log[v])
    \/ LastTerm(log[i]) = LastTerm(log[v]) /\ Len(log[i]) >= Len(log[v])

Common(a, b) == Max({k \in 0..Min(Len(a), Len(b)) : \A m \in 1..k : a[m] = b[m]})
\* j has every entry of i's log.  It may have more: a tail of an earlier term, which i does not remove.
HasLogOf(j, i) == Common(log[i], log[j]) = Len(log[i])
Agree(a, b) == Common(a, b) = Min(Len(a), Len(b))

-----------------------------------------------------------------------------
(* What a node can tell of itself *)

StopsAt(i, limit) == snap[i] > Knows(i) \/ \E k \in (base[i] + 1)..limit : log[i][k].n > Knows(i)
TooOld(i) == StopsAt(i, Len(log[i]))

MayStand(i) ==
    /\ Promotable(i)
    /\ CASE Stand = "never" -> ~TooOld(i)
         [] Stand = "neverOnceCommitted" -> ~StopsAt(i, commit[i])
         [] OTHER -> TRUE

Leads(i) == up[i] /\ role[i] = "L"
Caretaker(i) == Leads(i) /\ TooOld(i) /\ Stand = "caretaker"
Ordinary(i) == Leads(i) /\ ~Caretaker(i)

-----------------------------------------------------------------------------
Init ==
    /\ term = [i \in Nodes |-> IF Begun = NoNode THEN 0 ELSE 1]
    /\ voted = [i \in Nodes |-> IF i \in FirstVoters THEN Begun ELSE NoNode]
    /\ log = [i \in Nodes |-> IF i = Begun THEN <<NoOp(1), Entry(1, 2, 2, NoCfg)>> ELSE <<>>]
    /\ base = [i \in Nodes |-> 0] /\ snap = [i \in Nodes |-> 0]
    /\ up = [i \in Nodes |-> TRUE] /\ role = [i \in Nodes |-> IF i = Begun THEN "L" ELSE "F"]
    /\ votes = [i \in Nodes |-> {}] /\ commit = [i \in Nodes |-> 0] /\ tn = [i \in Nodes |-> 0]
    /\ tried = [i \in Nodes |-> {}] /\ chosen = <<>> /\ lost = FALSE
    /\ hears = [i \in Nodes |-> NoNode]
    /\ moves = 0 /\ crashes = 0 /\ flaps = 0 /\ losses = 0 /\ compacts = 0 /\ changes = 0

(* Elections *)

Campaign(i, t) ==
    /\ term' = [term EXCEPT ![i] = t]
    /\ voted' = [voted EXCEPT ![i] = i]
    /\ role' = [role EXCEPT ![i] = "C"]
    /\ votes' = [votes EXCEPT ![i] = {i}]
    /\ hears' = Heard(i, NoNode)
    /\ UNCHANGED <<log, base, snap, up, commit, chosen, lost>>

CouldVote(c, v) ==
    /\ up[v] /\ v \in Reach(c) /\ LogOk(c, v)
    /\ term[v] < term[c] \/ (term[v] = term[c] /\ (voted[v] \in {NoNode, c} \/ ~VotesOnce) /\ role[v] # "L")
CanWin(c) == Quorum(votes[c] \cup {v \in Nodes : CouldVote(c, v)}, CfgOf(log[c]))
Hears(v) == \E l \in Nodes : Leads(l) /\ term[l] >= term[v] /\ (v = l \/ v \in Targets(l) \cap Answer(l))
PreVotes(i) == {v \in Up \cap Reach(i) : LogOk(i, v)}
\* Those that a majority of those that are up would make a leader, if they stood
Electable == {i \in Up : Promotable(i) /\ Quorum(PreVotes(i), CfgOf(log[i]))}
NextTerm == Max({term[v] : v \in Up}) + 1

\* A time limit passes, and a pre-vote says that a majority would agree.  Random time limits are why no rival stands.
Timeout(i) ==
    /\ up[i] /\ role[i] # "L" /\ MayStand(i) /\ NextTerm <= MaxTerm
    /\ Quorum({v \in PreVotes(i) : ~Hears(v)}, CfgOf(log[i]))
    /\ StandsLate /\ TooOld(i) => \A j \in Electable : TooOld(j)
    /\ \A c \in Up : role[c] = "C" => ~CanWin(c)
    /\ \A j \in Up : tn[j] = 0 \/ tn[j] # term[j] \/ role[j] # "F"
    /\ Campaign(i, NextTerm) /\ UNCHANGED <<tn, tried, budgets>>

\* The same, though there is a leader or a rival: the network was slow
Flap(i) ==
    /\ flaps < MaxFlaps /\ up[i] /\ role[i] # "L" /\ MayStand(i) /\ NextTerm <= MaxTerm
    /\ Quorum(PreVotes(i), CfgOf(log[i]))
    /\ Campaign(i, NextTerm) /\ flaps' = flaps + 1
    /\ UNCHANGED <<tn, tried, moves, crashes, losses, compacts, changes>>

Follow(v, t, by) ==  \* v learns of a later term, or takes a message of leader `by`
    /\ term' = [term EXCEPT ![v] = t]
    /\ role' = [role EXCEPT ![v] = "F"]
    /\ votes' = [votes EXCEPT ![v] = {}]
    /\ hears' = Heard(v, by)

\* The vote that makes a majority also makes the leader, in one step.
Wins(i, from) ==
    /\ Quorum(from, CfgOf(log[i]))
    /\ log' = IF TooOld(i) /\ Stand = "caretaker" /\ ~AddsNoOp THEN log
              ELSE [log EXCEPT ![i] = Append(@, NoOp(term[i]))]

Vote(i, v) ==
    /\ up[i] /\ role[i] = "C" /\ v # i /\ v \in VotersOf(CfgOf(log[i])) /\ v \notin votes[i]
    /\ CouldVote(i, v)
    /\ LET from == votes[i] \cup {v}
           won == Quorum(from, CfgOf(log[i]))
       IN /\ role' = [role EXCEPT ![v] = "F", ![i] = IF won THEN "L" ELSE "C"]
          /\ votes' = [votes EXCEPT ![v] = {}, ![i] = IF won THEN {} ELSE from]
          /\ IF won THEN Wins(i, from) ELSE log' = log
    /\ term' = [term EXCEPT ![v] = term[i]]
    /\ voted' = [voted EXCEPT ![v] = i]
    /\ hears' = Heard(v, NoNode)
    /\ UNCHANGED <<base, snap, up, commit, tn, tried, chosen, lost, budgets>>

\* v has a later term than leader or candidate i, or refuses it a vote and takes its term
Learns(i, v) ==
    /\ up[i] /\ up[v] /\ v \in Reach(i) /\ role[i] = "C" /\ ~LogOk(i, v) /\ term[v] < term[i] /\ v \in VotersOf(CfgOf(log[i]))
    /\ Follow(v, term[i], NoNode) /\ voted' = [voted EXCEPT ![v] = NoNode]
    /\ UNCHANGED <<log, base, snap, up, commit, tn, tried, chosen, lost, budgets>>
Deposed(l, v) ==
    /\ Leads(l) /\ up[v] /\ v \in Targets(l) \cap Reach(l) /\ term[v] > term[l] /\ Takes(l, v)
    /\ Follow(l, term[v], NoNode) /\ voted' = [voted EXCEPT ![l] = NoNode]
    /\ UNCHANGED <<log, base, snap, up, commit, tn, tried, chosen, lost, budgets>>

StopLeading(l) ==
    /\ Leads(l)
    /\ \/ ~Quorum(Answer(l), CfgOf(log[l]))                          \* CheckQuorum
       \/ ~Promotable(l)                                              \* removed, and that is committed
       \/ ~MayStand(l)                                                \* learned that it is too old
       \/ /\ Caretaker(l) /\ LetsGo = "stepsDown"
          /\ \E j \in Up \cap VotersOf(CfgOf(log[l])) : HasLogOf(j, l) /\ ~TooOld(j)
    /\ role' = [role EXCEPT ![l] = "F"]
    /\ UNCHANGED <<term, voted, log, base, snap, up, votes, commit, tn, tried, chosen, lost, hears, budgets>>

(* A caretaker hands over *)

Rivals(i) == (VotersOf(CfgOf(log[i])) \cap Reach(i)) \ {i}
\* k may turn out to be fit: it is up, and has not said, with all of the log, that it is too old for it
MayBeFit(i, k) == up[k] /\ ~(term[k] = term[i] /\ HasLogOf(k, i) /\ TooOld(k))
\* The last one has had an election timeout: its TimeoutNow has arrived or is lost, and if it stood, the caretaker has heard of it.
HandedToNobody(i) == \A k \in Up : tn[k] # term[i] /\ ~(role[k] = "C" /\ term[k] > term[i] /\ k \in Reach(i))
Hand(i, j) ==
    /\ Caretaker(i) /\ LetsGo = "hands"
    /\ j \in Rivals(i) /\ up[j] /\ term[j] = term[i]
    /\ HandCaughtUp => HasLogOf(j, i)
    /\ HandToNewer => ~TooOld(j)
    /\ tn[j] # term[i]
    /\ HandToOne => HandedToNobody(i)
    /\ GoesRound /\ j \in tried[i] => \A k \in Rivals(i) \ tried[i] : ~MayBeFit(i, k)
    /\ tried' = [tried EXCEPT ![i] = IF ~GoesRound THEN {} ELSE IF j \in @ THEN {j} ELSE @ \cup {j}]
    /\ tn' = [tn EXCEPT ![j] = term[i]]
    /\ UNCHANGED <<term, voted, log, base, snap, up, role, votes, commit, chosen, lost, hears, budgets>>

TakeOver(j) ==
    /\ up[j] /\ role[j] = "F" /\ tn[j] # 0 /\ tn[j] = term[j] /\ MayStand(j) /\ term[j] < MaxTerm
    /\ Campaign(j, term[j] + 1) /\ tn' = [tn EXCEPT ![j] = 0]
    /\ UNCHANGED <<tried, budgets>>

Lose(j) ==
    /\ losses < MaxLosses /\ tn[j] # 0 /\ tn' = [tn EXCEPT ![j] = 0] /\ losses' = losses + 1
    /\ UNCHANGED <<term, voted, log, base, snap, up, role, votes, commit, tried, chosen, lost, hears>>
    /\ UNCHANGED <<moves, crashes, flaps, compacts, changes>>

(* The log *)

Copy(i, j) ==
    /\ Leads(i) /\ up[j] /\ j \in Targets(i) \cap Reach(i) /\ term[j] <= term[i] /\ Takes(i, j)
    /\ LET same == Common(log[i], log[j])
           installs == same < base[i]
           ends == IF installs THEN {base[i]}
                   ELSE IF same = Len(log[i]) THEN {same} ELSE {same + 1, Len(log[i])}
       IN \E k \in ends :
            /\ log' = [log EXCEPT ![j] = IF same = Len(log[i]) THEN @ ELSE SubSeq(log[i], 1, k)]
            /\ base' = [base EXCEPT ![j] = IF installs THEN base[i] ELSE @]
            /\ snap' = [snap EXCEPT ![j] = IF installs THEN snap[i] ELSE @]
            /\ tried' = IF Ordinary(i) THEN [tried EXCEPT ![j] = {}] ELSE tried
            /\ commit' = [commit EXCEPT ![j] = Max({@, Min(commit[i], k), IF installs THEN base[i] ELSE 0})]
    /\ Follow(j, term[i], i)
    /\ voted' = IF term[j] < term[i] THEN [voted EXCEPT ![j] = NoNode] ELSE voted
    /\ <<term, role, log, base, snap, commit, tried, hears>>' # <<term, role, log, base, snap, commit, tried, hears>>
    /\ UNCHANGED <<up, tn, chosen, lost, budgets>>

\* `from` are those whose copies count.  A copy counts from the moment it is there.
CommitFrom(i, from) ==
    /\ Leads(i)
    /\ LET has(k) == {j \in from : term[j] = term[i] /\ Common(log[i], log[j]) >= k} \cup {i}
           ks == {k \in (commit[i] + 1)..Len(log[i]) :
                    (OwnTermOnly => log[i][k].t = term[i]) /\ Quorum(has(k), CfgOf(log[i]))}
       IN /\ ks # {}
          /\ commit' = [commit EXCEPT ![i] = Max(ks)]
          /\ LET now == SubSeq(log[i], 1, Max(ks)) IN
               /\ lost' = (lost \/ ~Agree(chosen, now))
               /\ chosen' = IF Len(now) > Len(chosen) THEN now ELSE chosen
    /\ UNCHANGED <<term, voted, log, base, snap, up, role, votes, tn, tried, hears, budgets>>

\* A caretaker takes no proposal.  A newer node's proposal reaches an old leader through Forward.
Propose(i) ==
    /\ moves < MaxMoves /\ Ordinary(i)
    /\ \E r \in 0..2 :
        /\ \E j \in Up : Knows(j) = r
        /\ r > Knows(i) => ~ForwardSays
        /\ log' = [log EXCEPT ![i] = Append(@, Entry(term[i], IF r > Knows(i) THEN 0 ELSE r, r, NoCfg))]
    /\ moves' = moves + 1
    /\ UNCHANGED <<term, voted, base, snap, up, role, votes, commit, tn, tried, chosen, lost, hears>>
    /\ UNCHANGED <<crashes, flaps, losses, compacts, changes>>

ChangeVoters(i) ==
    /\ changes < MaxChanges /\ Ordinary(i)
    /\ \A k \in CfgIdx(log[i]) : k <= commit[i]
    /\ CfgOf(log[i]).o = {}
    /\ log' = [log EXCEPT ![i] = Append(@, Entry(term[i], 0, 0, [o |-> CfgOf(log[i]).w, w |-> NextVoters]))]
    /\ changes' = changes + 1
    /\ UNCHANGED <<term, voted, base, snap, up, role, votes, commit, tn, tried, chosen, lost, hears>>
    /\ UNCHANGED <<moves, crashes, flaps, losses, compacts>>

FinishChange(i) ==
    /\ Ordinary(i) \/ (Caretaker(i) /\ AddsNoOp /\ HandedToNobody(i))      \* or its last voter would lack this entry
    /\ CfgOf(log[i]).o # {} /\ Max(CfgIdx(log[i])) <= commit[i]
    /\ log' = [log EXCEPT ![i] = Append(@, Entry(term[i], 0, 0, [o |-> {}, w |-> CfgOf(log[i]).w]))]
    /\ UNCHANGED <<term, voted, base, snap, up, role, votes, commit, tn, tried, chosen, lost, hears, budgets>>

\* The app has applied everything that is committed, and takes a snapshot
Compact(i) ==
    /\ compacts < MaxCompacts /\ up[i] /\ commit[i] > base[i] /\ ~StopsAt(i, commit[i])
    /\ base' = [base EXCEPT ![i] = commit[i]]
    /\ snap' = [snap EXCEPT ![i] = IF SnapSays THEN Max({@} \cup {log[i][k].n : k \in 1..commit[i]}) ELSE 0]
    /\ compacts' = compacts + 1
    /\ UNCHANGED <<term, voted, log, up, role, votes, commit, tn, tried, chosen, lost, hears>>
    /\ UNCHANGED <<moves, crashes, flaps, losses, changes>>

Crash(i) ==
    /\ crashes < MaxCrashes /\ up[i]
    /\ up' = [up EXCEPT ![i] = FALSE] /\ role' = [role EXCEPT ![i] = "F"]
    /\ votes' = [votes EXCEPT ![i] = {}] /\ commit' = [commit EXCEPT ![i] = base[i]] /\ tried' = [tried EXCEPT ![i] = {}]
    /\ tn' = [tn EXCEPT ![i] = 0] /\ crashes' = crashes + 1 /\ hears' = Heard(i, NoNode)
    /\ UNCHANGED <<term, voted, log, base, snap, chosen, lost, moves, flaps, losses, compacts, changes>>
Restart(i) ==
    /\ ~up[i] /\ up' = [up EXCEPT ![i] = TRUE]
    /\ UNCHANGED <<term, voted, log, base, snap, role, votes, commit, tn, tried, chosen, lost, hears, budgets>>

-----------------------------------------------------------------------------
Quiet ==
    \/ \E i \in Nodes : Timeout(i) \/ StopLeading(i) \/ TakeOver(i) \/ FinishChange(i) \/ CommitFrom(i, Up)
    \/ \E i, j \in Nodes : Vote(i, j) \/ Learns(i, j) \/ Deposed(i, j) \/ Copy(i, j) \/ Hand(i, j)

Next ==
    \/ Quiet
    \/ \E i \in Nodes :
        \/ CommitFrom(i, Nodes)                    \* counts a node that sent its answer and then went down
        \/ Flap(i) \/ Lose(i) \/ Propose(i) \/ ChangeVoters(i) \/ Compact(i) \/ Crash(i) \/ Restart(i)

Spec == Init /\ [][Next]_vars

-----------------------------------------------------------------------------
(* Safety *)

OneLeader == \A i, j \in Nodes : i # j /\ Leads(i) /\ Leads(j) => term[i] # term[j]
\* No two leaders commit different entries, and no node takes back what it knows to be committed
Kept == ~lost /\ \A i \in Nodes : commit[i] <= Len(log[i]) /\ Agree(SubSeq(log[i], 1, commit[i]), chosen)

\* An app is given the snapshot unless that says it is too new, and then every committed entry up to the first that does
Given(i) == IF snap[i] > Knows(i) THEN {}
            ELSE (1..base[i]) \cup {k \in (base[i] + 1)..commit[i] : ~StopsAt(i, k)}
NothingHalfRead == \A i \in Nodes : \A k \in Given(i) : log[i][k].r <= Knows(i)

Safe == OneLeader /\ Kept /\ NothingHalfRead

(* Progress *)

Works == \E i \in Nodes : Leads(i) /\ ~TooOld(i) /\ \E k \in 1..commit[i] : log[i][k].t = term[i]

BestUp == {i \in Up : \A j \in Up : \/ LastTerm(log[i]) > LastTerm(log[j])
                                    \/ LastTerm(log[i]) = LastTerm(log[j]) /\ Len(log[i]) >= Len(log[j])}
KnowsLog(j, l) == \A k \in 1..Len(l) : l[k].n <= Knows(j)
\* What a group may be asked for: a majority is up, somebody could be elected, and whoever leads it has a voter that knows everything there is in any log.
\* A node that a change makes a voter does not count for a leader that has not heard of the change.
Able ==
    /\ Electable # {}       \* fails only in a change of voters, and then in today's Raft too: README.md, What it leaves out
    /\ \A b \in Electable : \E j \in Up \cap VotersOf(CfgOf(log[b])) \cap Reach(b) :
         KnowsLog(j, log[b]) /\ Quorum(WouldFollow(j), CfgOf(log[b]))

\* With a gate, a node can win whom too few would follow, and win again.  Random time limits end that, if NoStrangers holds, and terms say nothing.
Room == Gate # "anyone" \/ \A i \in Nodes : term[i] < MaxTerm
NoDeadEnd == Able /\ ~Works => ENABLED Quiet \/ (Gate # "anyone" /\ \E i \in Nodes : term[i] = MaxTerm)
Goes == NoDeadEnd /\ Room
\* A leader that a majority follows, and that has committed, reaches everybody that it sends to
NobodyLeftOut == \A l \in Nodes :
    Leads(l) /\ Quorum(Answer(l), CfgOf(log[l])) /\ (\E k \in 1..commit[l] : log[l][k].t = term[l]) => Targets(l) \cap Up \cap Reach(l) \subseteq Answer(l)
All == Safe /\ Goes /\ NobodyLeftOut

(* This fails, and that is the limit of the design: with a majority up, the group may still wait for a node that knows enough *)
NeverWaits == (\E b \in BestUp : Quorum(Up, CfgOf(log[b]))) /\ ~Works => ENABLED Quiet

(* This fails too, in a change of voters: a node that was away may know nobody who could tell it of the new leader (#4906) *)
NoStrangers == Electable # {} => \E b \in Electable : Quorum(Answer(b), CfgOf(log[b]))

(* These must fail: they show that the model gets there *)
NoCaretaker == \A i \in Nodes : ~Caretaker(i)
NeverFinishes == \A i \in Nodes : Caretaker(i) => \A k \in CfgIdx(log[i]) : log[i][k].t < term[i]
NeverHandedOver == ~\E i, j \in Nodes : Leads(i) /\ ~TooOld(i) /\ Works /\ i # j /\ up[j] /\ TooOld(j) /\ voted[j] = i
=============================================================================
