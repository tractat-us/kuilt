---------------------------- MODULE DelegatedSeat ----------------------------
(***************************************************************************)
(* A host's seats for ONE agent key that may act for a person (#4261).     *)
(*                                                                         *)
(* The agent joins a room showing a delegation, or none. The host judges   *)
(* it, may ask its policy, seats the agent, and records on the seat whose  *)
(* agent it is: the seat's basis. The agent then drops, heals, leaves, and *)
(* comes back: on its held seat, under a new id, on a pass, after a host   *)
(* restart. Meanwhile each delegation can be revoked, heard of, or run     *)
(* out. The question is whether a seat can ever name a person the policy   *)
(* did not vet for it, or go on naming one after the key came back         *)
(* without that person's word.                                             *)
(*                                                                         *)
(* It models SeamRoom.settleSeat and what it calls, as they are at the     *)
(* head of #4449 (69c17fd41a): one settle pass is one atomic step (the room's lock),    *)
(* and whatever the code does outside the lock (the policy, the pin, the   *)
(* window, another exchange) falls between steps. Each past fix is behind  *)
(* a name in Mutants, which takes that fix out again.                      *)
(*                                                                         *)
(* WHAT IS LEFT OUT, each toward the agent as the adversary:               *)
(*  - The agent holds every delegation from the start, and every pass the  *)
(*    host ever signed it and has not run out. The host's own record of    *)
(*    the last pass is a subset of that.                                   *)
(*  - The agent chooses what to show on each Hello, and may show a         *)
(*    delegation the host will judge dead.                                 *)
(*  - A reconnect window may refuse any restore, answer at once, or answer *)
(*    in a later step (a spent `Success`, held by the exchange meanwhile). *)
(* AND NOT toward anyone, so read the results with these in mind:          *)
(*  - One key, one agent persona. Nothing about another key claiming this  *)
(*    one's id (KeyConflict, Decided 18), or a seat restored as another    *)
(*    persona (refusedForPersona).                                         *)
(*  - No revocation of the agent's key or persona by the host, so no       *)
(*    cutoff (Decided 14): only the delegation changes.                    *)
(*  - A revocation is final. A person does not delegate the same scopes    *)
(*    again after revoking them.                                           *)
(*  - A pin lasts until a restart. The code drops it when the delegation   *)
(*    runs out.                                                            *)
(*  - A stale challenge (a newer Hello, a Goodbye) is the exchange         *)
(*    vanishing: Hello replaces it, Abandon removes it. So a spent window  *)
(*    is never left for a stale exchange to settle.                        *)
(***************************************************************************)
EXTENDS Naturals, FiniteSets

CONSTANTS
    Ids,              \* the peer ids the key may claim
    Dels,             \* the delegations in play, a subset of AllDels
    Mutants,          \* the fixes taken out again: see the README
    ReleaseElsewhere, \* "none" | "partitioned" | "all": which seats under ANOTHER id a pass gives up
    SkipOnSpent,      \* whether that release is skipped while the exchange holds a spent window answer
    Durable,          \* whether the host's persona cache survives a restart
    Expiry,           \* whether a delegation may run out
    MaxInFlight,      \* how many exchanges may be open at once
    Watch             \* the ghost tags this run records

NONE == "none"       \* no delegation: the agent as itself
NOPASS == "nopass"
NOWIN == "nowin"
AllDels == {"p1s1", "p1s2", "p2s1"}
PersonOf(b) == IF b = "p2s1" THEN "p2" ELSE "p1"
Persons == {PersonOf(b) : b \in Dels}
Basis == Dels \cup {NONE}

ASSUME Dels \subseteq AllDels
ASSUME ReleaseElsewhere \in {"none", "partitioned", "all"}

VARIABLES
    seat,     \* seat[i] = [st, basis]: what the host holds under id i
    ex,       \* ex[i]: the open exchange under id i, or NoEx
    passes,   \* the bases of the unexpired passes the agent holds
    approved, \* ghost: every basis the policy said yes to for this key
    rstate,   \* per delegation: live, revoked, heard by the host, or told to it and lost
    expired,  \* the delegations that ran out
    pinned,   \* the persons the host's cache holds
    bad       \* ghost: the tags of what went wrong, of those in Watch

vars == <<seat, ex, passes, approved, rstate, expired, pinned, bad>>

NoEx == [phase |-> "noex"]
NoSeat == [st |-> "none", basis |-> NONE]
Lost == {"lostCold", "lostAfterYes", "lostSeated"}
ToldTags == {"SeatedThoughToldCold", "SeatedThoughToldAfterYes", "SeatedThoughToldSeated"}

Held(i) == seat[i].st # "none"
HeldIds == {i \in Ids : Held(i)}
Open(i) == ex[i] # NoEx

\* What the host knows of a delegation: good unless it ran out or the host HEARD it revoked.
HostValid(b) == b \in Dels /\ b \notin expired /\ rstate[b] # "heard"
Judge(b) == IF b # NONE /\ HostValid(b) THEN b ELSE NONE

Note(tags) == bad' = bad \cup (tags \cap Watch)

TypeOK ==
    /\ seat \in [Ids -> [st : {"none", "conn", "part"}, basis : Basis]]
    /\ \A i \in Ids : \/ ex[i] = NoEx
                      \/ ex[i] \in [phase : {"ready", "policy", "pinning"}, standing : Basis,
                                    pass : Basis \cup {NOPASS}, vetted : {"null", "admit", "reject"},
                                    asked : Basis, pinned : BOOLEAN, win : Ids \cup {NOWIN}]
    /\ passes \subseteq Basis
    /\ approved \subseteq Basis
    /\ rstate \in [Dels -> {"live", "revoked", "heard"} \cup Lost]
    /\ expired \subseteq Dels
    /\ pinned \subseteq Persons

Init ==
    /\ seat = [i \in Ids |-> NoSeat]
    /\ ex = [i \in Ids |-> NoEx]
    /\ passes = {}
    /\ approved = {}
    /\ rstate = [b \in Dels |-> "live"]
    /\ expired = {}
    /\ pinned = {}
    /\ bad = {}

(***************************************************************************)
(* The agent.                                                              *)
(***************************************************************************)

\* A Hello and its Proof (handleProof): the delegation is judged, and a pass is checked against it
\* (returnPass). A pass counts only when it was given on the basis just judged.
Hello(i, show, p) ==
    /\ Cardinality({j \in Ids \ {i} : Open(j)}) < MaxInFlight
    /\ LET st == Judge(show) IN
        /\ p = NOPASS \/ (p \in passes /\ (p = st \/ "passNoBasis" \in Mutants))
        /\ ex' = [ex EXCEPT ![i] = [phase |-> "ready", standing |-> st, pass |-> p,
                                    vetted |-> "null", asked |-> NONE, pinned |-> FALSE, win |-> NOWIN]]
        /\ pinned' = IF "pinAtProof" \in Mutants /\ st # NONE THEN pinned \cup {PersonOf(st)} ELSE pinned
    /\ UNCHANGED <<seat, passes, approved, rstate, expired, bad>>

Abandon(i) ==
    /\ Open(i)
    /\ ex' = [ex EXCEPT ![i] = NoEx]
    /\ UNCHANGED <<seat, passes, approved, rstate, expired, pinned, bad>>

(***************************************************************************)
(* One settle pass (settleSeat), and how an exchange ends.                 *)
(***************************************************************************)

\* A seat is (re)affirmed: admitted, restored, taken over, or returned to on a pass.
AffirmTags(seatBasis, st) ==
    (IF seatBasis # st THEN {"SeatNotAsShown"} ELSE {})
    \cup (IF seatBasis # NONE /\ ~HostValid(seatBasis) THEN {"SeatedOnDeadDelegation"} ELSE {})
    \cup (IF seatBasis = NONE THEN {}
          ELSE CASE rstate[seatBasis] = "lostCold" -> {"SeatedThoughToldCold"}
                 [] rstate[seatBasis] = "lostAfterYes" -> {"SeatedThoughToldAfterYes"}
                 [] rstate[seatBasis] = "lostSeated" -> {"SeatedThoughToldSeated"}
                 [] OTHER -> {})

\* The agent is let back in unasked on a pass given on another basis than the one it shows: beside
\* another person's delegation or other scopes, or as itself once the delegation is gone.
PassTags(pass, st) ==
    IF pass = st THEN {}
    ELSE IF st = NONE THEN {"PassOutlivedItsDelegation"}
    ELSE {"PassCarriedToAnotherBasis"}

\* An exchange that proved the key has ended showing st. A seat that names a person on another
\* basis is a stale name: under the claimed id, partitioned under another, or connected under another.
StaleTags(i, st, seats) ==
    UNION {IF seats[j].st = "none" \/ seats[j].basis = NONE \/ seats[j].basis = st THEN {}
           ELSE IF j = i THEN {"StaleNameOwnId"}
           ELSE IF seats[j].st = "part" THEN {"StaleNamePartitioned"}
           ELSE {"StaleNameConnected"} : j \in Ids}

End(i, st, seats, more) ==
    /\ seat' = seats
    /\ ex' = [ex EXCEPT ![i] = NoEx]
    /\ Note(more \cup StaleTags(i, st, seats))

\* The exchange ends outside the lock, with no settle pass to follow: the policy ran out or threw,
\* or the pin failed. A seat that dropped since the last pass is not looked at again.
EndUnsettled(i, st, more) ==
    /\ UNCHANGED seat
    /\ ex' = [ex EXCEPT ![i] = NoEx]
    /\ Note(more \cup (StaleTags(i, st, seat) \ {"StaleNamePartitioned"})
            \cup (IF "StaleNamePartitioned" \in StaleTags(i, st, seat) THEN {"StaleNameLeftUnsettled"} ELSE {}))

Stay(i, e2) == ex' = [ex EXCEPT ![i] = e2]

\* settlePersona: under the lock, a delegation that no longer stands is judged again, and an answer
\* the policy gave about the joiner it was then is dropped.
Rejudge(i) ==
    LET e == ex[i] IN
    /\ Open(i) /\ e.phase = "ready"
    /\ "noRecheckUnderLock" \notin Mutants
    /\ Judge(e.standing) # e.standing
    /\ Stay(i, [e EXCEPT !.standing = NONE,
                         !.vetted = IF "keepVetted" \in Mutants THEN e.vetted ELSE "null"])
    /\ UNCHANGED <<seat, passes, approved, rstate, expired, pinned, bad>>

\* vettedOtherwise: a seat admitted on another basis than the one shown now.
Otherwise(j, st) == Held(j) /\ seat[j].basis # st /\ "restoreKeepsSeat" \notin Mutants

Revoked(i, st) ==
    {j \in (IF "takeoverIgnoresBasis" \in Mutants THEN {i} ELSE Ids) : Otherwise(j, st)}

GrantOK(e, st) ==
    e.pass # NOPASS /\ e.pass \in passes /\ (e.pass = st \/ "passNoBasis" \in Mutants)

\* decideSeat's rules 1 and 4 to 7, for this one key.
Decide(i, held, grantOK) ==
    IF i \in held THEN "restore"
    ELSE IF \E j \in held : seat[j].st = "part" THEN "takeover"
    ELSE IF held # {} THEN "newcomer"
    ELSE IF grantOK THEN "returning"
    ELSE "newcomer"

\* decideUnderRevocation.
Decision(i, e) ==
    IF i \in Revoked(i, e.standing) THEN "release"
    ELSE Decide(i, HeldIds \ Revoked(i, e.standing), GrantOK(e, e.standing))

\* releaseUnshown: give up this key's seats under another id that name a person on another basis
\* than the one shown. As built, the partitioned ones.
Elsewhere(i, st) ==
    {j \in Ids \ {i} : /\ Held(j) /\ seat[j].basis # NONE /\ seat[j].basis # st
                       /\ \/ ReleaseElsewhere = "all"
                          \/ ReleaseElsewhere = "partitioned" /\ seat[j].st = "part"}

Seated(i, b) == [seat EXCEPT ![i] = [st |-> "conn", basis |-> b]]

Pass(i) ==
    LET e == ex[i]
        st == e.standing
        d == Decision(i, e)
        free == HeldIds \ Revoked(i, st)
        seatsOnIt == d \in {"restore", "takeover", "returning"}
                     \/ (d \in {"newcomer", "release"} /\ e.vetted = "admit")
        \* The spent window answer this pass acts on, if it holds one.
        spentActs == \/ d = "restore" /\ e.win = i
                     \/ d = "takeover" /\ e.win \in free /\ seat[e.win].st = "part"
        mayRelease == e.win = NOWIN \/ ~SkipOnSpent
        asNewcomer ==   \* settleNewcomer
            CASE e.vetted = "null" ->
                    /\ Stay(i, [e EXCEPT !.phase = "policy", !.asked = st])
                    /\ UNCHANGED <<seat, passes, bad>>
              [] e.vetted = "admit" ->
                    /\ End(i, st, Seated(i, st), AffirmTags(st, st) \cup {"did:admit"})
                    /\ passes' = passes \cup {st}
              [] OTHER ->
                    /\ End(i, st, seat, {"did:refuse"})
                    /\ UNCHANGED passes
        restore ==
            /\ End(i, st, Seated(i, seat[i].basis), AffirmTags(seat[i].basis, st) \cup {"did:restore"})
            /\ passes' = passes \cup {seat[i].basis}
        takeOver(prev) ==
            /\ End(i, st, [Seated(i, seat[prev].basis) EXCEPT ![prev] = NoSeat],
                   AffirmTags(seat[prev].basis, st) \cup {"did:takeover"})
            /\ passes' = passes \cup {seat[prev].basis}
        \* The window is asked about seat j, outside the lock: a `Success` the next pass acts on, a
        \* refusal, which releases the seat, or an answer acted on at once.
        askWindow(j, now) ==
            \/ /\ Stay(i, [e EXCEPT !.win = j])
               /\ UNCHANGED <<seat, passes, bad>>
            \/ /\ seat' = [seat EXCEPT ![j] = NoSeat]
               /\ UNCHANGED <<ex, passes, bad>>
            \/ now
    IN
    /\ Open(i) /\ e.phase = "ready"
    /\ "noRecheckUnderLock" \in Mutants \/ Judge(st) = st
    /\ UNCHANGED <<approved, rstate, expired, pinned>>
    /\ IF e.win # NOWIN /\ ~spentActs THEN
            \* settleSpentWindow: an answer this pass does not act on ends its seat, if still partitioned.
            /\ seat' = [seat EXCEPT ![e.win] = IF seat[e.win].st = "part" THEN NoSeat ELSE seat[e.win]]
            /\ Stay(i, [e EXCEPT !.win = NOWIN])
            /\ UNCHANGED <<passes, bad>>
       ELSE IF mayRelease /\ Elsewhere(i, st) \ {e.win} # {} THEN
            /\ seat' = [j \in Ids |-> IF j \in Elsewhere(i, st) \ {e.win} THEN NoSeat ELSE seat[j]]
            /\ UNCHANGED <<ex, passes, bad>>
       ELSE IF st # NONE /\ ~e.pinned /\ seatsOnIt /\ "pinAfterSeat" \notin Mutants THEN
            \* pinFirst: the person is pinned before the seat, outside the lock.
            /\ Stay(i, [e EXCEPT !.phase = "pinning"])
            /\ UNCHANGED <<seat, passes, bad>>
       ELSE CASE d = "restore" ->
                    IF seat[i].st = "part" /\ e.win = NOWIN THEN askWindow(i, restore) ELSE restore
              [] d = "takeover" ->
                    IF spentActs THEN takeOver(e.win)
                    ELSE \E prev \in free : seat[prev].st = "part" /\ askWindow(prev, takeOver(prev))
              [] d = "release" ->   \* settleRelease
                    LET after == Decide(i, free \ {i}, GrantOK(e, st))
                        lost == seat[i].basis # NONE /\ seat[i].basis # st /\ "holdSeatUntilPolicy" \notin Mutants
                    IN IF ~lost /\ after = "newcomer" /\ e.vetted # "admit" THEN asNewcomer
                       ELSE /\ seat' = [seat EXCEPT ![i] = NoSeat]
                            /\ UNCHANGED <<ex, passes, bad>>
              [] d = "returning" ->
                    /\ End(i, st, Seated(i, st), AffirmTags(st, st) \cup {"did:returning"} \cup PassTags(e.pass, st))
                    /\ passes' = passes \cup {st}
              [] OTHER -> asNewcomer

\* pinPerson, outside the lock. It may fail, and the joiner is then refused.
PinDone(i) ==
    LET e == ex[i] IN
    /\ Open(i) /\ e.phase = "pinning"
    /\ UNCHANGED <<passes, approved, rstate, expired>>
    /\ \/ /\ pinned' = pinned \cup {PersonOf(e.standing)}
          /\ Stay(i, [e EXCEPT !.phase = "ready", !.pinned = TRUE])
          /\ UNCHANGED <<seat, bad>>
       \/ /\ EndUnsettled(i, e.standing, {})
          /\ UNCHANGED pinned

\* The policy, outside the lock: yes, no, too slow, or a throw.
Policy(i) ==
    LET e == ex[i] IN
    /\ Open(i) /\ e.phase = "policy"
    /\ UNCHANGED <<passes, rstate, expired, pinned>>
    /\ \/ /\ Stay(i, [e EXCEPT !.phase = "ready", !.vetted = "admit"])
          /\ approved' = approved \cup {e.asked}
          /\ UNCHANGED <<seat, bad>>
       \/ /\ Stay(i, [e EXCEPT !.phase = "ready", !.vetted = "reject"])
          /\ UNCHANGED <<seat, approved, bad>>
       \/ /\ EndUnsettled(i, e.standing, {"did:policyGone"})   \* timed out, or threw
          /\ UNCHANGED approved

\* The mutant's pin: after the seat, as #4449 first had it.
LatePin(i) ==
    /\ "pinAfterSeat" \in Mutants
    /\ Held(i) /\ seat[i].basis # NONE
    /\ pinned' = pinned \cup {PersonOf(seat[i].basis)}
    /\ UNCHANGED <<seat, ex, passes, approved, rstate, expired, bad>>

(***************************************************************************)
(* The seat, the passes, the person, the clock, the host.                  *)
(***************************************************************************)

Drop(i) == /\ seat[i].st = "conn"
           /\ seat' = [seat EXCEPT ![i].st = "part"]
           /\ UNCHANGED <<ex, passes, approved, rstate, expired, pinned, bad>>

\* A heartbeat heals a partitioned seat. Nothing is shown, and nothing is asked.
Heal(i) == /\ seat[i].st = "part"
           /\ seat' = [seat EXCEPT ![i].st = "conn"]
           /\ UNCHANGED <<ex, passes, approved, rstate, expired, pinned, bad>>

\* A Goodbye, or the window running out.
Gone(i) == /\ Held(i)
           /\ seat' = [seat EXCEPT ![i] = NoSeat]
           /\ UNCHANGED <<ex, passes, approved, rstate, expired, pinned, bad>>

\* renewGrants: a connected seat is signed a fresh pass, on the basis it was admitted on.
Renew(i) == /\ seat[i].st = "conn"
            /\ passes' = passes \cup {seat[i].basis}
            /\ UNCHANGED <<seat, ex, approved, rstate, expired, pinned, bad>>

PassRunsOut(b) == /\ b \in passes
                  /\ passes' = passes \ {b}
                  /\ UNCHANGED <<seat, ex, approved, rstate, expired, pinned, bad>>

Revoke(b) == /\ rstate[b] = "live"
             /\ rstate' = [rstate EXCEPT ![b] = "revoked"]
             /\ UNCHANGED <<seat, ex, passes, approved, expired, pinned, bad>>

\* The host is told of a revocation. It keeps news of a person it holds, and drops the rest
\* (PersonaCache.hear). The ghost says what the host owed the person when it dropped it.
SeatNames(p) == \E j \in Ids : Held(j) /\ seat[j].basis # NONE /\ PersonOf(seat[j].basis) = p
SaidYes(p) == \E j \in Ids : Open(j) /\ ex[j].vetted = "admit" /\ ex[j].asked # NONE /\ PersonOf(ex[j].asked) = p
Hear(b) ==
    /\ rstate[b] \in {"revoked"} \cup Lost
    /\ rstate' = [rstate EXCEPT ![b] =
            IF PersonOf(b) \in pinned THEN "heard"
            ELSE IF Watch \cap ToldTags = {} THEN "lostCold"
            ELSE IF SeatNames(PersonOf(b)) \/ rstate[b] = "lostSeated" THEN "lostSeated"
            ELSE IF SaidYes(PersonOf(b)) \/ rstate[b] = "lostAfterYes" THEN "lostAfterYes"
            ELSE "lostCold"]
    /\ UNCHANGED <<seat, ex, passes, approved, expired, pinned, bad>>

RunsOut(b) == /\ Expiry /\ b \notin expired
              /\ expired' = expired \cup {b}
              /\ UNCHANGED <<seat, ex, passes, approved, rstate, pinned, bad>>

\* The host restarts: its seats and open exchanges are gone. The agent keeps its passes. A cache
\* that is not durable forgets every person and every revocation, which is then nobody's fault.
Restart ==
    /\ seat' = [i \in Ids |-> NoSeat]
    /\ ex' = [i \in Ids |-> NoEx]
    /\ IF Durable THEN UNCHANGED <<pinned, rstate>>
       ELSE /\ pinned' = {}
            /\ rstate' = [b \in Dels |-> IF rstate[b] = "live" THEN "live" ELSE "revoked"]
    /\ UNCHANGED <<passes, approved, expired, bad>>

Next ==
    \/ \E i \in Ids :
        \/ \E show \in Basis, p \in Basis \cup {NOPASS} : Hello(i, show, p)
        \/ Abandon(i) \/ Rejudge(i) \/ Pass(i) \/ PinDone(i) \/ Policy(i) \/ LatePin(i)
        \/ Drop(i) \/ Heal(i) \/ Gone(i) \/ Renew(i)
    \/ \E b \in Dels : Revoke(b) \/ Hear(b) \/ RunsOut(b)
    \/ \E b \in Basis : PassRunsOut(b)
    \/ Restart

Spec == Init /\ [][Next]_vars

(***************************************************************************)
(* The properties. I1, I5 and I7 are read off the state; the rest are the  *)
(* tags a step leaves in `bad`, one per run (Watch).                       *)
(***************************************************************************)

\* I1. A seat names only what the policy said yes to for this key: a person and scopes, or nobody.
SeatsVetted == \A i \in Ids : Held(i) => seat[i].basis \in approved

\* I5. So does every pass.
PassesVetted == passes \subseteq approved

\* I7. The host holds a person only once its policy has said yes to an agent of theirs.
PinOnlyAfterYes == \A p \in pinned : \E b \in approved : b # NONE /\ PersonOf(b) = p

\* I2, I3, I4, I6, and the reachability checks: nothing watched went wrong.
NoBad == bad = {}
=============================================================================
