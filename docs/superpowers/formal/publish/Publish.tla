------------------------------ MODULE Publish ------------------------------
(***************************************************************************)
(* The publish protocol of #4128: how a replicator's state reaches the     *)
(* flow its collectors watch, with the locks the writers hold.             *)
(*                                                                         *)
(* Three locks, always taken in one order: control (C), then node (N),     *)
(* then replicator (R). All three are reentrant, as the code's are. A      *)
(* write takes the locks its kind needs, inflates `cur` (the replicator's  *)
(* private state) and captures a snapshot of it. Where and how that        *)
(* snapshot is published is the switch `Variant`:                          *)
(*                                                                         *)
(*   "underLock"    today: the write sets the flow inside its section,     *)
(*                  holding every lock it took.                            *)
(*   "plainSet"     after the outermost release, `pub := snapshot`.       *)
(*   "versionGuard" after release, `update { if (it.version >= v.version)  *)
(*                  it else v }`.                                          *)
(*   "join"         after release, `update { it join v }` over the         *)
(*                  lattice (sets of write ids under union). No version.   *)
(*   "joinDelta"    after release, `update { it join delta }`: only what   *)
(*                  this write added, not the whole state.                 *)
(*   "joinDeltaGuarded" as joinDelta when the view already holds the       *)
(*                  state the delta was made from, else the whole state.   *)
(*   "drainFlag"    after release; one thread at a time drains: the        *)
(*                  first publisher takes a flag and keeps publishing      *)
(*                  `cur` until nobody marked it dirty; a publisher that   *)
(*                  finds the flag taken marks dirty and returns.          *)
(*                                                                         *)
(* A publish may resume a collector inline on the publishing thread, as    *)
(* `Dispatchers.Unconfined` or an immediate dispatcher does. A collector   *)
(* may do nothing, call `reserve` (takes N), or call a node write          *)
(* (`schedule`, takes N then R), whose own publish may resume a collector  *)
(* one level deeper, down to `MaxDepth`.                                   *)
(*                                                                         *)
(* Abstractions, each toward more behaviours, never fewer:                 *)
(*  - every publish MAY resume a collector inline or not, whether or not   *)
(*    the value changed (a StateFlow resumes only on a change, and         *)
(*    conflates); a collector may call any node entry at every step;       *)
(*  - every thread picks every operation nondeterministically;             *)
(*  - a write's locks are taken one step at a time, so every interleaving  *)
(*    of acquisitions is explored.                                         *)
(* Abstractions that narrow (stated in README.md, What it leaves out):     *)
(*  - the write core is one field and one atomic step; the real section    *)
(*    moves several fields and decides sends;                              *)
(*  - a `schedule` is one replicator write, not several grants;            *)
(*  - a collector is resumed inline at the publish, never queued by        *)
(*    Unconfined's nested event loop and never dispatched elsewhere.       *)
(***************************************************************************)
EXTENDS Integers, Sequences, FiniteSets, TLC

CONSTANTS
    Threads,        \* model values, e.g. {t1, t2, t3}
    NoOne,          \* model value: a lock with no owner
    Variant,        \* one of Variants below
    OpsPerThread,   \* top-level calls each thread makes
    MaxWrites,      \* writes in the whole run, nested ones included
    MaxDepth        \* deepest collector resumed inline

Variants == {"underLock", "plainSet", "versionGuard", "join", "joinDelta",
             "joinDeltaGuarded", "drainFlag"}

\* Variants whose published view has no version.
JoinVariants == {"join", "joinDelta", "joinDeltaGuarded"}
ASSUME Variant \in Variants
ASSUME NoOne \notin Threads

Locks == <<"C", "N", "R">>          \* the one lock order
LockSet == {"C", "N", "R"}

\* The locks each kind of write takes, in order.
LocksOf(kind) ==
    CASE kind = "control"  -> <<"C", "N", "R">>
      [] kind = "schedule" -> <<"N", "R">>
      [] kind = "merge"    -> <<"R">>

Range(s) == {s[k] : k \in DOMAIN s}

\* Published after the outermost release: every variant but today's.
PublishAfter == Variant # "underLock"

Perms == Permutations(Threads)

(***************************************************************************
--algorithm Publish
variables
    owner = [l \in LockSet |-> NoOne],
    count = [l \in LockSet |-> 0],
    cur = [ver |-> 0, val |-> {}],      \* the replicator's private state
    pubVer = 0,                         \* the published view's version
    pubVal = {},                        \* the published view's value
    writesLeft = MaxWrites,
    drainer = NoOne,                    \* drainFlag only
    dirty = FALSE;                      \* drainFlag only

define
    Holds(t) == \E l \in LockSet : owner[l] = t
end define;

\* reserve, earmarked, advertise: take the node lock, read, let it go.
procedure Reserve()
begin
  RsAcq:
    await owner["N"] \in {NoOne, self};
    owner["N"] := self || count["N"] := count["N"] + 1;
  RsRel:
    count["N"] := count["N"] - 1 ||
    owner["N"] := IF count["N"] = 1 THEN NoOne ELSE owner["N"];
  RsRet:
    return;
end procedure;

\* A collector resumed inline at collector depth cd.
procedure Collector(cd)
begin
  ColStep:
    either
        skip;
    or
        call Reserve();
    or
        await writesLeft > 0;
        writesLeft := writesLeft - 1;
        call Write("schedule", cd);
    end either;
  ColRet:
    return;
end procedure;

\* Publish snapshot v, from a write made at collector depth pd.
procedure Pub(v, pd)
begin
  PubSet:
    if Variant = "underLock" \/ Variant = "plainSet" then
        pubVer := v.ver || pubVal := v.val;
    elsif Variant = "versionGuard" then
        if v.ver > pubVer then
            pubVer := v.ver || pubVal := v.val;
        end if;
    elsif Variant = "join" then
        pubVal := pubVal \union v.val;
    elsif Variant = "joinDelta" then
        \* v.ver is this write's id, and {v.ver} the delta it made.
        pubVal := pubVal \union {v.ver};
    elsif Variant = "joinDeltaGuarded" then
        if v.val \ {v.ver} \subseteq pubVal then
            pubVal := pubVal \union {v.ver};
        else
            pubVal := pubVal \union v.val;
        end if;
    else \* drainFlag
        if drainer = NoOne then
            drainer := self;
            goto DrainSet;
        else
            dirty := TRUE;
            goto PubRet;
        end if;
    end if;
  PubResume:
    either
        goto PubRet;
    or
        await pd < MaxDepth;
        call Collector(pd + 1);
        goto PubRet;
    end either;
  DrainSet:
    \* The drainer publishes the replicator's state as it stands.
    dirty := FALSE || pubVer := cur.ver || pubVal := cur.val;
  DrainResume:
    either
        skip;
    or
        await pd < MaxDepth;
        call Collector(pd + 1);
    end either;
  DrainCheck:
    if dirty then
        goto DrainSet;
    else
        drainer := NoOne;
    end if;
  PubRet:
    return;
end procedure;

\* A write of the given kind, made at collector depth d (0 at top level).
procedure Write(kind, d)
variables i = 1, wid = 0, snap = [ver |-> 0, val |-> {}];
begin
  WAcq:
    while i <= Len(LocksOf(kind)) do
        await owner[LocksOf(kind)[i]] \in {NoOne, self};
        owner[LocksOf(kind)[i]] := self ||
        count[LocksOf(kind)[i]] := count[LocksOf(kind)[i]] + 1;
        i := i + 1;
    end while;
  WMut:
    \* The section: inflate the private state and return it as an effect.
    wid := cur.ver + 1;
    cur := [ver |-> cur.ver + 1, val |-> cur.val \union {cur.ver + 1}];
    snap := cur;    \* sequential within the step: the state just written
  WPubIn:
    if ~PublishAfter then
        call Pub(snap, d);
    end if;
  WRel:
    owner := [l \in LockSet |->
                IF l \in Range(LocksOf(kind)) /\ count[l] = 1 THEN NoOne ELSE owner[l]] ||
    count := [l \in LockSet |->
                IF l \in Range(LocksOf(kind)) THEN count[l] - 1 ELSE count[l]];
  WPubOut:
    if PublishAfter then
        call Pub(snap, d);
    end if;
  WRet:
    return;
end procedure;

process Thread \in Threads
variables ops = OpsPerThread;
begin
  TLoop:
    while ops > 0 do
        ops := ops - 1;
        either
            await writesLeft > 0;
            writesLeft := writesLeft - 1;
            call Write("schedule", 0);
        or
            await writesLeft > 0;
            writesLeft := writesLeft - 1;
            call Write("merge", 0);
        or
            await writesLeft > 0;
            writesLeft := writesLeft - 1;
            call Write("control", 0);
        or
            call Reserve();
        end either;
    end while;
end process;
end algorithm;
***************************************************************************)
\* BEGIN TRANSLATION
CONSTANT defaultInitValue
VARIABLES owner, count, cur, pubVer, pubVal, writesLeft, drainer, dirty, pc, 
          stack

(* define statement *)
Holds(t) == \E l \in LockSet : owner[l] = t

VARIABLES cd, v, pd, kind, d, i, wid, snap, ops

vars == << owner, count, cur, pubVer, pubVal, writesLeft, drainer, dirty, pc, 
           stack, cd, v, pd, kind, d, i, wid, snap, ops >>

ProcSet == (Threads)

Init == (* Global variables *)
        /\ owner = [l \in LockSet |-> NoOne]
        /\ count = [l \in LockSet |-> 0]
        /\ cur = [ver |-> 0, val |-> {}]
        /\ pubVer = 0
        /\ pubVal = {}
        /\ writesLeft = MaxWrites
        /\ drainer = NoOne
        /\ dirty = FALSE
        (* Procedure Collector *)
        /\ cd = [ self \in ProcSet |-> defaultInitValue]
        (* Procedure Pub *)
        /\ v = [ self \in ProcSet |-> defaultInitValue]
        /\ pd = [ self \in ProcSet |-> defaultInitValue]
        (* Procedure Write *)
        /\ kind = [ self \in ProcSet |-> defaultInitValue]
        /\ d = [ self \in ProcSet |-> defaultInitValue]
        /\ i = [ self \in ProcSet |-> 1]
        /\ wid = [ self \in ProcSet |-> 0]
        /\ snap = [ self \in ProcSet |-> [ver |-> 0, val |-> {}]]
        (* Process Thread *)
        /\ ops = [self \in Threads |-> OpsPerThread]
        /\ stack = [self \in ProcSet |-> << >>]
        /\ pc = [self \in ProcSet |-> "TLoop"]

RsAcq(self) == /\ pc[self] = "RsAcq"
               /\ owner["N"] \in {NoOne, self}
               /\ /\ count' = [count EXCEPT !["N"] = count["N"] + 1]
                  /\ owner' = [owner EXCEPT !["N"] = self]
               /\ pc' = [pc EXCEPT ![self] = "RsRel"]
               /\ UNCHANGED << cur, pubVer, pubVal, writesLeft, drainer, dirty, 
                               stack, cd, v, pd, kind, d, i, wid, snap, ops >>

RsRel(self) == /\ pc[self] = "RsRel"
               /\ /\ count' = [count EXCEPT !["N"] = count["N"] - 1]
                  /\ owner' = [owner EXCEPT !["N"] = IF count["N"] = 1 THEN NoOne ELSE owner["N"]]
               /\ pc' = [pc EXCEPT ![self] = "RsRet"]
               /\ UNCHANGED << cur, pubVer, pubVal, writesLeft, drainer, dirty, 
                               stack, cd, v, pd, kind, d, i, wid, snap, ops >>

RsRet(self) == /\ pc[self] = "RsRet"
               /\ pc' = [pc EXCEPT ![self] = Head(stack[self]).pc]
               /\ stack' = [stack EXCEPT ![self] = Tail(stack[self])]
               /\ UNCHANGED << owner, count, cur, pubVer, pubVal, writesLeft, 
                               drainer, dirty, cd, v, pd, kind, d, i, wid, 
                               snap, ops >>

Reserve(self) == RsAcq(self) \/ RsRel(self) \/ RsRet(self)

ColStep(self) == /\ pc[self] = "ColStep"
                 /\ \/ /\ TRUE
                       /\ pc' = [pc EXCEPT ![self] = "ColRet"]
                       /\ UNCHANGED <<writesLeft, stack, kind, d, i, wid, snap>>
                    \/ /\ stack' = [stack EXCEPT ![self] = << [ procedure |->  "Reserve",
                                                                pc        |->  "ColRet" ] >>
                                                            \o stack[self]]
                       /\ pc' = [pc EXCEPT ![self] = "RsAcq"]
                       /\ UNCHANGED <<writesLeft, kind, d, i, wid, snap>>
                    \/ /\ writesLeft > 0
                       /\ writesLeft' = writesLeft - 1
                       /\ /\ d' = [d EXCEPT ![self] = cd[self]]
                          /\ kind' = [kind EXCEPT ![self] = "schedule"]
                          /\ stack' = [stack EXCEPT ![self] = << [ procedure |->  "Write",
                                                                   pc        |->  "ColRet",
                                                                   i         |->  i[self],
                                                                   wid       |->  wid[self],
                                                                   snap      |->  snap[self],
                                                                   kind      |->  kind[self],
                                                                   d         |->  d[self] ] >>
                                                               \o stack[self]]
                       /\ i' = [i EXCEPT ![self] = 1]
                       /\ wid' = [wid EXCEPT ![self] = 0]
                       /\ snap' = [snap EXCEPT ![self] = [ver |-> 0, val |-> {}]]
                       /\ pc' = [pc EXCEPT ![self] = "WAcq"]
                 /\ UNCHANGED << owner, count, cur, pubVer, pubVal, drainer, 
                                 dirty, cd, v, pd, ops >>

ColRet(self) == /\ pc[self] = "ColRet"
                /\ pc' = [pc EXCEPT ![self] = Head(stack[self]).pc]
                /\ cd' = [cd EXCEPT ![self] = Head(stack[self]).cd]
                /\ stack' = [stack EXCEPT ![self] = Tail(stack[self])]
                /\ UNCHANGED << owner, count, cur, pubVer, pubVal, writesLeft, 
                                drainer, dirty, v, pd, kind, d, i, wid, snap, 
                                ops >>

Collector(self) == ColStep(self) \/ ColRet(self)

PubSet(self) == /\ pc[self] = "PubSet"
                /\ IF Variant = "underLock" \/ Variant = "plainSet"
                      THEN /\ /\ pubVal' = v[self].val
                              /\ pubVer' = v[self].ver
                           /\ pc' = [pc EXCEPT ![self] = "PubResume"]
                           /\ UNCHANGED << drainer, dirty >>
                      ELSE /\ IF Variant = "versionGuard"
                                 THEN /\ IF v[self].ver > pubVer
                                            THEN /\ /\ pubVal' = v[self].val
                                                    /\ pubVer' = v[self].ver
                                            ELSE /\ TRUE
                                                 /\ UNCHANGED << pubVer, 
                                                                 pubVal >>
                                      /\ pc' = [pc EXCEPT ![self] = "PubResume"]
                                      /\ UNCHANGED << drainer, dirty >>
                                 ELSE /\ IF Variant = "join"
                                            THEN /\ pubVal' = (pubVal \union v[self].val)
                                                 /\ pc' = [pc EXCEPT ![self] = "PubResume"]
                                                 /\ UNCHANGED << drainer, 
                                                                 dirty >>
                                            ELSE /\ IF Variant = "joinDelta"
                                                       THEN /\ pubVal' = (pubVal \union {v[self].ver})
                                                            /\ pc' = [pc EXCEPT ![self] = "PubResume"]
                                                            /\ UNCHANGED << drainer, 
                                                                            dirty >>
                                                       ELSE /\ IF Variant = "joinDeltaGuarded"
                                                                  THEN /\ IF v[self].val \ {v[self].ver} \subseteq pubVal
                                                                             THEN /\ pubVal' = (pubVal \union {v[self].ver})
                                                                             ELSE /\ pubVal' = (pubVal \union v[self].val)
                                                                       /\ pc' = [pc EXCEPT ![self] = "PubResume"]
                                                                       /\ UNCHANGED << drainer, 
                                                                                       dirty >>
                                                                  ELSE /\ IF drainer = NoOne
                                                                             THEN /\ drainer' = self
                                                                                  /\ pc' = [pc EXCEPT ![self] = "DrainSet"]
                                                                                  /\ dirty' = dirty
                                                                             ELSE /\ dirty' = TRUE
                                                                                  /\ pc' = [pc EXCEPT ![self] = "PubRet"]
                                                                                  /\ UNCHANGED drainer
                                                                       /\ UNCHANGED pubVal
                                      /\ UNCHANGED pubVer
                /\ UNCHANGED << owner, count, cur, writesLeft, stack, cd, v, 
                                pd, kind, d, i, wid, snap, ops >>

PubResume(self) == /\ pc[self] = "PubResume"
                   /\ \/ /\ pc' = [pc EXCEPT ![self] = "PubRet"]
                         /\ UNCHANGED <<stack, cd>>
                      \/ /\ pd[self] < MaxDepth
                         /\ /\ cd' = [cd EXCEPT ![self] = pd[self] + 1]
                            /\ stack' = [stack EXCEPT ![self] = << [ procedure |->  "Collector",
                                                                     pc        |->  "PubRet",
                                                                     cd        |->  cd[self] ] >>
                                                                 \o stack[self]]
                         /\ pc' = [pc EXCEPT ![self] = "ColStep"]
                   /\ UNCHANGED << owner, count, cur, pubVer, pubVal, 
                                   writesLeft, drainer, dirty, v, pd, kind, d, 
                                   i, wid, snap, ops >>

