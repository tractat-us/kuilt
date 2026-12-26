--------------------------- MODULE CompositeOrder ---------------------------
(* One sender, A, and one receiver, B, joined by two plies. The rules are in
   docs/architecture/composite-order.md; README.md says what is modelled.

   Each end has its own state, and nothing here is shared between them but the
   frames. A name an end uses for a link is one it made up or one it was told.

   ab[p] holds what A has queued on ply p and B has not read: A's own queue,
   the ply's buffers, the wire, and what the ply has delivered to B. One
   sequence is enough, since a link is first in, first out. A link that is lost
   keeps any prefix of it: what had been delivered. The rest is gone.
   Anything may sit unread for ever, which is what a stalled ply is. *)
EXTENDS Naturals, Sequences, FiniteSets, TLC

CONSTANTS Plies, MaxCalls, MaxDowns, MaxUps, MaxCancels, MaxRefusals,
          MaxARuns, MaxBRuns, MaxOthers, MaxForgets, MaxAsks, MaxLosses, MaxSlowRefusals,
          (* The design, one switch to a rule. FALSE takes the rule out. *)
          Echo,        \* A uses a link only once B has echoed A's name for it
          FreshNames,  \* each new link gets a new name, and not its ply's
          Retry,       \* a control frame the ply refuses keeps its place, and is tried again
          RetryKept,   \* one that is asked for while the ply is still refusing the frame is not forgotten
          CountHello,  \* B waits for a link from its Hello on, and not only from its Start
          LiveList,    \* B asks the ply whom it lists now, and does not go by its own copy alone
          StartAgain,  \* A says it again when B has a new name for the link, though A saw no change
          SendStart,   \* A says with which number a link starts
          LeaveMark,   \* a copy that is withdrawn or refused leaves a Start for the number after it
          HighWater,   \* a count begins at the highest number A has used
          SayFirst,    \* a Start says with which number the count began, if A is sure that B was sent nothing before
          NameRun,     \* B heeds a Start only if it is for its own run
          RunInData,   \* Data says which run of B it is for, and B refuses one for another
          AskAgain,    \* a link that has had no answer is asked about
          OwnUp,       \* A is not sure of a run that it has sent to and forgotten
          OneLock,     \* a call takes its number and its place on every link in one step
          EveryPly,    \* a sendTo goes on every ply
          RunsOverlap, \* a run lasts until its last link ends, whoever else appears
          AskKeeps,    \* a question from B does not take a link out of use
          KeepGone,    \* B remembers whose a link was after it has gone, until another Hello comes on it
          AllRuns,     \* a send goes to every run of the id that has a link
          NameLink,    \* Data names the link it was sent on, and B checks it
          (* Ways to hold off a late Hello of a dead run. The design has none of them (#4544). *)
          RefuseGone,  \* a run that another has replaced on a link may not come back on it
          Challenge,   \* a link changes hands only once the new run has said a name made after its first Hello
          OnlyNamed,   \* Start and Data name the link they were sent on, and any other link's are ignored
          (* What a ply promises. FALSE lets it do worse. *)
          ReadsFirst,  \* B learns that a link has gone only after reading what it brought
          SeenSwap,    \* at least one end sees that a link was replaced
          LateHellos,  \* without SwapInOrder: only a Hello can be that late
          SwapInOrder  \* what an old link delivered is read before the new link's frames

VARIABLES a, b, net, used, ghost
vars == <<a, b, net, used, ghost>>

Runs == 1..(IF MaxARuns > MaxBRuns THEN MaxARuns ELSE MaxBRuns)
None == 0
NoClaim == [run |-> None, name |-> None]
Max(x, y) == IF x > y THEN x ELSE y
Prefixes(s) == {SubSeq(s, 1, k) : k \in 0..Len(s)}

Hello(run, name, echo) == [t |-> "Hello", run |-> run, name |-> name, echo |-> echo]
(* `first` is the first number that run `to` of B was ever sent, or 0 if A cannot say. *)
Start(name, from, to, first) == [t |-> "Start", name |-> name, from |-> from, to |-> to, first |-> first]
(* `to` is the run of B it was meant for. `c` is the call, which is not on the wire: B only checks itself by it. *)
Data(to, name, n, c) == [t |-> "Data", to |-> to, name |-> name, n |-> n, c |-> c]
Carries(s, c) == \E i \in 1..Len(s) : s[i].t = "Data" /\ s[i].c = c
Without(s, c) ==
    IF LeaveMark THEN [i \in 1..Len(s) |-> IF s[i].t = "Data" /\ s[i].c = c
                                          THEN Start(s[i].name, s[i].n + 1, s[i].to, 0) ELSE s[i]]
    ELSE SelectSeq(s, LAMBDA i : i.t # "Data" \/ i.c # c)

FreshA(run) == [run |-> run,
                sees |-> [p \in Plies |-> FALSE],    \* A's copy of the ply's `peers`
                name |-> [p \in Plies |-> None],     \* A's name for the link
                usable |-> [p \in Plies |-> FALSE],
                peer |-> [p \in Plies |-> None],     \* the run and the name in B's last Hello
                peerName |-> [p \in Plies |-> None],
                claim |-> [p \in Plies |-> NoClaim], \* a run that has said Hello and not yet proved itself
                gone |-> [p \in Plies |-> {}],       \* the runs that another has replaced on the link
                counts |-> [r \in Runs |-> FALSE],   \* the runs of B it keeps a count for
                last |-> [r \in Runs |-> 0],         \* the last number used for each run of B
                first |-> [r \in Runs |-> 0],        \* the number its count began with, or 0
                high |-> 0,
                forgot |-> {},                       \* the runs whose count it has dropped
                latest |-> None,
                todo |-> {}]                         \* only without OneLock
FreshB(run) == [run |-> run,
                sees |-> [p \in Plies |-> FALSE],
                name |-> [p \in Plies |-> None],
                peer |-> [p \in Plies |-> None],
                peerName |-> [p \in Plies |-> None],
                claim |-> [p \in Plies |-> NoClaim],
                gone |-> [p \in Plies |-> {}],
                started |-> [p \in Plies |-> FALSE],
                passed |-> [p \in Plies |-> 0],      \* how far this link has got
                last |-> [r \in Runs |-> 0],         \* the last number delivered, or given up
                held |-> [r \in Runs |-> {}],
                heard |-> <<>>]

(* The link's queue at A, apart from ab only while a refusal is under way or has not been tried again. *)
Flowing == [st |-> "flowing", asked |-> FALSE, items |-> <<>>]

Init ==
    /\ a = FreshA(1)
    /\ b = FreshB(1)
    /\ net = [aUp |-> [p \in Plies |-> FALSE], bUp |-> [p \in Plies |-> FALSE],
              ab |-> [p \in Plies |-> <<>>], ba |-> [p \in Plies |-> <<>>],
              old |-> [p \in Plies |-> <<>>], oldBa |-> [p \in Plies |-> <<>>],
              own |-> [p \in Plies |-> Flowing]]
    /\ used = [calls |-> 0, downs |-> 0, ups |-> 0, cancels |-> 0, refusals |-> 0,
             others |-> 0, forgets |-> 0, asks |-> 0, losses |-> 0, slow |-> 0,
               aNames |-> 0, bNames |-> 0]
    \* late: plies that missed a call. swapped: a link was replaced unseen since the last call.
    \* owesA, owesB: plies that have lost a Hello, and on which that end has done nothing since that asks again.
    /\ ghost = [bad |-> {}, late |-> {}, swapped |-> FALSE, sent |-> 0, owesA |-> {}, owesB |-> {}]

(* A frame put on a dead link goes nowhere. One that A queues while the ply is refusing another waits behind it, in
   A's own queue. That it was queued asks for another try, and so does anything that A queues on a link that is blocked. *)
Joined(n, p) == n.aUp[p] /\ n.bUp[p]
PutA(n, p, items) ==
    IF items = <<>> THEN n
    ELSE CASE n.own[p].st = "refusing" -> [n EXCEPT !.own[p].items = @ \o items, !.own[p].asked = TRUE]
           [] n.own[p].st = "blocked" -> [n EXCEPT !.own[p] = Flowing,
                                                   !.ab[p] = IF Joined(n, p) THEN @ \o n.own[p].items \o items ELSE @]
           [] OTHER -> IF Joined(n, p) THEN [n EXCEPT !.ab[p] = @ \o items] ELSE n
PutB(n, p, items) == IF Joined(n, p) THEN [n EXCEPT !.ba[p] = @ \o items] ELSE n

----------------------------------------------------------------------------
(* The plies. Each end loses a link in its own time. *)

ADown(p) ==
    /\ net.aUp[p]
    /\ net.bUp[p] => used.downs < MaxDowns
    /\ \E toB \in Prefixes(net.ab[p]), toA \in Prefixes(net.ba[p]) :
        net' = [net EXCEPT !.aUp[p] = FALSE, !.ab[p] = toB, !.ba[p] = toA]
    /\ used' = IF net.bUp[p] THEN [used EXCEPT !.downs = @ + 1] ELSE used
    /\ UNCHANGED <<a, b, ghost>>

BDown(p) ==
    /\ net.bUp[p]
    /\ net.aUp[p] => used.downs < MaxDowns
    /\ \E toB \in Prefixes(net.ab[p]), toA \in Prefixes(net.ba[p]) :
        net' = [net EXCEPT !.bUp[p] = FALSE, !.ab[p] = toB, !.ba[p] = toA]
    /\ used' = IF net.aUp[p] THEN [used EXCEPT !.downs = @ + 1] ELSE used
    /\ UNCHANGED <<a, b, ghost>>

Late(s) == IF LateHellos THEN SelectSeq(s, LAMBDA i : i.t = "Hello") ELSE s
(* A new link, or one that takes over from an old link one end still believes in. *)
Up(p) ==
    /\ ~Joined(net, p)
    /\ used.ups < MaxUps
    /\ LET seen == ~a.sees[p] \/ ~b.sees[p] IN
        /\ SeenSwap => seen
        /\ ghost' = [ghost EXCEPT !.swapped = @ \/ ~seen]
    /\ \E toB \in Prefixes(net.ab[p]) :
        net' = [net EXCEPT !.aUp[p] = TRUE, !.bUp[p] = TRUE,
                           !.ab[p] = IF SwapInOrder THEN toB ELSE <<>>,
                           !.old[p] = IF SwapInOrder THEN @ ELSE @ \o Late(toB),
                           !.ba[p] = IF SwapInOrder THEN @ ELSE <<>>,
                           !.oldBa[p] = IF SwapInOrder THEN @ ELSE @ \o net.ba[p]]
    /\ used' = [used EXCEPT !.ups = @ + 1]
    /\ UNCHANGED <<a, b>>

(* The ply refuses one control frame, and the link stays up. Under Retry the frame keeps its
   place, which is the same as its not having been taken yet. *)
Refuse(p) ==
    /\ ~Retry /\ used.refusals < MaxRefusals /\ Joined(net, p)
    /\ \/ \E i \in 1..Len(net.ab[p]) :
            /\ net.ab[p][i].t # "Data"
            /\ net' = [net EXCEPT !.ab[p] = SubSeq(@, 1, i - 1) \o SubSeq(@, i + 1, Len(@))]
       \/ \E i \in 1..Len(net.ba[p]) :
            net' = [net EXCEPT !.ba[p] = SubSeq(@, 1, i - 1) \o SubSeq(@, i + 1, Len(@))]
    /\ used' = [used EXCEPT !.refusals = @ + 1]
    /\ UNCHANGED <<a, b, ghost>>

(* The ply begins to refuse what A gave it last, and A hears of that later, in HearRefusal. The frame and those behind it are
   taken back into A's own queue. Only control frames: a payload that is refused leaves a mark, which Cancel has. *)
RefuseSlowly(p) ==
    /\ used.slow < MaxSlowRefusals /\ net.own[p].st = "flowing" /\ a.sees[p]
    /\ \E i \in 1..Len(net.ab[p]) :
        LET back == SubSeq(net.ab[p], i, Len(net.ab[p])) IN
        /\ \A j \in 1..Len(back) : back[j].t # "Data"
        /\ net' = [net EXCEPT !.ab[p] = SubSeq(@, 1, i - 1),
                              !.own[p] = [st |-> "refusing", asked |-> FALSE, items |-> back]]
    /\ used' = [used EXCEPT !.slow = @ + 1]
    /\ UNCHANGED <<a, b, ghost>>

(* A hears of it. If something asked meanwhile, the ply is given the queue again. If not, the queue waits for that. *)
HearRefusal(p) ==
    /\ net.own[p].st = "refusing"
    /\ net' = IF net.own[p].asked /\ RetryKept
               THEN [net EXCEPT !.own[p] = Flowing, !.ab[p] = IF Joined(net, p) THEN @ \o net.own[p].items ELSE @]
               ELSE [net EXCEPT !.own[p].st = "blocked"]
    /\ UNCHANGED <<a, b, used, ghost>>

(* The ply takes a Hello, and nobody was listening at the far end. The link stays up. *)
Lose(p) ==
    /\ used.losses < MaxLosses /\ Joined(net, p)
    /\ \/ \E i \in 1..Len(net.ab[p]) :
            /\ net.ab[p][i].t = "Hello"
            /\ net' = [net EXCEPT !.ab[p] = SubSeq(@, 1, i - 1) \o SubSeq(@, i + 1, Len(@))]
       \/ \E i \in 1..Len(net.ba[p]) :
            net' = [net EXCEPT !.ba[p] = SubSeq(@, 1, i - 1) \o SubSeq(@, i + 1, Len(@))]
    /\ used' = [used EXCEPT !.losses = @ + 1]
    /\ ghost' = [ghost EXCEPT !.owesA = @ \cup {p}, !.owesB = @ \cup {p}]
    /\ UNCHANGED <<a, b>>

----------------------------------------------------------------------------
(* The sender *)

ASee(p) ==
    /\ a.sees[p] # net.aUp[p]
    /\ IF net.aUp[p]
        THEN LET name == IF FreshNames THEN used.aNames + 1 ELSE 1 IN
            /\ a' = [a EXCEPT !.sees[p] = TRUE, !.name[p] = name, !.usable[p] = FALSE]
            /\ used' = [used EXCEPT !.aNames = @ + 1]
            /\ net' = PutA(net, p, <<Hello(a.run, name, a.peerName[p])>>)
        ELSE /\ a' = [a EXCEPT !.sees[p] = FALSE, !.usable[p] = FALSE, !.claim[p] = NoClaim]
             /\ net' = [net EXCEPT !.own[p] = Flowing]
             /\ UNCHANGED used
    /\ UNCHANGED <<b, ghost>>

(* A count lasts as long as A remembers a link to that run, up or gone. *)
Tidy(s) == LET kept == [r \in Runs |-> s.counts[r] /\ \E p \in Plies : s.peer[p] = r]
           IN [s EXCEPT !.counts = kept, !.forgot = @ \cup {r \in Runs : s.counts[r] /\ ~kept[r]}]

(* Both ends take in a Hello by the same rule. s is the end that hears it. *)
OtherRun(s, p, h) == s.peer[p] # None /\ s.peer[p] # h.run
Refused(s, p, h) == RefuseGone /\ h.run \in s.gone[p]
(* While a run claims a link, only a Hello that says our newest name settles whose it is. *)
Unproved(s, p, h) == /\ Challenge
                     /\ IF s.claim[p] = NoClaim THEN OtherRun(s, p, h)
                        ELSE h.echo # s.name[p] \/ h.run \notin {s.claim[p].run, s.peer[p]}
NewClaim(s, p, h) == h.run \notin {s.claim[p].run, s.peer[p]}
Claim(s, p, h) == IF h.run = s.peer[p] THEN s.claim[p] ELSE [run |-> h.run, name |-> h.name]
Replaced(s, p, h) == IF RefuseGone /\ OtherRun(s, p, h) THEN s.gone[p] \cup {s.peer[p]} ELSE s.gone[p]

(* The claim is answered under a new name, which nobody has heard before. *)
AClaim(p, h, read) ==
    LET name == IF NewClaim(a, p, h) THEN used.aNames + 1 ELSE a.name[p] IN
    /\ a' = [a EXCEPT !.claim[p] = Claim(a, p, h), !.name[p] = name, !.usable[p] = FALSE]
    /\ used' = [used EXCEPT !.aNames = Max(@, name)]
    /\ net' = PutA(read, p, <<Hello(a.run, name, h.name)>>)

ARead(p) ==
  \E late \in BOOLEAN :
    LET from == IF late THEN net.oldBa[p] ELSE net.ba[p] IN
    /\ from # <<>>
    /\ LET h == Head(from)
           read == IF late THEN [net EXCEPT !.oldBa[p] = Tail(@)] ELSE [net EXCEPT !.ba[p] = Tail(@)]
           asked == AskKeeps /\ h.echo = None /\ h.name = a.peerName[p] /\ a.usable[p]
           ok == h.echo = a.name[p] \/ asked \/ ~Echo
           answer == h.name # a.peerName[p] \/ h.echo # a.name[p] \/ a.claim[p] # NoClaim
           begins == ok /\ (~a.usable[p] \/ a.peer[p] # h.run \/ (StartAgain /\ h.name # a.peerName[p]))
           goesOn == a.counts[h.run]
           last == IF goesOn THEN a.last[h.run] ELSE IF HighWater THEN a.high ELSE 0
           first == IF goesOn THEN a.first[h.run]
                    ELSE IF SayFirst /\ ~(OwnUp /\ h.run \in a.forgot) THEN last + 1 ELSE 0
       IN IF ~a.sees[p] \/ Refused(a, p, h)
            THEN a' = a /\ net' = read /\ used' = used
            ELSE IF Unproved(a, p, h) THEN AClaim(p, h, read)
            ELSE /\ used' = used
                 /\ a' = Tidy([a EXCEPT !.claim[p] = NoClaim, !.gone[p] = Replaced(a, p, h), !.peer[p] = h.run, !.peerName[p] = h.name, !.usable[p] = ok,
                                   !.counts[h.run] = @ \/ begins,
                                   !.last[h.run] = IF begins THEN last ELSE @,
                                   !.first[h.run] = IF begins THEN first ELSE @,
                                   !.latest = IF begins THEN h.run ELSE @])
                 /\ net' = PutA(read, p,
                        (IF answer THEN <<Hello(a.run, a.name[p], h.name)>> ELSE <<>>)
                        \o (IF begins /\ SendStart THEN <<Start(a.name[p], last + 1, h.run, first)>> ELSE <<>>))
    /\ UNCHANGED <<b, ghost>>

(* The entry of a link that has gone makes room for others. *)
AForget(p) ==
    /\ used.forgets < MaxForgets /\ ~a.sees[p] /\ a.peer[p] # None
    /\ a' = Tidy([a EXCEPT !.peer[p] = None, !.peerName[p] = None])
    /\ used' = [used EXCEPT !.forgets = @ + 1]
    /\ UNCHANGED <<b, net, ghost>>

(* A sends to somebody else. *)
Others ==
    /\ used.others < MaxOthers
    /\ a' = [a EXCEPT !.high = @ + 1]
    /\ used' = [used EXCEPT !.others = @ + 1]
    /\ UNCHANGED <<b, net, ghost>>

(* A link that has had no echo is asked about when the ply comes up, or when a call finds nobody to send to. *)
Ask(p) ==
    /\ used.asks < MaxAsks /\ a.sees[p] /\ ~a.usable[p]
    /\ \A i \in 1..Len(net.ab[p]) : net.ab[p][i] # Hello(a.run, a.name[p], None)
    /\ net' = IF AskAgain THEN PutA(net, p, <<Hello(a.run, a.name[p], None)>>) ELSE net
    /\ used' = [used EXCEPT !.asks = @ + 1]
    /\ ghost' = [ghost EXCEPT !.owesA = @ \ {p}]
    /\ UNCHANGED <<a, b>>

(* A `sendTo` B, or a broadcast as B sees it. The two are the same but for EveryPly. Each call also
   says Hello again on a link that has had no echo, with no echo of its own, so that B answers. *)
Call ==
    /\ used.calls < MaxCalls
    /\ LET c == used.calls + 1
           ready == {p \in Plies : a.usable[p] /\ (AllRuns \/ a.peer[p] = a.latest)}
           runs == {a.peer[p] : p \in ready}
           last == [r \in Runs |-> IF r \in runs THEN a.last[r] + 1 ELSE a.last[r]]
       IN /\ ready # {}
          /\ \E on \in (IF EveryPly THEN {ready} ELSE {{p} : p \in ready}) :
              LET item(p) == Data(a.peer[p], a.name[p], last[a.peer[p]], c)
                  nudge(p) == a.sees[p] /\ ~a.usable[p] /\ Retry /\ AskAgain
                                 /\ \A i \in 1..Len(net.ab[p]) : net.ab[p][i] # Hello(a.run, a.name[p], None)
                  \* behind a frame that is being refused, a payload is refused too, and leaves its mark
                  marked(p) == p \in on /\ OneLock /\ net.own[p].st = "refusing"
                  put(p) == PutA(net, p,
                        IF marked(p) THEN <<Start(a.name[p], last[a.peer[p]] + 1, a.peer[p], 0)>>
                        ELSE IF p \in on /\ OneLock THEN <<item(p)>>
                        ELSE IF nudge(p) THEN <<Hello(a.run, a.name[p], None)>>
                        ELSE <<>>)
              IN /\ a' = [a EXCEPT !.last = last, !.high = Max(@, CHOOSE m \in {last[r] : r \in runs} :
                                                            \A r \in runs : last[r] <= m),
                                   !.todo = IF OneLock THEN @ ELSE @ \cup {[p |-> p, i |-> item(p)] : p \in on}]
                 /\ net' = [net EXCEPT !.ab = [p \in Plies |-> put(p).ab[p]], !.own = [p \in Plies |-> put(p).own[p]]]
                 /\ ghost' = [ghost EXCEPT !.late = @ \cup (Plies \ on) \cup {p \in Plies : marked(p)}, !.swapped = FALSE, !.sent = @ + 1,
                        !.owesA = @ \ {p \in Plies : a.sees[p] /\ ~a.usable[p]},
                        !.bad = IF \E p \in Plies : a.usable[p] /\ a.peer[p] = b.run /\ b.run \notin runs
                                THEN @ \cup {"passedOver"} ELSE @]
          /\ used' = [used EXCEPT !.calls = c]
    /\ UNCHANGED b

