--------------------------- MODULE HostStatements ---------------------------
(* What one member of a room comes to believe about the others, from what its host says (#4425,
   #4426). ProVerif, in ../host-statements.pv, proves who said a statement. This model is about when:
   a true statement shown late, twice or out of order.

   ONE WATCHER is enough. The host does nothing because of what a member believes, so members do not
   affect each other. A watcher whose first Hello comes late is the newcomer that saw no history; one
   that says Hello again is the member whose link dropped.

   THE HOST numbers admissions in one run from 1, and numbers what it says about each admission from
   1. A restart begins a new run, at 1 again, under the same key and room. Its entries and notices are
   signed, so a statement is delivered only if the host made it, except where SignNotices is off.

   THE NETWORK is one of two:
     "attacker"  anything ever said may be delivered at any time, any number of times, or never;
     "fifo"      the host as built: one FIFO lane per member for what happens after it was seated, and
                 a burst that answers its Hello. Lane and burst interleave. A dropped link loses what
                 was on both. This network checks that the rules refuse nothing an honest host says.

   LEFT OUT, since order cannot change them: that a member was replaced, and a member's own Goodbye.
   An admission that was replaced never comes back, so the host's word for it is true for good, and
   ProVerif's N2 and N6 bind it to that admission. A Goodbye can be out of date, when the member is
   given the same seat again; it names the exchange it was said after, and N7 is that.

   Each fix is a switch, so a run without it shows what it is for. *)
EXTENDS Naturals, Sequences, FiniteSets, TLC

CONSTANTS
    Net,             \* "attacker" or "fifo"
    Peers,           \* the peer ids members sit under; two admissions may share one
    MaxSeats,        \* admissions in one run
    MaxNotices,      \* pauses and unpauses of one admission, before it leaves
    MaxRuns,         \* 1 leaves the host restart out
    MaxHellos,       \* the watcher's Hellos
    Copies,          \* how often the host may answer one Hello: 2 when it reads a second copy of it
    MaxHeld,         \* statements held for a Welcome
    SignNotices,     \* the host signs Farewell, Paused and Unpaused
    NumberSeats,     \* entries and notices name the admission they are about
    NumberNotices,   \* a notice is numbered, and only a later one is taken
    NameRun,         \* every statement names the host's run
    LiveList,        \* the signed Welcome lists the admissions that are live, with their last notice
    HoldForWelcome,  \* between its Hello and the Welcome answering it, a member holds statements
    Resend           \* the burst repeats each member's last notice

VARIABLES
    run, ctr,        \* the host's run, and how many it has admitted in it
    seats,           \* every admission ever: [r, no, p, n, k]
    said,            \* every entry, notice and Welcome the host ever made
    answered,        \* the host's answers so far, Copies for each Hello up to the one it last answered
    member,          \* the host holds the watcher, so it enqueues to its lane
    lane, burst,     \* "fifo" only
    w,               \* what the watcher keeps
    \* History the watcher does not have, for the properties.
    seenLeft,        \* admissions whose Farewell the watcher took
    goneBefore,      \* admissions that had ended when the Welcome it last took was made
    floors,          \* the last notice of each live admission when that Welcome was made
    falseLeft, stale, forged

host == <<run, ctr, seats, said, answered, member>>
hist == <<seenLeft, goneBefore, floors, falseLeft, stale, forged>>
vars == <<run, ctr, seats, said, answered, member, lane, burst, w,
          seenLeft, goneBefore, floors, falseLeft, stale, forged>>

Max(a, b) == IF a > b THEN a ELSE b
Id(x) == <<x.r, x.no>>
Live(s) == s.k \in {"up", "paused"}
Entry(s) == [t |-> "entry", r |-> s.r, no |-> s.no, p |-> s.p]
Notice(s) == [t |-> "notice", r |-> s.r, no |-> s.no, p |-> s.p, n |-> s.n, k |-> s.k]
IdsGone == {Id(s) : s \in {x \in seats : ~Live(x)}}

NoOne == [hello |-> 0, got |-> 0, down |-> FALSE, run |-> 0, high |-> 0,
          expected |-> {}, roster |-> {}, pend |-> {}, left |-> {}, held |-> <<>>]

Init ==
    /\ run = 1 /\ ctr = 0 /\ seats = {} /\ said = {} /\ answered = 0 /\ member = FALSE
    /\ lane = <<>> /\ burst = <<>> /\ w = NoOne
    /\ seenLeft = {} /\ goneBefore = {} /\ floors = {} /\ falseLeft = {}
    /\ stale = FALSE /\ forged = FALSE

---------------------------------------------------------------------------
(* The watcher's rules. Each takes a bundle z = [w, sl, fl, st]: the watcher, and the history a
   statement can add to. *)

\* Only a variant judging entries as the ruling words it keeps this.
Remember(left, no) == IF LiveList THEN {} ELSE left \cup {no}
RunOk(v, s) == ~NameRun \/ v.run = 0 \/ s.r = v.run
Expected(v, no) == {x \in v.expected : x.no = no}
Floor(v, no) == IF Expected(v, no) = {} THEN 0 ELSE (CHOOSE x \in Expected(v, no) : TRUE).n
At(v, p) == {m \in v.roster : m.p = p}

\* The roster row a notice is about: by peer id alone today, by the admission it names in the design.
About(v, s) == {m \in v.roster : m.p = s.p /\ (NumberSeats => (m.no = s.no /\ (NameRun => m.r = s.r)))}

TakeNotice(z, s) ==
    LET v == z.w
        rows == About(v, s)
        m == CHOOSE x \in rows : TRUE
        fresh == ~NumberNotices \/ (s.n > m.n /\ s.n >= m.floor)
        waiting == NumberSeats /\ LiveList /\ Expected(v, s.no) /= {}
        kept == {x \in v.pend : x.no = s.no}
        later == \A x \in kept : ~NumberNotices \/ s.n > x.n
        sl == IF s.k = "left" THEN z.sl \cup {Id(s)} ELSE z.sl
        wrong == Id(m) /= Id(s)
        old == s.n < m.n \/ \E f \in floors : f.id = Id(s) /\ s.n < f.n
    IN  IF ~RunOk(v, s) THEN z
        ELSE IF rows /= {} THEN
            IF ~fresh THEN z
            ELSE IF s.k = "left" THEN
                [z EXCEPT !.w.roster = @ \ rows, !.w.left = Remember(@, s.no), !.sl = sl,
                          !.fl = IF Id(m) \in IdsGone THEN @ ELSE @ \cup {Id(m)}]
            ELSE [z EXCEPT !.w.roster = (@ \ rows) \cup {[m EXCEPT !.k = s.k, !.n = s.n]},
                           !.st = @ \/ wrong \/ old]
        ELSE IF waiting THEN
            IF s.k = "left" THEN [z EXCEPT !.w.expected = @ \ Expected(v, s.no), !.w.pend = @ \ kept, !.sl = sl]
            ELSE IF later /\ s.n >= Floor(v, s.no) THEN [z EXCEPT !.w.pend = (@ \ kept) \cup {s}]
            ELSE z
        \* A Farewell for an admission it never held: a later copy of that entry is refused.
        ELSE IF s.k = "left" /\ NumberSeats THEN
            [z EXCEPT !.w.high = Max(@, s.no), !.w.left = Remember(@, s.no), !.sl = sl]
        ELSE z

TakeEntry(z, s) ==
    LET v == z.w
        cur == At(v, s.p)
        fits ==
            IF ~NumberSeats THEN cur = {}
            ELSE /\ \A m \in cur : s.no > m.no
                 /\ IF LiveList THEN Expected(v, s.no) /= {} \/ s.no > v.high
                    ELSE s.no \notin v.left        \* the ruling as worded: remember each one seen leaving
        row == [r |-> s.r, no |-> s.no, p |-> s.p, n |-> 0, k |-> "up", floor |-> Floor(v, s.no)]
        z1 == [z EXCEPT !.w.roster = (@ \ cur) \cup {row},
                        !.w.expected = @ \ Expected(v, s.no),
                        !.w.high = Max(@, s.no),
                        !.w.pend = {x \in @ : x.no /= s.no},
                        !.fl = @ \cup ({Id(m) : m \in cur} \ IdsGone)]
        kept == {x \in v.pend : x.no = s.no}
    IN  IF ~RunOk(v, s) \/ ~fits THEN z
        ELSE IF kept = {} THEN z1 ELSE TakeNotice(z1, CHOOSE x \in kept : TRUE)

Take(z, s) == IF s.t = "entry" THEN TakeEntry(z, s) ELSE TakeNotice(z, s)

RECURSIVE TakeAll(_, _)
TakeAll(z, q) == IF q = <<>> THEN z ELSE TakeAll(Take(z, Head(q)), Tail(q))

\* The Welcome answering the latest Hello. Today's burst also ends by dropping whoever it did not name;
\* that is given to every variant here, as if it were exact, so a variant without LiveList differs
\* only in how it judges an entry.
AfterWelcome(z, s) ==
    LET v == z.w
        fresh == v.run \notin {0, s.r}
        listed(m) == \E x \in s.live : x.no = m.no
        stays(m) == (NameRun => m.r = s.r) /\ (listed(m) \/ m.no > s.asof)
        keep == {[m EXCEPT !.floor = IF listed(m) THEN (CHOOSE x \in s.live : x.no = m.no).n ELSE 0] :
                    m \in {x \in v.roster : stays(x)}}
    IN  [z EXCEPT !.w.got = s.h, !.w.run = s.r, !.w.roster = keep, !.w.pend = {}, !.w.held = <<>>,
                  !.w.high = IF fresh THEN s.asof ELSE Max(@, s.asof),
                  !.w.left = IF fresh /\ NameRun THEN {} ELSE @,
                  !.w.expected = {x \in s.live : \A m \in keep : m.no /= x.no},
                  !.fl = @ \cup ({Id(m) : m \in {x \in v.roster : ~stays(x)}} \ IdsGone)]

Bundle == [w |-> w, sl |-> seenLeft, fl |-> falseLeft, st |-> stale]
Settle(z) ==
    /\ w' = z.w /\ seenLeft' = z.sl /\ falseLeft' = z.fl /\ stale' = z.st

Waiting == w.got < w.hello

Hear(s) ==
    /\ w.hello > 0
    /\ IF s.t = "welcome" THEN
           IF s.h = w.hello /\ Waiting THEN
               \* The held statements are judged after the Welcome, in the order they came.
               /\ Settle(TakeAll(AfterWelcome(Bundle, s), w.held))
               /\ goneBefore' = s.gone
               /\ floors' = {[id |-> <<s.r, x.no>>, n |-> x.n] : x \in s.live}
           ELSE UNCHANGED <<w, seenLeft, falseLeft, stale, goneBefore, floors>>
       ELSE /\ UNCHANGED <<goneBefore, floors>>
            /\ IF HoldForWelcome /\ Waiting
               THEN /\ Len(w.held) < MaxHeld
                    /\ Net = "attacker" => \A i \in DOMAIN w.held : w.held[i] /= s
                    /\ w' = [w EXCEPT !.held = Append(@, s)]
                    /\ UNCHANGED <<seenLeft, falseLeft, stale>>
               ELSE Settle(Take(Bundle, s))

---------------------------------------------------------------------------
(* The host. *)
\* Only the attacker's network reads what was said, so only it pays for it.
Record(s) == said' = IF Net = "attacker" THEN said \cup {s} ELSE said
Enqueue(s) == lane' = IF Net = "fifo" /\ member THEN Append(lane, s) ELSE lane

Seat(p) ==
    /\ ctr < MaxSeats
    /\ \A s \in seats : Live(s) => s.p /= p
    /\ LET s == [r |-> run, no |-> ctr + 1, p |-> p, n |-> 0, k |-> "up"]
       IN  /\ ctr' = ctr + 1 /\ seats' = seats \cup {s}
           /\ Record(Entry(s)) /\ Enqueue(Entry(s))
    /\ UNCHANGED <<run, answered, member, burst, w, hist>>

Say(s, k) ==
    LET t == [s EXCEPT !.n = @ + 1, !.k = k]
    IN  /\ seats' = (seats \ {s}) \cup {t}
        /\ Record(Notice(t)) /\ Enqueue(Notice(t))
        /\ UNCHANGED <<run, ctr, answered, member, burst, w, hist>>

Pause(s) == Live(s) /\ s.n < MaxNotices /\ Say(s, IF s.k = "up" THEN "paused" ELSE "up")
Leave(s) == Live(s) /\ Say(s, "left")

\* The process dies: every seat ends and nobody is told. The next run holds the same key and room.
Restart ==
    /\ run < MaxRuns
    /\ run' = run + 1 /\ ctr' = 0 /\ member' = FALSE
    /\ seats' = {IF Live(s) THEN [s EXCEPT !.k = "dead"] ELSE s : s \in seats}
    /\ lane' = <<>> /\ burst' = <<>>
    /\ w' = [w EXCEPT !.down = @ \/ w.hello > 0]
    /\ UNCHANGED <<said, answered, hist>>

\* Made in one critical section: the list, the count, and the seats the burst will name. A second answer to
\* one Hello is a Welcome and a burst of its own (#4917). The watcher takes the first Welcome that comes.
Answer ==
    /\ answered < Copies * w.hello
    /\ LET now == {s \in seats : Live(s)}
           v == [t |-> "welcome", h |-> w.hello, r |-> run, asof |-> ctr,
                 live |-> {[no |-> s.no, n |-> s.n] : s \in now}, gone |-> IdsGone]
           order == CHOOSE q \in [1..Cardinality(now) -> {s.no : s \in now}] :
                        \A i, j \in DOMAIN q : i < j => q[i] < q[j]
       IN  /\ Record(v)
           /\ burst' = IF Net = "fifo"
                       THEN burst \o <<v>> \o [i \in DOMAIN order |-> [t |-> "todo", r |-> run, no |-> order[i]]]
                       ELSE burst
    /\ answered' = Max(answered, Copies * (w.hello - 1)) + 1 /\ member' = TRUE
    /\ UNCHANGED <<run, ctr, seats, lane, w, hist>>

---------------------------------------------------------------------------
(* The watcher says Hello: first, or again. The host answers later, so what happens between is in the
   answer. *)
Hello ==
    /\ w.hello < MaxHellos
    /\ w' = [w EXCEPT !.hello = @ + 1, !.down = FALSE, !.held = <<>>]
    /\ UNCHANGED <<host, lane, burst, hist>>

DropLink ==
    /\ Net = "fifo" /\ w.hello > 0 /\ w.hello < MaxHellos /\ ~w.down
    /\ lane' = <<>> /\ burst' = <<>> /\ w' = [w EXCEPT !.down = TRUE]
    /\ UNCHANGED <<host, hist>>

\* The burst reads each member when it comes to it, then sends: a lane frame can go between.
Resolve ==
    /\ burst /= <<>> /\ Head(burst).t = "todo"
    /\ LET s == CHOOSE x \in seats : Id(x) = Id(Head(burst))
           out == IF ~Live(s) THEN <<>>
                  ELSE <<Entry(s)>> \o (IF Resend /\ s.n > 0 THEN <<Notice(s)>> ELSE <<>>)
       IN  burst' = out \o Tail(burst)
    /\ UNCHANGED <<host, lane, w, hist>>

HearLane == lane /= <<>> /\ Hear(Head(lane)) /\ lane' = Tail(lane) /\ UNCHANGED <<host, burst, forged>>
HearBurst ==
    /\ burst /= <<>> /\ Head(burst).t /= "todo"
    /\ Hear(Head(burst)) /\ burst' = Tail(burst) /\ UNCHANGED <<host, lane, forged>>

\* The attacker shows anything the host ever said.
Show == Net = "attacker" /\ \E s \in said : Hear(s) /\ UNCHANGED <<host, lane, burst, forged>>

\* Under the host's peer id, with no signature to make.
Forge ==
    /\ Net = "attacker" /\ ~SignNotices /\ ~Waiting
    /\ \E m \in w.roster, k \in {"up", "paused", "left"} :
         LET s == [t |-> "notice", r |-> m.r, no |-> m.no, p |-> m.p, n |-> m.n + 1, k |-> k]
         IN  /\ s \notin said /\ m.n < MaxNotices /\ Hear(s) /\ forged' = TRUE
    /\ UNCHANGED <<host, lane, burst>>

Next ==
    \/ \E p \in Peers : Seat(p)
    \/ \E s \in seats : Pause(s) \/ Leave(s)
    \/ Restart \/ Answer \/ Hello \/ DropLink \/ Resolve \/ HearLane \/ HearBurst \/ Show \/ Forge

Spec == Init /\ [][Next]_vars

---------------------------------------------------------------------------
(* Properties. *)
RosterIds == {Id(m) : m \in w.roster}

\* H1, the ruling: an admission the watcher has seen leave is never on its roster again.
NoReturn == RosterIds \cap seenLeft = {}
\* H2, the newcomer: nor is one that had ended before its latest Welcome was made.
NoGhost == ~Waiting => RosterIds \cap goneBefore = {}
\* H3: it drops nobody the host still holds.
NoFalseLeave == falseLeft = {}
\* H4: a pause or unpause it takes is about the admission it lists, no older than one it already took,
\* and no older than its latest Welcome.
NoStaleNotice == ~stale
\* H5: it takes no notice the host did not make.
NoForgery == ~forged
\* H6, "fifo" only: with everything delivered, it believes exactly what the host holds.
AtRest ==
    (Net = "fifo" /\ lane = <<>> /\ burst = <<>> /\ w.hello > 0 /\ ~Waiting /\ ~w.down)
        => {[r |-> m.r, no |-> m.no, p |-> m.p, k |-> m.k] : m \in w.roster}
           = {[r |-> s.r, no |-> s.no, p |-> s.p, k |-> s.k] : s \in {x \in seats : Live(x)}}

\* The design's rows check these together.
Safe == NoReturn /\ NoGhost /\ NoFalseLeave /\ NoStaleNotice /\ NoForgery

\* Controls: each is reached, so VIOLATED is the wanted verdict. A member is back under the same peer id
\* after the watcher saw it leave; a newcomer took an entry off its first Welcome's list; a pause ended;
\* the watcher went over to the host's next run and holds somebody there.
NeverCameBack == ~\E m \in w.roster, s \in seats : Id(s) \in seenLeft /\ s.r = m.r /\ s.p = m.p /\ s.no < m.no
NeverFromList == ~(w.got = 1 /\ \E m \in w.roster, f \in floors : Id(m) = f.id)
NeverUnpaused == ~\E m \in w.roster : m.k = "up" /\ m.n = 2
NeverNewRun == ~\E m \in w.roster, i \in goneBefore : i[1] < m.r

Symmetry == Permutations(Peers)
=============================================================================