DrainSet(self) == /\ pc[self] = "DrainSet"
                  /\ /\ dirty' = FALSE
                     /\ pubVal' = cur.val
                     /\ pubVer' = cur.ver
                  /\ pc' = [pc EXCEPT ![self] = "DrainResume"]
                  /\ UNCHANGED << owner, count, cur, writesLeft, drainer, 
                                  stack, cd, v, pd, kind, d, i, wid, snap, ops >>

DrainResume(self) == /\ pc[self] = "DrainResume"
                     /\ \/ /\ TRUE
                           /\ pc' = [pc EXCEPT ![self] = "DrainCheck"]
                           /\ UNCHANGED <<stack, cd>>
                        \/ /\ pd[self] < MaxDepth
                           /\ /\ cd' = [cd EXCEPT ![self] = pd[self] + 1]
                              /\ stack' = [stack EXCEPT ![self] = << [ procedure |->  "Collector",
                                                                       pc        |->  "DrainCheck",
                                                                       cd        |->  cd[self] ] >>
                                                                   \o stack[self]]
                           /\ pc' = [pc EXCEPT ![self] = "ColStep"]
                     /\ UNCHANGED << owner, count, cur, pubVer, pubVal, 
                                     writesLeft, drainer, dirty, v, pd, kind, 
                                     d, i, wid, snap, ops >>

