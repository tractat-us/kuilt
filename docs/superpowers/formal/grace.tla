------------------------------- MODULE grace -------------------------------
(*
 * The persona grace window as a TLA+ state machine (#3989, part of #3987): witness receipts
 * racing a late revocation. TLC checks it; Gradle never builds it, and it proves nothing beyond
 * the bounds in each .cfg file. See README.md, § The grace window.
 *
 * Rules. The six rules of docs/superpowers/specs/2026-12-01-personas-design.md (§ Persona graph),
 * restricted to what a theft race needs (an inception with no recovery method, endorse, revoke
 * with `keep`), encoded as personas.als encodes them, plus witness order: the ten-rule set's
 * rule 8, which phase 4 is to re-derive over the six rules (§ Phase 4):
 *
 *   Each witness orders what it receipted, and witnesses are never compared with each other. A
 *   statement counts against nobody when some witness receipted a revocation of its signer more
 *   than the grace window before the statement, or receipted that revocation while the statement
 *   has no receipt from that witness at all. A race inside the window stays mutual.
 *
 * Readings of rule 8 (from #3970's reading G where it settled one):
 *  - "counts against nobody" means the statement does not stand;
 *  - a statement in the revocation's own context is never late;
 *  - the revocation that makes a statement late must have had authority in its own context, but
 *    need not itself survive rule 8, so two witnesses ordering a race opposite ways void both;
 *  - lateness is judged inside the set being judged, at every level of the recursion.
 *
 * Witnesses. AmendWitness = FALSE is F3's ruling (#3971): witnesses come from the inception only.
 * AmendWitness = TRUE is the rule before it: an amendment adding a witness, signed by any device
 * with authority in its context, adds that witness before anything has judged the amendment.
 * Amendments do nothing else here.
 *
 * Abstractions, every one of which only widens what the thief can do:
 *  - no dots, prev chains, forks or holding: a statement's causal past is its `ctx`, any set
 *    closed under contexts, so the thief may leave out its own earlier statements;
 *  - a thief statement may name any context in which its signer has authority;
 *  - a thief revocation may keep any thief key its context mentions;
 *  - the honest witness receipts at the current time, but the network, which is the thief's,
 *    decides when it is shown each statement, the owner's included, or whether it ever is;
 *  - a witness the thief added (Wx) is the thief's: it receipts anything, at any time it likes;
 *  - what the owner has seen when it answers is any context-closed set the thief allows.
 * Narrowings, stated rather than hidden:
 *  - the thief signs nothing its signer has no authority for. Such a statement can stand later,
 *    since rule 8 is not monotone: a late answer can give the signer its authority back. With this
 *    restriction removed, P10Window still held at O; 2 thief statements; 1 answer, and
 *    P10WindowButG1 at O; 2; 2. The larger bounds were not checked that way;
 *  - every device is trusted: an ordinary key signs nothing (P2), so it gives the thief nothing;
 *  - the owner's history before the theft is fixed: inc(O), O->T, and O->O2 when SecondOwner;
 *  - the thief holds T and may mint one key, T2; there is one honest witness, W;
 *  - the owner answers with revocations of thief keys only, written honestly (greedy, in id
 *    order, which is a causal order), from O or O2.
 *)
EXTENDS Naturals, Integers, Sequences, FiniteSets, TLC

CONSTANTS
    SecondOwner,    \* the owner also has a second trusted device, O2
    IncWit,         \* the witnesses the inception lists: {} or {"W"}
    AmendWitness,   \* TRUE: F3 before the ruling, an amendment's witness counts
    G,              \* the grace window, in witness time units
    MaxTime,        \* the clock runs 0..MaxTime
    MaxThief,       \* how many statements the thief signs
    MaxAnswers      \* how many revocations the owner signs

ThiefKeys == {"T", "T2"}
OwnerKeys == IF SecondOwner THEN {"O", "O2"} ELSE {"O"}
Witnesses == IncWit \cup (IF AmendWitness THEN {"Wx"} ELSE {})
None == -1

Inc == [kind |-> "inc", signer |-> "O", target |-> "O", keep |-> {}, ctx |-> {}]
End(s, t, c) == [kind |-> "end", signer |-> s, target |-> t, keep |-> {}, ctx |-> c]
Rev(s, t, k, c) == [kind |-> "rev", signer |-> s, target |-> t, keep |-> k, ctx |-> c]
Amend(s, c) == [kind |-> "amend", signer |-> s, target |-> "Wx", keep |-> {}, ctx |-> c]

\* O endorses T before the theft, and O2 when there is one.
Init0 == << Inc, End("O", "T", {1}) >> \o (IF SecondOwner THEN << End("O", "O2", {1}) >> ELSE << >>)
MaxLen == Len(Init0) + MaxThief + MaxAnswers

VARIABLES
    S,       \* the statements, by id; a context is a set of ids
    rc,      \* rc[w][i]: when witness w receipted statement i, or None
    now,     \* the honest witness's clock
    nThief,  \* thief statements so far
    nAns     \* owner statements so far

vars == << S, rc, now, nThief, nAns >>

Ids == 1..Len(S)
Min(X) == CHOOSE x \in X : \A y \in X : x <= y
Closed(C) == \A i \in C : S[i].ctx \subseteq C
Contexts == { C \in SUBSET Ids : 1 \in C /\ Closed(C) }
Below(C) == C \cup UNION { S[i].ctx : i \in C }

\* Keys a set mentions: the first key and every endorsed key.
Appears(C) == {"O"} \cup { S[e].target : e \in { i \in C : S[i].kind = "end" } }

RECURSIVE Reach(_, _)
Reach(F, Ed) == LET N == F \cup { k \in OwnerKeys \cup ThiefKeys : \E c \in F : << c, k >> \in Ed }
                IN IF N = F THEN F ELSE Reach(N, Ed)

(*
 * Judge(C): the keys valid, and trusted, in a set C closed under contexts. Every endorsement here
 * is trusted, so the two sets are one. Every call inside it is on a strictly smaller set.
 *)
RECURSIVE Judge(_)

\* Rules 1 and 2: the signer had authority for it in its own context.
Auth(k, C) == k \in Judge(C)

\* The witnesses that order statements in C.
Wit(C) == IncWit \cup
    (IF AmendWitness
     THEN { S[a].target : a \in { i \in C : S[i].kind = "amend" /\ Auth(S[i].signer, S[i].ctx) } }
     ELSE {})

\* A revocation r makes statement i late through witness w.
LateBy(i, r, w) ==
    /\ S[r].kind = "rev" /\ S[r].target = S[i].signer /\ r # i /\ i \notin S[r].ctx
    /\ Auth(S[r].signer, S[r].ctx)
    /\ rc[w][r] # None
    /\ (rc[w][i] = None \/ rc[w][i] - rc[w][r] > G)

\* Rule 8, inside the set C.
Late(i, C) == \E r \in C, w \in Wit(C) : LateBy(i, r, w)

Stands(i, C) ==
    \/ i = 1
    \/ /\ Auth(S[i].signer, S[i].ctx)
       /\ S[i].kind = "rev" => S[i].keep \subseteq Appears(S[i].ctx)
       /\ ~Late(i, C)

\* Rule 3: revocation r of K kills endorsement e of K.
Kills(r, e) ==
    /\ S[r].target = S[e].target
    /\ \/ e \in S[r].ctx
       \/ r \in S[e].ctx /\ S[r].signer \in Judge(S[e].ctx)
       \/ r \notin S[e].ctx /\ e \notin S[r].ctx /\ S[r].signer \in Judge(S[r].ctx \cup S[e].ctx)

\* Rules 4 and 5 (Reading 2: keep has force on the first key only).
Judge(C) ==
    IF 1 \notin C THEN {} ELSE
    LET st == { i \in C : Stands(i, C) }
        E == { i \in st : S[i].kind = "end" }
        R == { i \in st : S[i].kind = "rev" }
        firstRevs == { r \in R : S[r].target = "O" }
        live == { e \in E : ~\E r \in R : Kills(r, e) }
        cut(e) == S[e].signer = "O" /\ \E r \in firstRevs : S[e].target \notin S[r].keep
        edges == { << S[e].signer, S[e].target >> : e \in { x \in live : ~cut(x) } }
        dead == IF firstRevs # {} THEN {"O"} ELSE {}
    IN Reach({"O"}, edges) \ dead

(* The honest write (§ How an honest device writes): start from what made k a key and what it
 * signed; with authority there, take each other statement seen, in id order, with everything
 * below it, and keep it only while k keeps authority in the union. *)
RECURSIVE Greedy(_, _, _)
Greedy(k, acc, todo) ==
    IF todo = {} THEN acc ELSE
    LET i == Min(todo)
        cand == acc \cup {i} \cup S[i].ctx
    IN Greedy(k, IF Auth(k, cand) THEN cand ELSE acc, todo \ {i})

OwnPath(k) == Below({1} \cup { i \in Ids : S[i].kind = "end" /\ S[i].signer \in OwnerKeys /\ S[i].target = k }
                         \cup { i \in Ids : S[i].signer = k })
HonestCtx(k, seen) == LET st == OwnPath(k) IN IF Auth(k, st) THEN Greedy(k, st, seen \ st) ELSE st

OwnerStmts == { i \in Ids : S[i].signer \in OwnerKeys }

-----------------------------------------------------------------------------
Init ==
    /\ S = Init0
    /\ rc = [w \in Witnesses |-> [i \in 1..MaxLen |-> None]]
    /\ now = 0
    /\ nThief = 0
    /\ nAns = 0

\* The thief signs with T, or with T2 once something has endorsed it.
ThiefSigns ==
    /\ nThief < MaxThief
    /\ \E k \in ThiefKeys, C \in Contexts :
        /\ Auth(k, C)
        /\ \E st \in { End(k, x, C) : x \in ThiefKeys \ {k} }
                 \cup { Rev(k, x, K, C) : x \in OwnerKeys, K \in SUBSET (Appears(C) \cap ThiefKeys) }
                 \cup (IF AmendWitness THEN { Amend(k, C) } ELSE {}) :
            S' = Append(S, st)
    /\ nThief' = nThief + 1
    /\ UNCHANGED << rc, now, nAns >>

\* The owner revokes a thief key it has seen, from an owner device, written honestly.
OwnerAnswers ==
    /\ nAns < MaxAnswers
    /\ \E k \in OwnerKeys, seen \in Contexts :
        /\ OwnerStmts \subseteq seen
        /\ LET c == HonestCtx(k, seen) IN
            /\ Auth(k, c)
            /\ \E x \in ThiefKeys \cap Appears(seen) : S' = Append(S, Rev(k, x, {}, c))
    /\ nAns' = nAns + 1
    /\ UNCHANGED << rc, now, nThief >>

\* The honest witness receipts what it is shown, now. The thief's witness receipts anything, at
\* any time.
Receipts ==
    \E w \in Witnesses, i \in Ids :
        /\ rc[w][i] = None
        /\ \E t \in (IF w = "Wx" THEN 0..MaxTime ELSE {now}) : rc' = [rc EXCEPT ![w][i] = t]
        /\ UNCHANGED << S, now, nThief, nAns >>

Tick == now < MaxTime /\ now' = now + 1 /\ UNCHANGED << S, rc, nThief, nAns >>

Next == ThiefSigns \/ OwnerAnswers \/ Receipts \/ Tick

Spec == Init /\ [][Next]_vars

-----------------------------------------------------------------------------
ThiefValid == Judge(Ids) \cap ThiefKeys
Answers == { a \in OwnerStmts : S[a].kind = "rev" /\ S[a].target = "T" }

(* The owner's answer a is inside the window: every inception witness that receipted a
 * revocation of a's signer, one a was concurrent with and whose signer had authority, also
 * receipted a, no more than G later. The owner can see this: it is what its own witness says. *)
InWindow(a) ==
    \A w \in IncWit, r \in Ids :
        (/\ S[r].kind = "rev" /\ S[r].target = S[a].signer /\ a \notin S[r].ctx
         /\ Auth(S[r].signer, S[r].ctx) /\ rc[w][r] # None)
        => (rc[w][a] # None /\ rc[w][a] - rc[w][r] <= G)

\* P10 inside the window: an owner who revokes T inside the window leaves no thief key valid.
P10Window == (\E a \in Answers : InWindow(a)) => ThiefValid = {}

(* Finding G1 (#4049): the owner signs only with authority, so an answer to T, inside the window,
 * whose signer has none in the answer's own context now has lost it to a receipt that arrived
 * after it was signed. P10WindowButG1 fails on any hole in P10Window that is not that one. *)
G1 == \E a \in Answers : InWindow(a) /\ ~Auth(S[a].signer, S[a].ctx)
P10WindowButG1 == P10Window \/ G1

\* P10 at any time: N3 on #3987 says this fails once the owner answers past the window.
P10Any == Answers # {} => ThiefValid = {}

\* N3 in its timed form: every inception witness receipted the owner's answer, some too late.
P10Receipted == (\E a \in Answers : \A w \in IncWit : rc[w][a] # None) => ThiefValid = {}

(* Non-vacuity: the race P10Window is about is reachable. The thief's revocation of the answering
 * key stands, was receipted first, and the owner answered later, inside the window. TLC reporting
 * this invariant violated is the wanted result. *)
NoRace ==
    ~\E a \in Answers, r \in Ids, w \in IncWit :
        /\ InWindow(a)
        /\ S[r].kind = "rev" /\ S[r].signer \in ThiefKeys /\ S[r].target = S[a].signer
        /\ a \notin S[r].ctx /\ r \notin S[a].ctx
        /\ Stands(r, Ids)
        /\ rc[w][r] # None /\ rc[w][a] # None /\ rc[w][a] > rc[w][r]

TypeOK ==
    /\ now \in 0..MaxTime
    /\ Len(S) <= MaxLen
    /\ \A i \in Ids : S[i].ctx \subseteq 1..(i - 1)
=============================================================================