(* Without OneLock a call reaches its links one at a time, and other calls come between. *)
Place ==
    /\ \E t \in a.todo :
        /\ a' = [a EXCEPT !.todo = @ \ {t}]
        /\ net' = IF a.usable[t.p] THEN PutA(net, t.p, <<t.i>>) ELSE net
    /\ UNCHANGED <<b, used, ghost>>

(* Some copies of a call are never sent: the caller was cancelled, or a ply refused them. *)
Cancel ==
    /\ used.cancels < MaxCancels
    /\ \E c \in 1..used.calls, off \in SUBSET Plies :
        /\ off # {} /\ \A p \in off : Carries(net.ab[p], c)
        /\ net' = [net EXCEPT !.ab = [p \in Plies |-> IF p \in off THEN Without(@[p], c) ELSE @[p]]]
    /\ used' = [used EXCEPT !.cancels = @ + 1]
    /\ UNCHANGED <<a, b, ghost>>

ARestart ==
    /\ a.run < MaxARuns
    /\ a' = FreshA(a.run + 1)
    /\ \E toB \in [Plies -> UNION {Prefixes(net.ab[p]) : p \in Plies}] :
        /\ \A p \in Plies : toB[p] \in Prefixes(net.ab[p])
        /\ net' = [net EXCEPT !.aUp = [p \in Plies |-> FALSE], !.ab = toB, !.ba = [p \in Plies |-> <<>>],
                              !.oldBa = [p \in Plies |-> <<>>], !.own = [p \in Plies |-> Flowing]]
    /\ UNCHANGED <<b, used, ghost>>