DrainCheck(self) == /\ pc[self] = "DrainCheck"
                    /\ IF dirty
                          THEN /\ pc' = [pc EXCEPT ![self] = "DrainSet"]
                               /\ UNCHANGED drainer
                          ELSE /\ drainer' = NoOne
                               /\ pc' = [pc EXCEPT ![self] = "PubRet"]
                    /\ UNCHANGED << owner, count, cur, pubVer, pubVal, 
                                    writesLeft, dirty, stack, cd, v, pd, kind, 
                                    d, i, wid, snap, ops >>

PubRet(self) == /\ pc[self] = "PubRet"
                /\ pc' = [pc EXCEPT ![self] = Head(stack[self]).pc]
                /\ v' = [v EXCEPT ![self] = Head(stack[self]).v]
                /\ pd' = [pd EXCEPT ![self] = Head(stack[self]).pd]
                /\ stack' = [stack EXCEPT ![self] = Tail(stack[self])]
                /\ UNCHANGED << owner, count, cur, pubVer, pubVal, writesLeft, 
                                drainer, dirty, cd, kind, d, i, wid, snap, ops >>

Pub(self) == PubSet(self) \/ PubResume(self) \/ DrainSet(self)
                \/ DrainResume(self) \/ DrainCheck(self) \/ PubRet(self)

WAcq(self) == /\ pc[self] = "WAcq"
              /\ IF i[self] <= Len(LocksOf(kind[self]))
                    THEN /\ owner[LocksOf(kind[self])[i[self]]] \in {NoOne, self}
                         /\ /\ count' = [count EXCEPT ![LocksOf(kind[self])[i[self]]] = count[LocksOf(kind[self])[i[self]]] + 1]
                            /\ owner' = [owner EXCEPT ![LocksOf(kind[self])[i[self]]] = self]
                         /\ i' = [i EXCEPT ![self] = i[self] + 1]
                         /\ pc' = [pc EXCEPT ![self] = "WAcq"]
                    ELSE /\ pc' = [pc EXCEPT ![self] = "WMut"]
                         /\ UNCHANGED << owner, count, i >>
              /\ UNCHANGED << cur, pubVer, pubVal, writesLeft, drainer, dirty, 
                              stack, cd, v, pd, kind, d, wid, snap, ops >>

WMut(self) == /\ pc[self] = "WMut"
              /\ wid' = [wid EXCEPT ![self] = cur.ver + 1]
              /\ cur' = [ver |-> cur.ver + 1, val |-> cur.val \union {cur.ver + 1}]
              /\ snap' = [snap EXCEPT ![self] = cur']
              /\ pc' = [pc EXCEPT ![self] = "WPubIn"]
              /\ UNCHANGED << owner, count, pubVer, pubVal, writesLeft, 
                              drainer, dirty, stack, cd, v, pd, kind, d, i, 
                              ops >>