----------------------------------------------------------------------------
(* The receiver *)

(* B asks as A does. It is a sender too, though this model follows one direction. *)
BAsk(p) ==
    /\ used.asks < MaxAsks /\ b.sees[p]
    /\ net' = IF AskAgain THEN PutB(net, p, <<Hello(b.run, b.name[p], None)>>) ELSE net
    /\ used' = [used EXCEPT !.asks = @ + 1]
    /\ ghost' = [ghost EXCEPT !.owesB = @ \ {p}]
    /\ UNCHANGED <<a, b>>

(* The links that could still bring something from run r: those the ply still lists, on which r
   has said Hello. *)
Waiting(s, r) == {p \in Plies : (s.sees[p] \/ (LiveList /\ net.bUp[p])) /\ s.peer[p] = r /\ (CountHello \/ s.started[p])}
(* A claim holds up its run as a Hello does. Nothing of it has come yet. *)
Claimed(s, r) == {p \in Plies : (s.sees[p] \/ (LiveList /\ net.bUp[p])) /\ s.claim[p].run = r}

(* Deliver what is next, or what no link can now bring anything ahead of. *)
RECURSIVE Drain(_, _)
Drain(s, r) ==
    IF s.held[r] = {} THEN s
    ELSE LET f == CHOOSE m \in s.held[r] : \A o \in s.held[r] : m.n <= o.n IN
        IF f.n = s.last[r] + 1 \/ (/\ \A p \in Waiting(s, r) : s.passed[p] + 1 >= f.n
                                    /\ Claimed(s, r) = {})
        THEN Drain([s EXCEPT !.held[r] = @ \ {f}, !.last[r] = f.n,
                             !.heard = Append(@, [r |-> r, c |-> f.c])], r)
        ELSE s