WPubIn(self) == /\ pc[self] = "WPubIn"
                /\ IF ~PublishAfter
                      THEN /\ /\ pd' = [pd EXCEPT ![self] = d[self]]
                              /\ stack' = [stack EXCEPT ![self] = << [ procedure |->  "Pub",
                                                                       pc        |->  "WRel",
                                                                       v         |->  v[self],
                                                                       pd        |->  pd[self] ] >>
                                                                   \o stack[self]]
                              /\ v' = [v EXCEPT ![self] = snap[self]]
                           /\ pc' = [pc EXCEPT ![self] = "PubSet"]
                      ELSE /\ pc' = [pc EXCEPT ![self] = "WRel"]
                           /\ UNCHANGED << stack, v, pd >>
                /\ UNCHANGED << owner, count, cur, pubVer, pubVal, writesLeft, 
                                drainer, dirty, cd, kind, d, i, wid, snap, ops >>

WRel(self) == /\ pc[self] = "WRel"
              /\ /\ count' = [l \in LockSet |->
                                IF l \in Range(LocksOf(kind[self])) THEN count[l] - 1 ELSE count[l]]
                 /\ owner' = [l \in LockSet |->
                                IF l \in Range(LocksOf(kind[self])) /\ count[l] = 1 THEN NoOne ELSE owner[l]]
              /\ pc' = [pc EXCEPT ![self] = "WPubOut"]
              /\ UNCHANGED << cur, pubVer, pubVal, writesLeft, drainer, dirty, 
                              stack, cd, v, pd, kind, d, i, wid, snap, ops >>

WPubOut(self) == /\ pc[self] = "WPubOut"
                 /\ IF PublishAfter
                       THEN /\ /\ pd' = [pd EXCEPT ![self] = d[self]]
                               /\ stack' = [stack EXCEPT ![self] = << [ procedure |->  "Pub",
                                                                        pc        |->  "WRet",
                                                                        v         |->  v[self],
                                                                        pd        |->  pd[self] ] >>
                                                                    \o stack[self]]
                               /\ v' = [v EXCEPT ![self] = snap[self]]
                            /\ pc' = [pc EXCEPT ![self] = "PubSet"]
                       ELSE /\ pc' = [pc EXCEPT ![self] = "WRet"]
                            /\ UNCHANGED << stack, v, pd >>
                 /\ UNCHANGED << owner, count, cur, pubVer, pubVal, writesLeft, 
                                 drainer, dirty, cd, kind, d, i, wid, snap, 
                                 ops >>

WRet(self) == /\ pc[self] = "WRet"
              /\ pc' = [pc EXCEPT ![self] = Head(stack[self]).pc]
              /\ i' = [i EXCEPT ![self] = Head(stack[self]).i]
              /\ wid' = [wid EXCEPT ![self] = Head(stack[self]).wid]
              /\ snap' = [snap EXCEPT ![self] = Head(stack[self]).snap]
              /\ kind' = [kind EXCEPT ![self] = Head(stack[self]).kind]
              /\ d' = [d EXCEPT ![self] = Head(stack[self]).d]
              /\ stack' = [stack EXCEPT ![self] = Tail(stack[self])]
              /\ UNCHANGED << owner, count, cur, pubVer, pubVal, writesLeft, 
                              drainer, dirty, cd, v, pd, ops >>