(* A run whose last link has been forgotten is forgotten with it. *)
Forget(s) == [s EXCEPT !.last = [r \in Runs |-> IF \E p \in Plies : s.peer[p] = r THEN @[r] ELSE 0]]

RECURSIVE DrainAll(_, _)
DrainAll(s, rs) == IF rs = {} THEN Forget(s)
                   ELSE LET r == CHOOSE r \in rs : TRUE IN DrainAll(Drain(s, r), rs \ {r})
Settle(s) == DrainAll(s, Runs)

BSee(p) ==
    /\ b.sees[p] # net.bUp[p]
    /\ IF net.bUp[p]
        THEN LET name == IF FreshNames THEN used.bNames + 1 ELSE 1 IN
            /\ b' = [b EXCEPT !.sees[p] = TRUE, !.name[p] = name]
            /\ used' = [used EXCEPT !.bNames = @ + 1]
            /\ net' = PutB(net, p, <<Hello(b.run, name, b.peerName[p])>>)
        ELSE /\ ReadsFirst => net.ab[p] = <<>>
             /\ b' = Settle([b EXCEPT !.sees[p] = FALSE, !.claim[p] = NoClaim])
             /\ UNCHANGED <<used, net>>
    /\ UNCHANGED <<a, ghost>>

BHello(p, h, read) ==
    IF ~b.sees[p] \/ Refused(b, p, h) THEN b' = b /\ net' = read /\ ghost' = ghost /\ used' = used
    ELSE IF Unproved(b, p, h)
        THEN LET name == IF NewClaim(b, p, h) THEN used.bNames + 1 ELSE b.name[p] IN
             /\ b' = Settle([b EXCEPT !.claim[p] = Claim(b, p, h), !.name[p] = name])
             /\ used' = [used EXCEPT !.bNames = Max(@, name)]
             /\ net' = PutB(read, p, <<Hello(b.run, name, h.name)>>) /\ ghost' = ghost
    ELSE LET new == h.name # b.peerName[p]
             others == IF RunsOverlap \/ ~new THEN b.peer
                       ELSE [q \in Plies |-> IF b.peer[q] = h.run THEN b.peer[q] ELSE None]
         IN /\ used' = used
            /\ b' = IF new THEN Settle([b EXCEPT !.claim[p] = NoClaim, !.gone[p] = Replaced(b, p, h),
                                                 !.peer = [others EXCEPT ![p] = h.run],
                                                 !.peerName[p] = h.name, !.started[p] = FALSE,
                                                 !.passed[p] = 0])
                    ELSE Settle([b EXCEPT !.claim[p] = NoClaim])
            /\ net' = IF new \/ b.claim[p] # NoClaim \/ h.echo # b.name[p]
                        THEN PutB(read, p, <<Hello(b.run, b.name[p], h.name)>>) ELSE read
            /\ ghost' = ghost