Write(self) == WAcq(self) \/ WMut(self) \/ WPubIn(self) \/ WRel(self)
                  \/ WPubOut(self) \/ WRet(self)

TLoop(self) == /\ pc[self] = "TLoop"
               /\ IF ops[self] > 0
                     THEN /\ ops' = [ops EXCEPT ![self] = ops[self] - 1]
                          /\ \/ /\ writesLeft > 0
                                /\ writesLeft' = writesLeft - 1
                                /\ /\ d' = [d EXCEPT ![self] = 0]
                                   /\ kind' = [kind EXCEPT ![self] = "schedule"]
                                   /\ stack' = [stack EXCEPT ![self] = << [ procedure |->  "Write",
                                                                            pc        |->  "TLoop",
                                                                            i         |->  i[self],
                                                                            wid       |->  wid[self],
                                                                            snap      |->  snap[self],
                                                                            kind      |->  kind[self],
                                                                            d         |->  d[self] ] >>
                                                                        \o stack[self]]
                                /\ i' = [i EXCEPT ![self] = 1]
                                /\ wid' = [wid EXCEPT ![self] = 0]
                                /\ snap' = [snap EXCEPT ![self] = [ver |-> 0, val |-> {}]]
                                /\ pc' = [pc EXCEPT ![self] = "WAcq"]
                             \/ /\ writesLeft > 0
                                /\ writesLeft' = writesLeft - 1
                                /\ /\ d' = [d EXCEPT ![self] = 0]
                                   /\ kind' = [kind EXCEPT ![self] = "merge"]
                                   /\ stack' = [stack EXCEPT ![self] = << [ procedure |->  "Write",
                                                                            pc        |->  "TLoop",
                                                                            i         |->  i[self],
                                                                            wid       |->  wid[self],
                                                                            snap      |->  snap[self],
                                                                            kind      |->  kind[self],
                                                                            d         |->  d[self] ] >>
                                                                        \o stack[self]]
                                /\ i' = [i EXCEPT ![self] = 1]
                                /\ wid' = [wid EXCEPT ![self] = 0]
                                /\ snap' = [snap EXCEPT ![self] = [ver |-> 0, val |-> {}]]
                                /\ pc' = [pc EXCEPT ![self] = "WAcq"]
                             \/ /\ writesLeft > 0
                                /\ writesLeft' = writesLeft - 1
                                /\ /\ d' = [d EXCEPT ![self] = 0]
                                   /\ kind' = [kind EXCEPT ![self] = "control"]
                                   /\ stack' = [stack EXCEPT ![self] = << [ procedure |->  "Write",
                                                                            pc        |->  "TLoop",
                                                                            i         |->  i[self],
                                                                            wid       |->  wid[self],
                                                                            snap      |->  snap[self],
                                                                            kind      |->  kind[self],
                                                                            d         |->  d[self] ] >>
                                                                        \o stack[self]]
                                /\ i' = [i EXCEPT ![self] = 1]
                                /\ wid' = [wid EXCEPT ![self] = 0]
                                /\ snap' = [snap EXCEPT ![self] = [ver |-> 0, val |-> {}]]
                                /\ pc' = [pc EXCEPT ![self] = "WAcq"]
                             \/ /\ stack' = [stack EXCEPT ![self] = << [ procedure |->  "Reserve",
                                                                         pc        |->  "TLoop" ] >>
                                                                     \o stack[self]]
                                /\ pc' = [pc EXCEPT ![self] = "RsAcq"]
                                /\ UNCHANGED <<writesLeft, kind, d, i, wid, snap>>
                     ELSE /\ pc' = [pc EXCEPT ![self] = "Done"]
                          /\ UNCHANGED << writesLeft, stack, kind, d, i, wid, 
                                          snap, ops >>
               /\ UNCHANGED << owner, count, cur, pubVer, pubVal, drainer, 
                               dirty, cd, v, pd >>

Thread(self) == TLoop(self)

(* Allow infinite stuttering to prevent deadlock on termination. *)
Terminating == /\ \A self \in ProcSet: pc[self] = "Done"
               /\ UNCHANGED vars

Next == (\E self \in ProcSet:  \/ Reserve(self) \/ Collector(self)
                               \/ Pub(self) \/ Write(self))
           \/ (\E self \in Threads: Thread(self))
           \/ Terminating

Spec == Init /\ [][Next]_vars

Termination == <>(\A self \in ProcSet: pc[self] = "Done")

\* END TRANSLATION

(***************************************************************************)
(* Properties                                                              *)
(***************************************************************************)

\* No collector step runs with any lock held by its thread.
NoLockAtCollector ==
    \A t \in Threads : pc[t] \in {"ColStep", "ColRet"} => ~Holds(t)

\* A write's own value is published by the time it returns, nested writes
\* included.
OwnWriteOnReturn ==
    \A t \in Threads : pc[t] = "WRet" => wid[t] \in pubVal

\* With no call in flight anywhere, the published view is the state.
AtRest ==
    (\A t \in Threads : stack[t] = <<>>)
        => /\ pubVal = cur.val
           /\ (Variant \notin JoinVariants => pubVer = cur.ver)

\* Sanity: nothing is published that was never written.
PubWithinCur == pubVal \subseteq cur.val

\* The published view is a state the replicator was in. `cur` only ever
\* holds 1..n, so a state is a prefix.
PubIsAState ==
    /\ pubVal = 1..Cardinality(pubVal)
    /\ (Variant \notin JoinVariants => pubVer = Cardinality(pubVal))

(***************************************************************************)
(* Witnesses. Each is the negation of a state the properties above must    *)
(* be checked through, so TLC must report each one VIOLATED: a witness     *)
(* that holds means the scope never reached that state, and the passes     *)
(* above are vacuous there.                                                *)
(***************************************************************************)

\* A write made by a collector at the deepest level reaches its return.
WitnessNestedWriteReturns == ~\E t \in Threads : pc[t] = "WRet" /\ d[t] = MaxDepth

\* Two threads stand between their release and their publish at once.
WitnessTwoPublishersRace ==
    ~\E t, u \in Threads : t # u /\ pc[t] = "WPubOut" /\ pc[u] = "WPubOut"

\* Every write is spent and every thread is done.
WitnessRestAfterAllWrites ==
    ~((\A t \in Threads : pc[t] = "Done") /\ cur.ver = MaxWrites)

\* The published view never falls: <= in the lattice, and by version.
NeverFalls ==
    [][pubVal \subseteq pubVal' /\ pubVer <= pubVer']_<<pubVal, pubVer>>

=============================================================================