Known(p) == b.peer[p] # None

BStart(p, s, read) ==
    /\ net' = read /\ ghost' = ghost /\ used' = used
    /\ b' = IF Known(p) /\ b.claim[p] = NoClaim /\ (s.name = b.peerName[p] \/ ~OnlyNamed) /\ (s.name = b.peerName[p] \/ ~NameLink) /\ (s.to = b.run \/ ~NameRun \/ ~RunInData)
            THEN Settle([b EXCEPT !.passed[p] = Max(@, s.from - 1), !.started[p] = TRUE,
                                  !.last[b.peer[p]] = Max(@, IF s.first = 0 \/ (NameRun /\ s.to # b.run) THEN 0 ELSE s.first - 1)]) ELSE b

BData(p, f, read) ==
    /\ net' = read /\ used' = used
    /\ LET r == b.peer[p]
           had == \/ \E i \in 1..Len(b.heard) : b.heard[i].c = f.c
                  \/ \E g \in UNION {b.held[q] : q \in Runs} : g.c = f.c
           passed == IF f.name = b.peerName[p] \/ ~NameLink THEN [b.passed EXCEPT ![p] = Max(@, f.n)] ELSE b.passed
       IN IF RunInData /\ f.to # b.run THEN b' = b /\ ghost' = ghost
          ELSE IF b.claim[p] # NoClaim \/ (OnlyNamed /\ f.name # b.peerName[p])
            THEN /\ b' = b
                 /\ ghost' = [ghost EXCEPT !.bad = IF had \/ f.to # b.run THEN @ ELSE @ \cup {"dropped"}]
          ELSE IF ~Known(p)
            THEN /\ b' = b
                 /\ ghost' = [ghost EXCEPT !.bad = IF f.to = b.run THEN @ \cup {"dropped"} ELSE @]
            ELSE LET s == [b EXCEPT !.passed = passed, !.started[p] = TRUE] IN
                 IF f.n <= b.last[r]
                 THEN /\ b' = Settle(s)
                      /\ ghost' = [ghost EXCEPT !.bad = IF had \/ f.to # b.run THEN @ ELSE @ \cup {"dropped"}]
                 ELSE /\ b' = Settle([s EXCEPT !.held[r] = @ \cup {[n |-> f.n, c |-> f.c]}])
                      /\ ghost' = ghost

BTake(p, i, read) ==
    CASE i.t = "Hello" -> BHello(p, i, read)
      [] i.t = "Start" -> BStart(p, i, read)
      [] OTHER -> BData(p, i, read)

BRead(p) ==
    /\ \/ /\ net.ab[p] # <<>>
          /\ BTake(p, Head(net.ab[p]), [net EXCEPT !.ab[p] = Tail(@)])
       \/ /\ net.old[p] # <<>>
          /\ BTake(p, Head(net.old[p]), [net EXCEPT !.old[p] = Tail(@)])
    /\ UNCHANGED a

(* Without KeepGone, B forgets a link that has gone, once it has read what the link brought. *)
BForget(p) ==
    /\ ~KeepGone /\ ~b.sees[p] /\ ~net.bUp[p] /\ net.ab[p] = <<>> /\ net.old[p] = <<>> /\ b.peer[p] # None
    /\ b' = Settle([b EXCEPT !.peer[p] = None, !.peerName[p] = None])
    /\ UNCHANGED <<a, net, used, ghost>>

BRestart ==
    /\ b.run < MaxBRuns
    /\ b' = FreshB(b.run + 1)
    /\ \E toA \in [Plies -> UNION {Prefixes(net.ba[p]) : p \in Plies}] :
        /\ \A p \in Plies : toA[p] \in Prefixes(net.ba[p])
        /\ net' = [net EXCEPT !.bUp = [p \in Plies |-> FALSE], !.ba = toA,
                              !.ab = [p \in Plies |-> <<>>], !.old = [p \in Plies |-> <<>>]]
    /\ UNCHANGED <<a, used, ghost>>

----------------------------------------------------------------------------
Next ==
    \/ \E p \in Plies : \/ ADown(p) \/ BDown(p) \/ Up(p) \/ Refuse(p) \/ RefuseSlowly(p) \/ HearRefusal(p) \/ Lose(p)
                        \/ ASee(p) \/ ARead(p) \/ BSee(p) \/ BRead(p) \/ BForget(p)
                        \/ AForget(p) \/ Ask(p) \/ BAsk(p)
    \/ Call \/ Others \/ Place \/ Cancel \/ ARestart \/ BRestart
Spec == Init /\ [][Next]_vars
Symmetry == Permutations(Plies)

----------------------------------------------------------------------------
(* What must hold *)

Quiet == \A p \in Plies : /\ net.ab[p] = <<>> /\ net.ba[p] = <<>> /\ net.old[p] = <<>> /\ net.oldBa[p] = <<>>
                          /\ net.aUp[p] = net.bUp[p]
                          /\ a.sees[p] = net.aUp[p] /\ b.sees[p] = net.bUp[p]
(* A link that the ply refused may wait for something to ask for another try. Once something has, it may not. *)
Waits == \E p \in Plies : net.own[p].st = "blocked" /\ ~net.own[p].asked
AtRest == Quiet /\ (\A p \in Plies : net.own[p].st # "refusing") /\ ~Waits /\ a.todo = {} /\ ~ghost.swapped /\ ghost.owesA = {} /\ ghost.owesB = {}
Lossless == used.downs = 0 /\ used.cancels = 0 /\ a.run = 1 /\ b.run = 1

(* B hears no call twice. *)
Once == \A i, j \in 1..Len(b.heard) : i # j => b.heard[i].c # b.heard[j].c
(* B hears one run's calls in the order they were made. *)
InOrder == \A i, j \in 1..Len(b.heard) : (i < j /\ b.heard[i].r = b.heard[j].r) => b.heard[i].c < b.heard[j].c
(* What a ply brings B is heard, or held until it can be. *)
NothingDropped == "dropped" \notin ghost.bad
(* With every frame accounted for, B holds nothing back. *)
NothingStuck == AtRest => \A r \in Runs : b.held[r] = {}
(* A ply that has carried every call holds nothing up, whatever the other does. *)
NoWaitForTheSlow == \A p \in Plies :
    (Lossless /\ p \notin ghost.late /\ net.ab[p] = <<>> /\ net.own[p].st = "flowing" /\ a.todo = {}) => Len(b.heard) = ghost.sent
(* A live link ends up in use. *)
LinksComeUp == AtRest => \A p \in Plies : net.aUp[p] => a.usable[p]
(* A send reaches the run of B that is alive, if A has a link to it. *)
LiveRunAddressed == "passedOver" \notin ghost.bad
Safe == Once /\ InOrder /\ NothingDropped /\ NothingStuck /\ NoWaitForTheSlow /\ LinksComeUp /\ LiveRunAddressed
(* All of it but the two that a second loss breaks. *)
SafeButForLoss == Once /\ InOrder /\ NoWaitForTheSlow /\ LinksComeUp /\ LiveRunAddressed

(* As NothingStuck and LinksComeUp, with a link replaced unseen and nothing sent since. *)
NothingStuckEver == Quiet /\ (\A p \in Plies : net.own[p].st = "flowing") => \A r \in Runs : b.held[r] = {}

(* Controls: each must be VIOLATED, or the search never went there. *)
NeverAskedWhileRefusing == \A p \in Plies : ~net.own[p].asked
NeverForgot == a.forgot = {}
NeverAllHeard == Len(b.heard) < MaxCalls
NeverGivenUp == ~(b.last[1] > Len(b.heard) /\ Len(b.heard) > 0 /\ b.run = 1)
NeverTwoRunsOfA == \A p, q \in Plies : b.peer[p] # None /\ b.peer[q] # None => b.peer[p] = b.peer[q]
NeverTwoRunsOfB == \A p, q \in Plies : a.usable[p] /\ a.usable[q] => a.peer[p] = a.peer[q]
NeverRedialled == \A p \in Plies : a.name[p] < 3 \/ ~a.usable[p]
=============================================================================
