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
(*   "deferred"     what shipped (#4161, #4165). A write publishes nothing *)
(*                  in its own section. Once it has let every lock go, a   *)
(*                  fresh replicator section takes the snapshot: `cur` as  *)
(*                  it stands then, with the next version only if it       *)
(*                  changed since the last snapshot. That snapshot is      *)
(*                  published by version guard. A write may change         *)
(*                  nothing. A control write's caller is resumed after its *)
(*                  publication, and may run a collector.                  *)
(*   "deferredUnderControl" as deferred, but a control write takes that    *)
(*                  snapshot and resumes its caller still holding C: what  *)
(*                  #4161 shipped for a governed node, before #4165.       *)
(*                                                                         *)
(*   "released"     the one primitive proposed for #4171. A lock's        *)
(*                  outermost hold takes the snapshot as it ends, still    *)
(*                  under the lock, and hands it to the thread. The thread *)
(*                  publishes it, by version guard, once it holds no lock  *)
(*                  at all. One entry point: whether a hold publishes is   *)
(*                  decided by what the thread holds, not by the caller.   *)
(*   "releasedEager" as released, but a lock publishes as its own hold     *)
(*                  ends, whatever else the thread holds: the mutant that  *)
(*                  puts a nested write back on the plain entry.           *)
(*   "releasedLeftInLock" as released, but what is pending is one mark     *)
(*                  left in the lock, taken by whichever thread drains     *)
(*                  first: #4165's `ledgerWritten` without its forced      *)
(*                  mark.                                                  *)
(*                                                                         *)
(* `Consumer` switches the calls the threads make. "none" is the heddle    *)
(* menu above, plus, under the released variants, `Apply`: one control     *)
(* hold around one or two node writes. Any other value is a consumer that  *)
(* holds a replicator under a session lock S of its own (the demo's        *)
(* PatchworkSession): `stitch` writes it, a peer's merge writes it,        *)
(* `disconnect` copies it to the consumer's board and detaches it, and a   *)
(* collector may take S (the mirror) or stitch.                            *)
(*   "today"        stitch writes under S, and the replicator publishes as *)
(*                  its own lock lets go, still under S.                   *)
(*   "outside"      the fix with today's public API: stitch reads the      *)
(*                  replicator under S, lets S go, then writes.            *)
(*   "under"        the proposal: S is a PublishingLock, the replicator is    *)
(*                  under it, and disconnect copies `current`.             *)
(*   "underReadsState" as under, but disconnect copies the published       *)
(*                  `state`, as today's does.                              *)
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
    MaxDepth,       \* deepest collector resumed inline
    Consumer        \* "none", or how a consumer holds the replicator under its own lock

Variants == {"underLock", "plainSet", "versionGuard", "join", "joinDelta",
             "joinDeltaGuarded", "drainFlag", "deferred", "deferredUnderControl",
             "released", "releasedEager", "releasedLeftInLock"}

\* Variants whose snapshot is taken by a fresh section after release, and
\* versioned at that snapshot, not by the write.
DeferredVariants == {"deferred", "deferredUnderControl"}

\* Variants of the one primitive (#4171): the snapshot is taken as the
\* replicator's hold ends and published once the thread holds nothing.
ReleasedVariants == {"released", "releasedEager", "releasedLeftInLock"}

\* Variants whose published version is assigned at a snapshot (`last`),
\* not by the write, and whose writes may change nothing.
SnapVersioned == DeferredVariants \union ReleasedVariants

\* Variants that publish by keeping the higher version.
GuardVariants == {"versionGuard"} \union SnapVersioned

Consumers == {"none", "today", "outside", "under", "underReadsState"}
ASSUME Consumer \in Consumers
\* The consumer's own entries are written for these pairings only.
ASSUME Consumer \in {"today", "outside"} => Variant = "versionGuard"
ASSUME Consumer \in {"under", "underReadsState"} => Variant \in ReleasedVariants

\* Variants whose published view has no version.
JoinVariants == {"join", "joinDelta", "joinDeltaGuarded"}
ASSUME Variant \in Variants
ASSUME NoOne \notin Threads

Locks == <<"C", "N", "R">>          \* the one lock order
LockSet == {"C", "N", "R", "S"}     \* S: a consumer's own lock, taken before R

\* The locks each kind of write takes, in order.
LocksOf(kind) ==
    CASE kind = "control"  -> <<"C", "N", "R">>
      [] kind = "schedule" -> <<"N", "R">>
      [] kind = "merge"    -> <<"R">>
      [] kind = "applyStep" -> <<"N", "R">>   \* a node write made under a control hold
      [] kind = "stitch"   -> <<"R">>         \* a consumer's write

\* Kinds whose caller holds, or held, a lock of its own around the write.
NestedKinds == {"applyStep", "stitch"}

NoPend == [ver |-> -1, val |-> {}]

Range(s) == {s[k] : k \in DOMAIN s}

\* The locks a write lets go at WRel. Under the released variants R went
\* with the snapshot, one step earlier.
RelSet(kind) ==
    IF Variant \in ReleasedVariants THEN Range(LocksOf(kind)) \ {"R"}
    ELSE Range(LocksOf(kind))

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
    dirty = FALSE,                      \* drainFlag only
    last = [ver |-> 0, val |-> {}],     \* deferred, released: the last snapshot taken
    pend = [t \in Threads |-> NoPend],  \* released: the snapshot a thread has yet to publish
    sharedPend = FALSE,                 \* releasedLeftInLock: the one mark left in the lock
    owe = [t \in Threads |-> {}],       \* ids a thread wrote under a hold of its own
    stitchIds = {},                     \* ids written by a consumer's stitch
    live = TRUE,                        \* consumer: the replicator is attached
    board = {};                         \* consumer: its own copy, taken at disconnect

define
    Holds(t) == \E l \in LockSet : owner[l] = t
    \* Whether a write keeps lock l past its section: C, under deferredUnderControl.
    KeepsC(l) == Variant = "deferredUnderControl" /\ l = "C"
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
        await Consumer = "none";
        call Reserve();
    or
        await Consumer = "none" /\ writesLeft > 0;
        writesLeft := writesLeft - 1;
        call Write("schedule", cd);
    or
        await Consumer # "none";
        call Mirror();
    or
        await Consumer # "none" /\ writesLeft > 0;
        writesLeft := writesLeft - 1;
        call Stitch(cd);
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
    elsif Variant \in GuardVariants then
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

\* Released variants: a thread that holds no lock publishes what its
\* holds left it.
procedure Drain(dd)
variables dsnap = [ver |-> 0, val |-> {}];
begin
  DrTake:
    if Variant = "releasedLeftInLock" then
        if sharedPend then
            sharedPend := FALSE;
            dsnap := last;
        else
            goto DrRet;
        end if;
    else
        if pend[self] = NoPend then
            goto DrRet;
        else
            dsnap := pend[self];
            pend[self] := NoPend;
        end if;
    end if;
  DrPub:
    call Pub(dsnap, dd);
  DrRet:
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
    if Variant \in SnapVersioned then
        \* `cur.ver` here only names write ids; the published version is
        \* `last.ver`, assigned at the snapshot.
        either
            wid := cur.ver + 1;
            cur := [ver |-> cur.ver + 1, val |-> cur.val \union {cur.ver + 1}];
        or
            wid := 0;   \* a write that changed nothing
        end either;
    else
        wid := cur.ver + 1;
        cur := [ver |-> cur.ver + 1, val |-> cur.val \union {cur.ver + 1}];
        snap := cur;    \* sequential within the step: the state just written
    end if;
    if kind \in NestedKinds /\ wid # 0 then
        owe[self] := owe[self] \union {wid};
        if kind = "stitch" then
            stitchIds := stitchIds \union {wid};
        end if;
    end if;
  WPubIn:
    if ~PublishAfter then
        call Pub(snap, d);
    elsif Variant \in ReleasedVariants then
        \* The replicator's hold ends: snapshot under it, hand the snapshot
        \* to the thread (or leave a mark in the lock), let R go.
        if cur.val # last.val then
            last := [ver |-> last.ver + 1, val |-> cur.val];
        end if;
        if Variant = "releasedLeftInLock" then
            sharedPend := TRUE;
        else
            pend[self] := last;     \* sequential within the step
        end if;
        count["R"] := count["R"] - 1 ||
        owner["R"] := IF count["R"] = 1 THEN NoOne ELSE owner["R"];
    end if;
  WRel:
    \* Every lock this write took, except C under deferredUnderControl.
    owner := [l \in LockSet |->
                IF l \in RelSet(kind) /\ count[l] = 1 /\ ~KeepsC(l)
                THEN NoOne ELSE owner[l]] ||
    count := [l \in LockSet |->
                IF l \in RelSet(kind) /\ ~KeepsC(l) THEN count[l] - 1 ELSE count[l]];
  WPubOut:
    \* Every variant but the deferred ones is done here, in one step as before.
    if Variant \notin DeferredVariants then
        if Variant \in ReleasedVariants then
            goto WRDrain;
        elsif PublishAfter then
            call Pub(snap, d);
            goto WRet;
        else
            goto WRet;
        end if;
    end if;
  WDrainN:
    \* A control write's sink.publish: a node-lock hold that marks the
    \* ledger written, then lets go.
    if kind = "control" then
        await owner["N"] \in {NoOne, self};
        owner["N"] := self || count["N"] := count["N"] + 1;
    end if;
  WDrainNRel:
    if kind = "control" then
        count["N"] := count["N"] - 1 ||
        owner["N"] := IF count["N"] = 1 THEN NoOne ELSE owner["N"];
    end if;
  WDrainAcq:
    \* quilter.publish(): an empty replicator section, whose exit snapshots.
    await owner["R"] \in {NoOne, self};
    owner["R"] := self || count["R"] := count["R"] + 1;
  WDrainSnap:
    if cur.val # last.val then
        last := [ver |-> last.ver + 1, val |-> cur.val];
    end if;
    snap := last;   \* sequential within the step
  WDrainRel:
    count["R"] := count["R"] - 1 ||
    owner["R"] := IF count["R"] = 1 THEN NoOne ELSE owner["R"];
  WDrainPub:
    call Pub(snap, d);
  WComplete:
    \* A control write's caller, completed after the publication, resumed
    \* inline on this thread.
    if kind = "control" then
        either
            skip;
        or
            await d < MaxDepth;
            call Collector(d + 1);
        end either;
    end if;
  WRelC:
    if KeepsC("C") /\ kind = "control" then
        count["C"] := count["C"] - 1 ||
        owner["C"] := IF count["C"] = 1 THEN NoOne ELSE owner["C"];
    end if;
  WRet:
    return;
  WRDrain:
    \* Released: publish only when this thread holds nothing. The eager
    \* mutant publishes whatever it holds.
    if Variant = "releasedEager" \/ ~Holds(self) then
        call Drain(d);
    end if;
  WRComplete:
    if kind = "control" then
        either
            skip;
        or
            await d < MaxDepth;
            call Collector(d + 1);
        end either;
    end if;
  WRDone:
    goto WRet;
end procedure;

\* Released variants: a control apply that holds C around one or two node
\* writes, as an Activate that also flushes a buffered charge does, or a
\* Quiesce. Its effects run once C is let go.
procedure Apply(ad)
begin
  ApAcq:
    await owner["C"] \in {NoOne, self};
    owner["C"] := self || count["C"] := count["C"] + 1;
  ApOne:
    call Write("applyStep", ad);
  ApTwo:
    either
        skip;
    or
        await writesLeft > 0;
        writesLeft := writesLeft - 1;
        call Write("applyStep", ad);
    end either;
  ApRel:
    count["C"] := count["C"] - 1 ||
    owner["C"] := IF count["C"] = 1 THEN NoOne ELSE owner["C"];
  ApDrain:
    if ~Holds(self) then
        call Drain(ad);
    end if;
  ApComplete:
    either
        skip;
    or
        await ad < MaxDepth;
        call Collector(ad + 1);
    end either;
  ApRet:
    return;
end procedure;

\* The consumer's mirror collector: takes its own lock, lets it go.
procedure Mirror()
begin
  MiAcq:
    await owner["S"] \in {NoOne, self};
    owner["S"] := self || count["S"] := count["S"] + 1;
  MiRel:
    count["S"] := count["S"] - 1 ||
    owner["S"] := IF count["S"] = 1 THEN NoOne ELSE owner["S"];
  MiRet:
    return;
end procedure;

\* The consumer's write. An offline stitch goes straight to the board
\* under S and is left out: it cannot be lost to this race.
procedure Stitch(sd)
variables sawLive = FALSE;
begin
  StAcq:
    await owner["S"] \in {NoOne, self};
    owner["S"] := self || count["S"] := count["S"] + 1;
    sawLive := live;
  StEarly:
    if Consumer = "outside" then
        count["S"] := count["S"] - 1 ||
        owner["S"] := IF count["S"] = 1 THEN NoOne ELSE owner["S"];
    end if;
  StWrite:
    if sawLive then
        call Write("stitch", sd);
    end if;
  StRel:
    if Consumer # "outside" then
        count["S"] := count["S"] - 1 ||
        owner["S"] := IF count["S"] = 1 THEN NoOne ELSE owner["S"];
    end if;
  StDrain:
    if Variant \in ReleasedVariants /\ ~Holds(self) then
        call Drain(sd);
    end if;
  StRet:
    return;
end procedure;

\* The consumer goes offline: under S, copy the replicator to the board and
\* detach it.
procedure Disconnect()
begin
  DcAcq:
    await owner["S"] \in {NoOne, self};
    owner["S"] := self || count["S"] := count["S"] + 1;
  DcCopy:
    if live then
        board := IF Consumer = "under" THEN cur.val ELSE pubVal;
        live := FALSE;
    end if;
  DcRel:
    count["S"] := count["S"] - 1 ||
    owner["S"] := IF count["S"] = 1 THEN NoOne ELSE owner["S"];
  DcRet:
    return;
end procedure;

process Thread \in Threads
variables ops = OpsPerThread;
begin
  TLoop:
    while ops > 0 do
        ops := ops - 1;
        either
            await Consumer = "none" /\ writesLeft > 0;
            writesLeft := writesLeft - 1;
            call Write("schedule", 0);
        or
            \* A peer's frame; a detached replicator merges none.
            await writesLeft > 0 /\ live;
            writesLeft := writesLeft - 1;
            call Write("merge", 0);
        or
            await Consumer = "none" /\ writesLeft > 0;
            writesLeft := writesLeft - 1;
            call Write("control", 0);
        or
            await Consumer = "none";
            call Reserve();
        or
            await Consumer = "none" /\ Variant \in ReleasedVariants /\ writesLeft > 0;
            writesLeft := writesLeft - 1;
            call Apply(0);
        or
            await Consumer # "none" /\ writesLeft > 0;
            writesLeft := writesLeft - 1;
            call Stitch(0);
        or
            await Consumer # "none" /\ live;
            call Disconnect();
        or
            \* Always enabled, as Reserve is on the heddle menu: a reader of
            \* the board, so a thread with no write left can still finish.
            await Consumer # "none";
            call Mirror();
        end either;
    end while;
end process;
end algorithm;
***************************************************************************)
\* BEGIN TRANSLATION
CONSTANT defaultInitValue
VARIABLES owner, count, cur, pubVer, pubVal, writesLeft, drainer, dirty, last, 
          pend, sharedPend, owe, stitchIds, live, board, pc, stack

(* define statement *)
Holds(t) == \E l \in LockSet : owner[l] = t

KeepsC(l) == Variant = "deferredUnderControl" /\ l = "C"

VARIABLES cd, v, pd, dd, dsnap, kind, d, i, wid, snap, ad, sd, sawLive, ops

vars == << owner, count, cur, pubVer, pubVal, writesLeft, drainer, dirty, 
           last, pend, sharedPend, owe, stitchIds, live, board, pc, stack, cd, 
           v, pd, dd, dsnap, kind, d, i, wid, snap, ad, sd, sawLive, ops >>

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
        /\ last = [ver |-> 0, val |-> {}]
        /\ pend = [t \in Threads |-> NoPend]
        /\ sharedPend = FALSE
        /\ owe = [t \in Threads |-> {}]
        /\ stitchIds = {}
        /\ live = TRUE
        /\ board = {}
        (* Procedure Collector *)
        /\ cd = [ self \in ProcSet |-> defaultInitValue]
        (* Procedure Pub *)
        /\ v = [ self \in ProcSet |-> defaultInitValue]
        /\ pd = [ self \in ProcSet |-> defaultInitValue]
        (* Procedure Drain *)
        /\ dd = [ self \in ProcSet |-> defaultInitValue]
        /\ dsnap = [ self \in ProcSet |-> [ver |-> 0, val |-> {}]]
        (* Procedure Write *)
        /\ kind = [ self \in ProcSet |-> defaultInitValue]
        /\ d = [ self \in ProcSet |-> defaultInitValue]
        /\ i = [ self \in ProcSet |-> 1]
        /\ wid = [ self \in ProcSet |-> 0]
        /\ snap = [ self \in ProcSet |-> [ver |-> 0, val |-> {}]]
        (* Procedure Apply *)
        /\ ad = [ self \in ProcSet |-> defaultInitValue]
        (* Procedure Stitch *)
        /\ sd = [ self \in ProcSet |-> defaultInitValue]
        /\ sawLive = [ self \in ProcSet |-> FALSE]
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
                               last, pend, sharedPend, owe, stitchIds, live, 
                               board, stack, cd, v, pd, dd, dsnap, kind, d, i, 
                               wid, snap, ad, sd, sawLive, ops >>

RsRel(self) == /\ pc[self] = "RsRel"
               /\ /\ count' = [count EXCEPT !["N"] = count["N"] - 1]
                  /\ owner' = [owner EXCEPT !["N"] = IF count["N"] = 1 THEN NoOne ELSE owner["N"]]
               /\ pc' = [pc EXCEPT ![self] = "RsRet"]
               /\ UNCHANGED << cur, pubVer, pubVal, writesLeft, drainer, dirty, 
                               last, pend, sharedPend, owe, stitchIds, live, 
                               board, stack, cd, v, pd, dd, dsnap, kind, d, i, 
                               wid, snap, ad, sd, sawLive, ops >>

RsRet(self) == /\ pc[self] = "RsRet"
               /\ pc' = [pc EXCEPT ![self] = Head(stack[self]).pc]
               /\ stack' = [stack EXCEPT ![self] = Tail(stack[self])]
               /\ UNCHANGED << owner, count, cur, pubVer, pubVal, writesLeft, 
                               drainer, dirty, last, pend, sharedPend, owe, 
                               stitchIds, live, board, cd, v, pd, dd, dsnap, 
                               kind, d, i, wid, snap, ad, sd, sawLive, ops >>

Reserve(self) == RsAcq(self) \/ RsRel(self) \/ RsRet(self)

ColStep(self) == /\ pc[self] = "ColStep"
                 /\ \/ /\ TRUE
                       /\ pc' = [pc EXCEPT ![self] = "ColRet"]
                       /\ UNCHANGED <<writesLeft, stack, kind, d, i, wid, snap, sd, sawLive>>
                    \/ /\ Consumer = "none"
                       /\ stack' = [stack EXCEPT ![self] = << [ procedure |->  "Reserve",
                                                                pc        |->  "ColRet" ] >>
                                                            \o stack[self]]
                       /\ pc' = [pc EXCEPT ![self] = "RsAcq"]
                       /\ UNCHANGED <<writesLeft, kind, d, i, wid, snap, sd, sawLive>>
                    \/ /\ Consumer = "none" /\ writesLeft > 0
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
                       /\ UNCHANGED <<sd, sawLive>>
                    \/ /\ Consumer # "none"
                       /\ stack' = [stack EXCEPT ![self] = << [ procedure |->  "Mirror",
                                                                pc        |->  "ColRet" ] >>
                                                            \o stack[self]]
                       /\ pc' = [pc EXCEPT ![self] = "MiAcq"]
                       /\ UNCHANGED <<writesLeft, kind, d, i, wid, snap, sd, sawLive>>
                    \/ /\ Consumer # "none" /\ writesLeft > 0
                       /\ writesLeft' = writesLeft - 1
                       /\ /\ sd' = [sd EXCEPT ![self] = cd[self]]
                          /\ stack' = [stack EXCEPT ![self] = << [ procedure |->  "Stitch",
                                                                   pc        |->  "ColRet",
                                                                   sawLive   |->  sawLive[self],
                                                                   sd        |->  sd[self] ] >>
                                                               \o stack[self]]
                       /\ sawLive' = [sawLive EXCEPT ![self] = FALSE]
                       /\ pc' = [pc EXCEPT ![self] = "StAcq"]
                       /\ UNCHANGED <<kind, d, i, wid, snap>>
                 /\ UNCHANGED << owner, count, cur, pubVer, pubVal, drainer, 
                                 dirty, last, pend, sharedPend, owe, stitchIds, 
                                 live, board, cd, v, pd, dd, dsnap, ad, ops >>

ColRet(self) == /\ pc[self] = "ColRet"
                /\ pc' = [pc EXCEPT ![self] = Head(stack[self]).pc]
                /\ cd' = [cd EXCEPT ![self] = Head(stack[self]).cd]
                /\ stack' = [stack EXCEPT ![self] = Tail(stack[self])]
                /\ UNCHANGED << owner, count, cur, pubVer, pubVal, writesLeft, 
                                drainer, dirty, last, pend, sharedPend, owe, 
                                stitchIds, live, board, v, pd, dd, dsnap, kind, 
                                d, i, wid, snap, ad, sd, sawLive, ops >>

Collector(self) == ColStep(self) \/ ColRet(self)

PubSet(self) == /\ pc[self] = "PubSet"
                /\ IF Variant = "underLock" \/ Variant = "plainSet"
                      THEN /\ /\ pubVal' = v[self].val
                              /\ pubVer' = v[self].ver
                           /\ pc' = [pc EXCEPT ![self] = "PubResume"]
                           /\ UNCHANGED << drainer, dirty >>
                      ELSE /\ IF Variant \in GuardVariants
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
                /\ UNCHANGED << owner, count, cur, writesLeft, last, pend, 
                                sharedPend, owe, stitchIds, live, board, stack, 
                                cd, v, pd, dd, dsnap, kind, d, i, wid, snap, 
                                ad, sd, sawLive, ops >>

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
                                   writesLeft, drainer, dirty, last, pend, 
                                   sharedPend, owe, stitchIds, live, board, v, 
                                   pd, dd, dsnap, kind, d, i, wid, snap, ad, 
                                   sd, sawLive, ops >>

DrainSet(self) == /\ pc[self] = "DrainSet"
                  /\ /\ dirty' = FALSE
                     /\ pubVal' = cur.val
                     /\ pubVer' = cur.ver
                  /\ pc' = [pc EXCEPT ![self] = "DrainResume"]
                  /\ UNCHANGED << owner, count, cur, writesLeft, drainer, last, 
                                  pend, sharedPend, owe, stitchIds, live, 
                                  board, stack, cd, v, pd, dd, dsnap, kind, d, 
                                  i, wid, snap, ad, sd, sawLive, ops >>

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
                                     writesLeft, drainer, dirty, last, pend, 
                                     sharedPend, owe, stitchIds, live, board, 
                                     v, pd, dd, dsnap, kind, d, i, wid, snap, 
                                     ad, sd, sawLive, ops >>

DrainCheck(self) == /\ pc[self] = "DrainCheck"
                    /\ IF dirty
                          THEN /\ pc' = [pc EXCEPT ![self] = "DrainSet"]
                               /\ UNCHANGED drainer
                          ELSE /\ drainer' = NoOne
                               /\ pc' = [pc EXCEPT ![self] = "PubRet"]
                    /\ UNCHANGED << owner, count, cur, pubVer, pubVal, 
                                    writesLeft, dirty, last, pend, sharedPend, 
                                    owe, stitchIds, live, board, stack, cd, v, 
                                    pd, dd, dsnap, kind, d, i, wid, snap, ad, 
                                    sd, sawLive, ops >>

PubRet(self) == /\ pc[self] = "PubRet"
                /\ pc' = [pc EXCEPT ![self] = Head(stack[self]).pc]
                /\ v' = [v EXCEPT ![self] = Head(stack[self]).v]
                /\ pd' = [pd EXCEPT ![self] = Head(stack[self]).pd]
                /\ stack' = [stack EXCEPT ![self] = Tail(stack[self])]
                /\ UNCHANGED << owner, count, cur, pubVer, pubVal, writesLeft, 
                                drainer, dirty, last, pend, sharedPend, owe, 
                                stitchIds, live, board, cd, dd, dsnap, kind, d, 
                                i, wid, snap, ad, sd, sawLive, ops >>

Pub(self) == PubSet(self) \/ PubResume(self) \/ DrainSet(self)
                \/ DrainResume(self) \/ DrainCheck(self) \/ PubRet(self)

DrTake(self) == /\ pc[self] = "DrTake"
                /\ IF Variant = "releasedLeftInLock"
                      THEN /\ IF sharedPend
                                 THEN /\ sharedPend' = FALSE
                                      /\ dsnap' = [dsnap EXCEPT ![self] = last]
                                      /\ pc' = [pc EXCEPT ![self] = "DrPub"]
                                 ELSE /\ pc' = [pc EXCEPT ![self] = "DrRet"]
                                      /\ UNCHANGED << sharedPend, dsnap >>
                           /\ pend' = pend
                      ELSE /\ IF pend[self] = NoPend
                                 THEN /\ pc' = [pc EXCEPT ![self] = "DrRet"]
                                      /\ UNCHANGED << pend, dsnap >>
                                 ELSE /\ dsnap' = [dsnap EXCEPT ![self] = pend[self]]
                                      /\ pend' = [pend EXCEPT ![self] = NoPend]
                                      /\ pc' = [pc EXCEPT ![self] = "DrPub"]
                           /\ UNCHANGED sharedPend
                /\ UNCHANGED << owner, count, cur, pubVer, pubVal, writesLeft, 
                                drainer, dirty, last, owe, stitchIds, live, 
                                board, stack, cd, v, pd, dd, kind, d, i, wid, 
                                snap, ad, sd, sawLive, ops >>

DrPub(self) == /\ pc[self] = "DrPub"
               /\ /\ pd' = [pd EXCEPT ![self] = dd[self]]
                  /\ stack' = [stack EXCEPT ![self] = << [ procedure |->  "Pub",
                                                           pc        |->  "DrRet",
                                                           v         |->  v[self],
                                                           pd        |->  pd[self] ] >>
                                                       \o stack[self]]
                  /\ v' = [v EXCEPT ![self] = dsnap[self]]
               /\ pc' = [pc EXCEPT ![self] = "PubSet"]
               /\ UNCHANGED << owner, count, cur, pubVer, pubVal, writesLeft, 
                               drainer, dirty, last, pend, sharedPend, owe, 
                               stitchIds, live, board, cd, dd, dsnap, kind, d, 
                               i, wid, snap, ad, sd, sawLive, ops >>

DrRet(self) == /\ pc[self] = "DrRet"
               /\ pc' = [pc EXCEPT ![self] = Head(stack[self]).pc]
               /\ dsnap' = [dsnap EXCEPT ![self] = Head(stack[self]).dsnap]
               /\ dd' = [dd EXCEPT ![self] = Head(stack[self]).dd]
               /\ stack' = [stack EXCEPT ![self] = Tail(stack[self])]
               /\ UNCHANGED << owner, count, cur, pubVer, pubVal, writesLeft, 
                               drainer, dirty, last, pend, sharedPend, owe, 
                               stitchIds, live, board, cd, v, pd, kind, d, i, 
                               wid, snap, ad, sd, sawLive, ops >>

Drain(self) == DrTake(self) \/ DrPub(self) \/ DrRet(self)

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
                              last, pend, sharedPend, owe, stitchIds, live, 
                              board, stack, cd, v, pd, dd, dsnap, kind, d, wid, 
                              snap, ad, sd, sawLive, ops >>

WMut(self) == /\ pc[self] = "WMut"
              /\ IF Variant \in SnapVersioned
                    THEN /\ \/ /\ wid' = [wid EXCEPT ![self] = cur.ver + 1]
                               /\ cur' = [ver |-> cur.ver + 1, val |-> cur.val \union {cur.ver + 1}]
                            \/ /\ wid' = [wid EXCEPT ![self] = 0]
                               /\ cur' = cur
                         /\ snap' = snap
                    ELSE /\ wid' = [wid EXCEPT ![self] = cur.ver + 1]
                         /\ cur' = [ver |-> cur.ver + 1, val |-> cur.val \union {cur.ver + 1}]
                         /\ snap' = [snap EXCEPT ![self] = cur']
              /\ IF kind[self] \in NestedKinds /\ wid'[self] # 0
                    THEN /\ owe' = [owe EXCEPT ![self] = owe[self] \union {wid'[self]}]
                         /\ IF kind[self] = "stitch"
                               THEN /\ stitchIds' = (stitchIds \union {wid'[self]})
                               ELSE /\ TRUE
                                    /\ UNCHANGED stitchIds
                    ELSE /\ TRUE
                         /\ UNCHANGED << owe, stitchIds >>
              /\ pc' = [pc EXCEPT ![self] = "WPubIn"]
              /\ UNCHANGED << owner, count, pubVer, pubVal, writesLeft, 
                              drainer, dirty, last, pend, sharedPend, live, 
                              board, stack, cd, v, pd, dd, dsnap, kind, d, i, 
                              ad, sd, sawLive, ops >>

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
                           /\ UNCHANGED << owner, count, last, pend, 
                                           sharedPend >>
                      ELSE /\ IF Variant \in ReleasedVariants
                                 THEN /\ IF cur.val # last.val
                                            THEN /\ last' = [ver |-> last.ver + 1, val |-> cur.val]
                                            ELSE /\ TRUE
                                                 /\ last' = last
                                      /\ IF Variant = "releasedLeftInLock"
                                            THEN /\ sharedPend' = TRUE
                                                 /\ pend' = pend
                                            ELSE /\ pend' = [pend EXCEPT ![self] = last']
                                                 /\ UNCHANGED sharedPend
                                      /\ /\ count' = [count EXCEPT !["R"] = count["R"] - 1]
                                         /\ owner' = [owner EXCEPT !["R"] = IF count["R"] = 1 THEN NoOne ELSE owner["R"]]
                                 ELSE /\ TRUE
                                      /\ UNCHANGED << owner, count, last, pend, 
                                                      sharedPend >>
                           /\ pc' = [pc EXCEPT ![self] = "WRel"]
                           /\ UNCHANGED << stack, v, pd >>
                /\ UNCHANGED << cur, pubVer, pubVal, writesLeft, drainer, 
                                dirty, owe, stitchIds, live, board, cd, dd, 
                                dsnap, kind, d, i, wid, snap, ad, sd, sawLive, 
                                ops >>

WRel(self) == /\ pc[self] = "WRel"
              /\ /\ count' = [l \in LockSet |->
                                IF l \in RelSet(kind[self]) /\ ~KeepsC(l) THEN count[l] - 1 ELSE count[l]]
                 /\ owner' = [l \in LockSet |->
                                IF l \in RelSet(kind[self]) /\ count[l] = 1 /\ ~KeepsC(l)
                                THEN NoOne ELSE owner[l]]
              /\ pc' = [pc EXCEPT ![self] = "WPubOut"]
              /\ UNCHANGED << cur, pubVer, pubVal, writesLeft, drainer, dirty, 
                              last, pend, sharedPend, owe, stitchIds, live, 
                              board, stack, cd, v, pd, dd, dsnap, kind, d, i, 
                              wid, snap, ad, sd, sawLive, ops >>

WPubOut(self) == /\ pc[self] = "WPubOut"
                 /\ IF Variant \notin DeferredVariants
                       THEN /\ IF Variant \in ReleasedVariants
                                  THEN /\ pc' = [pc EXCEPT ![self] = "WRDrain"]
                                       /\ UNCHANGED << stack, v, pd >>
                                  ELSE /\ IF PublishAfter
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
                       ELSE /\ pc' = [pc EXCEPT ![self] = "WDrainN"]
                            /\ UNCHANGED << stack, v, pd >>
                 /\ UNCHANGED << owner, count, cur, pubVer, pubVal, writesLeft, 
                                 drainer, dirty, last, pend, sharedPend, owe, 
                                 stitchIds, live, board, cd, dd, dsnap, kind, 
                                 d, i, wid, snap, ad, sd, sawLive, ops >>

WDrainN(self) == /\ pc[self] = "WDrainN"
                 /\ IF kind[self] = "control"
                       THEN /\ owner["N"] \in {NoOne, self}
                            /\ /\ count' = [count EXCEPT !["N"] = count["N"] + 1]
                               /\ owner' = [owner EXCEPT !["N"] = self]
                       ELSE /\ TRUE
                            /\ UNCHANGED << owner, count >>
                 /\ pc' = [pc EXCEPT ![self] = "WDrainNRel"]
                 /\ UNCHANGED << cur, pubVer, pubVal, writesLeft, drainer, 
                                 dirty, last, pend, sharedPend, owe, stitchIds, 
                                 live, board, stack, cd, v, pd, dd, dsnap, 
                                 kind, d, i, wid, snap, ad, sd, sawLive, ops >>

WDrainNRel(self) == /\ pc[self] = "WDrainNRel"
                    /\ IF kind[self] = "control"
                          THEN /\ /\ count' = [count EXCEPT !["N"] = count["N"] - 1]
                                  /\ owner' = [owner EXCEPT !["N"] = IF count["N"] = 1 THEN NoOne ELSE owner["N"]]
                          ELSE /\ TRUE
                               /\ UNCHANGED << owner, count >>
                    /\ pc' = [pc EXCEPT ![self] = "WDrainAcq"]
                    /\ UNCHANGED << cur, pubVer, pubVal, writesLeft, drainer, 
                                    dirty, last, pend, sharedPend, owe, 
                                    stitchIds, live, board, stack, cd, v, pd, 
                                    dd, dsnap, kind, d, i, wid, snap, ad, sd, 
                                    sawLive, ops >>

WDrainAcq(self) == /\ pc[self] = "WDrainAcq"
                   /\ owner["R"] \in {NoOne, self}
                   /\ /\ count' = [count EXCEPT !["R"] = count["R"] + 1]
                      /\ owner' = [owner EXCEPT !["R"] = self]
                   /\ pc' = [pc EXCEPT ![self] = "WDrainSnap"]
                   /\ UNCHANGED << cur, pubVer, pubVal, writesLeft, drainer, 
                                   dirty, last, pend, sharedPend, owe, 
                                   stitchIds, live, board, stack, cd, v, pd, 
                                   dd, dsnap, kind, d, i, wid, snap, ad, sd, 
                                   sawLive, ops >>

WDrainSnap(self) == /\ pc[self] = "WDrainSnap"
                    /\ IF cur.val # last.val
                          THEN /\ last' = [ver |-> last.ver + 1, val |-> cur.val]
                          ELSE /\ TRUE
                               /\ last' = last
                    /\ snap' = [snap EXCEPT ![self] = last']
                    /\ pc' = [pc EXCEPT ![self] = "WDrainRel"]
                    /\ UNCHANGED << owner, count, cur, pubVer, pubVal, 
                                    writesLeft, drainer, dirty, pend, 
                                    sharedPend, owe, stitchIds, live, board, 
                                    stack, cd, v, pd, dd, dsnap, kind, d, i, 
                                    wid, ad, sd, sawLive, ops >>

WDrainRel(self) == /\ pc[self] = "WDrainRel"
                   /\ /\ count' = [count EXCEPT !["R"] = count["R"] - 1]
                      /\ owner' = [owner EXCEPT !["R"] = IF count["R"] = 1 THEN NoOne ELSE owner["R"]]
                   /\ pc' = [pc EXCEPT ![self] = "WDrainPub"]
                   /\ UNCHANGED << cur, pubVer, pubVal, writesLeft, drainer, 
                                   dirty, last, pend, sharedPend, owe, 
                                   stitchIds, live, board, stack, cd, v, pd, 
                                   dd, dsnap, kind, d, i, wid, snap, ad, sd, 
                                   sawLive, ops >>

WDrainPub(self) == /\ pc[self] = "WDrainPub"
                   /\ /\ pd' = [pd EXCEPT ![self] = d[self]]
                      /\ stack' = [stack EXCEPT ![self] = << [ procedure |->  "Pub",
                                                               pc        |->  "WComplete",
                                                               v         |->  v[self],
                                                               pd        |->  pd[self] ] >>
                                                           \o stack[self]]
                      /\ v' = [v EXCEPT ![self] = snap[self]]
                   /\ pc' = [pc EXCEPT ![self] = "PubSet"]
                   /\ UNCHANGED << owner, count, cur, pubVer, pubVal, 
                                   writesLeft, drainer, dirty, last, pend, 
                                   sharedPend, owe, stitchIds, live, board, cd, 
                                   dd, dsnap, kind, d, i, wid, snap, ad, sd, 
                                   sawLive, ops >>

WComplete(self) == /\ pc[self] = "WComplete"
                   /\ IF kind[self] = "control"
                         THEN /\ \/ /\ TRUE
                                    /\ pc' = [pc EXCEPT ![self] = "WRelC"]
                                    /\ UNCHANGED <<stack, cd>>
                                 \/ /\ d[self] < MaxDepth
                                    /\ /\ cd' = [cd EXCEPT ![self] = d[self] + 1]
                                       /\ stack' = [stack EXCEPT ![self] = << [ procedure |->  "Collector",
                                                                                pc        |->  "WRelC",
                                                                                cd        |->  cd[self] ] >>
                                                                            \o stack[self]]
                                    /\ pc' = [pc EXCEPT ![self] = "ColStep"]
                         ELSE /\ pc' = [pc EXCEPT ![self] = "WRelC"]
                              /\ UNCHANGED << stack, cd >>
                   /\ UNCHANGED << owner, count, cur, pubVer, pubVal, 
                                   writesLeft, drainer, dirty, last, pend, 
                                   sharedPend, owe, stitchIds, live, board, v, 
                                   pd, dd, dsnap, kind, d, i, wid, snap, ad, 
                                   sd, sawLive, ops >>

WRelC(self) == /\ pc[self] = "WRelC"
               /\ IF KeepsC("C") /\ kind[self] = "control"
                     THEN /\ /\ count' = [count EXCEPT !["C"] = count["C"] - 1]
                             /\ owner' = [owner EXCEPT !["C"] = IF count["C"] = 1 THEN NoOne ELSE owner["C"]]
                     ELSE /\ TRUE
                          /\ UNCHANGED << owner, count >>
               /\ pc' = [pc EXCEPT ![self] = "WRet"]
               /\ UNCHANGED << cur, pubVer, pubVal, writesLeft, drainer, dirty, 
                               last, pend, sharedPend, owe, stitchIds, live, 
                               board, stack, cd, v, pd, dd, dsnap, kind, d, i, 
                               wid, snap, ad, sd, sawLive, ops >>

WRet(self) == /\ pc[self] = "WRet"
              /\ pc' = [pc EXCEPT ![self] = Head(stack[self]).pc]
              /\ i' = [i EXCEPT ![self] = Head(stack[self]).i]
              /\ wid' = [wid EXCEPT ![self] = Head(stack[self]).wid]
              /\ snap' = [snap EXCEPT ![self] = Head(stack[self]).snap]
              /\ kind' = [kind EXCEPT ![self] = Head(stack[self]).kind]
              /\ d' = [d EXCEPT ![self] = Head(stack[self]).d]
              /\ stack' = [stack EXCEPT ![self] = Tail(stack[self])]
              /\ UNCHANGED << owner, count, cur, pubVer, pubVal, writesLeft, 
                              drainer, dirty, last, pend, sharedPend, owe, 
                              stitchIds, live, board, cd, v, pd, dd, dsnap, ad, 
                              sd, sawLive, ops >>

WRDrain(self) == /\ pc[self] = "WRDrain"
                 /\ IF Variant = "releasedEager" \/ ~Holds(self)
                       THEN /\ /\ dd' = [dd EXCEPT ![self] = d[self]]
                               /\ stack' = [stack EXCEPT ![self] = << [ procedure |->  "Drain",
                                                                        pc        |->  "WRComplete",
                                                                        dsnap     |->  dsnap[self],
                                                                        dd        |->  dd[self] ] >>
                                                                    \o stack[self]]
                            /\ dsnap' = [dsnap EXCEPT ![self] = [ver |-> 0, val |-> {}]]
                            /\ pc' = [pc EXCEPT ![self] = "DrTake"]
                       ELSE /\ pc' = [pc EXCEPT ![self] = "WRComplete"]
                            /\ UNCHANGED << stack, dd, dsnap >>
                 /\ UNCHANGED << owner, count, cur, pubVer, pubVal, writesLeft, 
                                 drainer, dirty, last, pend, sharedPend, owe, 
                                 stitchIds, live, board, cd, v, pd, kind, d, i, 
                                 wid, snap, ad, sd, sawLive, ops >>

WRComplete(self) == /\ pc[self] = "WRComplete"
                    /\ IF kind[self] = "control"
                          THEN /\ \/ /\ TRUE
                                     /\ pc' = [pc EXCEPT ![self] = "WRDone"]
                                     /\ UNCHANGED <<stack, cd>>
                                  \/ /\ d[self] < MaxDepth
                                     /\ /\ cd' = [cd EXCEPT ![self] = d[self] + 1]
                                        /\ stack' = [stack EXCEPT ![self] = << [ procedure |->  "Collector",
                                                                                 pc        |->  "WRDone",
                                                                                 cd        |->  cd[self] ] >>
                                                                             \o stack[self]]
                                     /\ pc' = [pc EXCEPT ![self] = "ColStep"]
                          ELSE /\ pc' = [pc EXCEPT ![self] = "WRDone"]
                               /\ UNCHANGED << stack, cd >>
                    /\ UNCHANGED << owner, count, cur, pubVer, pubVal, 
                                    writesLeft, drainer, dirty, last, pend, 
                                    sharedPend, owe, stitchIds, live, board, v, 
                                    pd, dd, dsnap, kind, d, i, wid, snap, ad, 
                                    sd, sawLive, ops >>

WRDone(self) == /\ pc[self] = "WRDone"
                /\ pc' = [pc EXCEPT ![self] = "WRet"]
                /\ UNCHANGED << owner, count, cur, pubVer, pubVal, writesLeft, 
                                drainer, dirty, last, pend, sharedPend, owe, 
                                stitchIds, live, board, stack, cd, v, pd, dd, 
                                dsnap, kind, d, i, wid, snap, ad, sd, sawLive, 
                                ops >>

Write(self) == WAcq(self) \/ WMut(self) \/ WPubIn(self) \/ WRel(self)
                  \/ WPubOut(self) \/ WDrainN(self) \/ WDrainNRel(self)
                  \/ WDrainAcq(self) \/ WDrainSnap(self) \/ WDrainRel(self)
                  \/ WDrainPub(self) \/ WComplete(self) \/ WRelC(self)
                  \/ WRet(self) \/ WRDrain(self) \/ WRComplete(self)
                  \/ WRDone(self)

ApAcq(self) == /\ pc[self] = "ApAcq"
               /\ owner["C"] \in {NoOne, self}
               /\ /\ count' = [count EXCEPT !["C"] = count["C"] + 1]
                  /\ owner' = [owner EXCEPT !["C"] = self]
               /\ pc' = [pc EXCEPT ![self] = "ApOne"]
               /\ UNCHANGED << cur, pubVer, pubVal, writesLeft, drainer, dirty, 
                               last, pend, sharedPend, owe, stitchIds, live, 
                               board, stack, cd, v, pd, dd, dsnap, kind, d, i, 
                               wid, snap, ad, sd, sawLive, ops >>

ApOne(self) == /\ pc[self] = "ApOne"
               /\ /\ d' = [d EXCEPT ![self] = ad[self]]
                  /\ kind' = [kind EXCEPT ![self] = "applyStep"]
                  /\ stack' = [stack EXCEPT ![self] = << [ procedure |->  "Write",
                                                           pc        |->  "ApTwo",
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
               /\ UNCHANGED << owner, count, cur, pubVer, pubVal, writesLeft, 
                               drainer, dirty, last, pend, sharedPend, owe, 
                               stitchIds, live, board, cd, v, pd, dd, dsnap, 
                               ad, sd, sawLive, ops >>

ApTwo(self) == /\ pc[self] = "ApTwo"
               /\ \/ /\ TRUE
                     /\ pc' = [pc EXCEPT ![self] = "ApRel"]
                     /\ UNCHANGED <<writesLeft, stack, kind, d, i, wid, snap>>
                  \/ /\ writesLeft > 0
                     /\ writesLeft' = writesLeft - 1
                     /\ /\ d' = [d EXCEPT ![self] = ad[self]]
                        /\ kind' = [kind EXCEPT ![self] = "applyStep"]
                        /\ stack' = [stack EXCEPT ![self] = << [ procedure |->  "Write",
                                                                 pc        |->  "ApRel",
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
                               dirty, last, pend, sharedPend, owe, stitchIds, 
                               live, board, cd, v, pd, dd, dsnap, ad, sd, 
                               sawLive, ops >>

ApRel(self) == /\ pc[self] = "ApRel"
               /\ /\ count' = [count EXCEPT !["C"] = count["C"] - 1]
                  /\ owner' = [owner EXCEPT !["C"] = IF count["C"] = 1 THEN NoOne ELSE owner["C"]]
               /\ pc' = [pc EXCEPT ![self] = "ApDrain"]
               /\ UNCHANGED << cur, pubVer, pubVal, writesLeft, drainer, dirty, 
                               last, pend, sharedPend, owe, stitchIds, live, 
                               board, stack, cd, v, pd, dd, dsnap, kind, d, i, 
                               wid, snap, ad, sd, sawLive, ops >>

ApDrain(self) == /\ pc[self] = "ApDrain"
                 /\ IF ~Holds(self)
                       THEN /\ /\ dd' = [dd EXCEPT ![self] = ad[self]]
                               /\ stack' = [stack EXCEPT ![self] = << [ procedure |->  "Drain",
                                                                        pc        |->  "ApComplete",
                                                                        dsnap     |->  dsnap[self],
                                                                        dd        |->  dd[self] ] >>
                                                                    \o stack[self]]
                            /\ dsnap' = [dsnap EXCEPT ![self] = [ver |-> 0, val |-> {}]]
                            /\ pc' = [pc EXCEPT ![self] = "DrTake"]
                       ELSE /\ pc' = [pc EXCEPT ![self] = "ApComplete"]
                            /\ UNCHANGED << stack, dd, dsnap >>
                 /\ UNCHANGED << owner, count, cur, pubVer, pubVal, writesLeft, 
                                 drainer, dirty, last, pend, sharedPend, owe, 
                                 stitchIds, live, board, cd, v, pd, kind, d, i, 
                                 wid, snap, ad, sd, sawLive, ops >>

ApComplete(self) == /\ pc[self] = "ApComplete"
                    /\ \/ /\ TRUE
                          /\ pc' = [pc EXCEPT ![self] = "ApRet"]
                          /\ UNCHANGED <<stack, cd>>
                       \/ /\ ad[self] < MaxDepth
                          /\ /\ cd' = [cd EXCEPT ![self] = ad[self] + 1]
                             /\ stack' = [stack EXCEPT ![self] = << [ procedure |->  "Collector",
                                                                      pc        |->  "ApRet",
                                                                      cd        |->  cd[self] ] >>
                                                                  \o stack[self]]
                          /\ pc' = [pc EXCEPT ![self] = "ColStep"]
                    /\ UNCHANGED << owner, count, cur, pubVer, pubVal, 
                                    writesLeft, drainer, dirty, last, pend, 
                                    sharedPend, owe, stitchIds, live, board, v, 
                                    pd, dd, dsnap, kind, d, i, wid, snap, ad, 
                                    sd, sawLive, ops >>

ApRet(self) == /\ pc[self] = "ApRet"
               /\ pc' = [pc EXCEPT ![self] = Head(stack[self]).pc]
               /\ ad' = [ad EXCEPT ![self] = Head(stack[self]).ad]
               /\ stack' = [stack EXCEPT ![self] = Tail(stack[self])]
               /\ UNCHANGED << owner, count, cur, pubVer, pubVal, writesLeft, 
                               drainer, dirty, last, pend, sharedPend, owe, 
                               stitchIds, live, board, cd, v, pd, dd, dsnap, 
                               kind, d, i, wid, snap, sd, sawLive, ops >>

Apply(self) == ApAcq(self) \/ ApOne(self) \/ ApTwo(self) \/ ApRel(self)
                  \/ ApDrain(self) \/ ApComplete(self) \/ ApRet(self)

MiAcq(self) == /\ pc[self] = "MiAcq"
               /\ owner["S"] \in {NoOne, self}
               /\ /\ count' = [count EXCEPT !["S"] = count["S"] + 1]
                  /\ owner' = [owner EXCEPT !["S"] = self]
               /\ pc' = [pc EXCEPT ![self] = "MiRel"]
               /\ UNCHANGED << cur, pubVer, pubVal, writesLeft, drainer, dirty, 
                               last, pend, sharedPend, owe, stitchIds, live, 
                               board, stack, cd, v, pd, dd, dsnap, kind, d, i, 
                               wid, snap, ad, sd, sawLive, ops >>

MiRel(self) == /\ pc[self] = "MiRel"
               /\ /\ count' = [count EXCEPT !["S"] = count["S"] - 1]
                  /\ owner' = [owner EXCEPT !["S"] = IF count["S"] = 1 THEN NoOne ELSE owner["S"]]
               /\ pc' = [pc EXCEPT ![self] = "MiRet"]
               /\ UNCHANGED << cur, pubVer, pubVal, writesLeft, drainer, dirty, 
                               last, pend, sharedPend, owe, stitchIds, live, 
                               board, stack, cd, v, pd, dd, dsnap, kind, d, i, 
                               wid, snap, ad, sd, sawLive, ops >>

MiRet(self) == /\ pc[self] = "MiRet"
               /\ pc' = [pc EXCEPT ![self] = Head(stack[self]).pc]
               /\ stack' = [stack EXCEPT ![self] = Tail(stack[self])]
               /\ UNCHANGED << owner, count, cur, pubVer, pubVal, writesLeft, 
                               drainer, dirty, last, pend, sharedPend, owe, 
                               stitchIds, live, board, cd, v, pd, dd, dsnap, 
                               kind, d, i, wid, snap, ad, sd, sawLive, ops >>

Mirror(self) == MiAcq(self) \/ MiRel(self) \/ MiRet(self)

StAcq(self) == /\ pc[self] = "StAcq"
               /\ owner["S"] \in {NoOne, self}
               /\ /\ count' = [count EXCEPT !["S"] = count["S"] + 1]
                  /\ owner' = [owner EXCEPT !["S"] = self]
               /\ sawLive' = [sawLive EXCEPT ![self] = live]
               /\ pc' = [pc EXCEPT ![self] = "StEarly"]
               /\ UNCHANGED << cur, pubVer, pubVal, writesLeft, drainer, dirty, 
                               last, pend, sharedPend, owe, stitchIds, live, 
                               board, stack, cd, v, pd, dd, dsnap, kind, d, i, 
                               wid, snap, ad, sd, ops >>

StEarly(self) == /\ pc[self] = "StEarly"
                 /\ IF Consumer = "outside"
                       THEN /\ /\ count' = [count EXCEPT !["S"] = count["S"] - 1]
                               /\ owner' = [owner EXCEPT !["S"] = IF count["S"] = 1 THEN NoOne ELSE owner["S"]]
                       ELSE /\ TRUE
                            /\ UNCHANGED << owner, count >>
                 /\ pc' = [pc EXCEPT ![self] = "StWrite"]
                 /\ UNCHANGED << cur, pubVer, pubVal, writesLeft, drainer, 
                                 dirty, last, pend, sharedPend, owe, stitchIds, 
                                 live, board, stack, cd, v, pd, dd, dsnap, 
                                 kind, d, i, wid, snap, ad, sd, sawLive, ops >>

StWrite(self) == /\ pc[self] = "StWrite"
                 /\ IF sawLive[self]
                       THEN /\ /\ d' = [d EXCEPT ![self] = sd[self]]
                               /\ kind' = [kind EXCEPT ![self] = "stitch"]
                               /\ stack' = [stack EXCEPT ![self] = << [ procedure |->  "Write",
                                                                        pc        |->  "StRel",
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
                       ELSE /\ pc' = [pc EXCEPT ![self] = "StRel"]
                            /\ UNCHANGED << stack, kind, d, i, wid, snap >>
                 /\ UNCHANGED << owner, count, cur, pubVer, pubVal, writesLeft, 
                                 drainer, dirty, last, pend, sharedPend, owe, 
                                 stitchIds, live, board, cd, v, pd, dd, dsnap, 
                                 ad, sd, sawLive, ops >>

StRel(self) == /\ pc[self] = "StRel"
               /\ IF Consumer # "outside"
                     THEN /\ /\ count' = [count EXCEPT !["S"] = count["S"] - 1]
                             /\ owner' = [owner EXCEPT !["S"] = IF count["S"] = 1 THEN NoOne ELSE owner["S"]]
                     ELSE /\ TRUE
                          /\ UNCHANGED << owner, count >>
               /\ pc' = [pc EXCEPT ![self] = "StDrain"]
               /\ UNCHANGED << cur, pubVer, pubVal, writesLeft, drainer, dirty, 
                               last, pend, sharedPend, owe, stitchIds, live, 
                               board, stack, cd, v, pd, dd, dsnap, kind, d, i, 
                               wid, snap, ad, sd, sawLive, ops >>

StDrain(self) == /\ pc[self] = "StDrain"
                 /\ IF Variant \in ReleasedVariants /\ ~Holds(self)
                       THEN /\ /\ dd' = [dd EXCEPT ![self] = sd[self]]
                               /\ stack' = [stack EXCEPT ![self] = << [ procedure |->  "Drain",
                                                                        pc        |->  "StRet",
                                                                        dsnap     |->  dsnap[self],
                                                                        dd        |->  dd[self] ] >>
                                                                    \o stack[self]]
                            /\ dsnap' = [dsnap EXCEPT ![self] = [ver |-> 0, val |-> {}]]
                            /\ pc' = [pc EXCEPT ![self] = "DrTake"]
                       ELSE /\ pc' = [pc EXCEPT ![self] = "StRet"]
                            /\ UNCHANGED << stack, dd, dsnap >>
                 /\ UNCHANGED << owner, count, cur, pubVer, pubVal, writesLeft, 
                                 drainer, dirty, last, pend, sharedPend, owe, 
                                 stitchIds, live, board, cd, v, pd, kind, d, i, 
                                 wid, snap, ad, sd, sawLive, ops >>

StRet(self) == /\ pc[self] = "StRet"
               /\ pc' = [pc EXCEPT ![self] = Head(stack[self]).pc]
               /\ sawLive' = [sawLive EXCEPT ![self] = Head(stack[self]).sawLive]
               /\ sd' = [sd EXCEPT ![self] = Head(stack[self]).sd]
               /\ stack' = [stack EXCEPT ![self] = Tail(stack[self])]
               /\ UNCHANGED << owner, count, cur, pubVer, pubVal, writesLeft, 
                               drainer, dirty, last, pend, sharedPend, owe, 
                               stitchIds, live, board, cd, v, pd, dd, dsnap, 
                               kind, d, i, wid, snap, ad, ops >>

Stitch(self) == StAcq(self) \/ StEarly(self) \/ StWrite(self)
                   \/ StRel(self) \/ StDrain(self) \/ StRet(self)

DcAcq(self) == /\ pc[self] = "DcAcq"
               /\ owner["S"] \in {NoOne, self}
               /\ /\ count' = [count EXCEPT !["S"] = count["S"] + 1]
                  /\ owner' = [owner EXCEPT !["S"] = self]
               /\ pc' = [pc EXCEPT ![self] = "DcCopy"]
               /\ UNCHANGED << cur, pubVer, pubVal, writesLeft, drainer, dirty, 
                               last, pend, sharedPend, owe, stitchIds, live, 
                               board, stack, cd, v, pd, dd, dsnap, kind, d, i, 
                               wid, snap, ad, sd, sawLive, ops >>

DcCopy(self) == /\ pc[self] = "DcCopy"
                /\ IF live
                      THEN /\ board' = (IF Consumer = "under" THEN cur.val ELSE pubVal)
                           /\ live' = FALSE
                      ELSE /\ TRUE
                           /\ UNCHANGED << live, board >>
                /\ pc' = [pc EXCEPT ![self] = "DcRel"]
                /\ UNCHANGED << owner, count, cur, pubVer, pubVal, writesLeft, 
                                drainer, dirty, last, pend, sharedPend, owe, 
                                stitchIds, stack, cd, v, pd, dd, dsnap, kind, 
                                d, i, wid, snap, ad, sd, sawLive, ops >>

DcRel(self) == /\ pc[self] = "DcRel"
               /\ /\ count' = [count EXCEPT !["S"] = count["S"] - 1]
                  /\ owner' = [owner EXCEPT !["S"] = IF count["S"] = 1 THEN NoOne ELSE owner["S"]]
               /\ pc' = [pc EXCEPT ![self] = "DcRet"]
               /\ UNCHANGED << cur, pubVer, pubVal, writesLeft, drainer, dirty, 
                               last, pend, sharedPend, owe, stitchIds, live, 
                               board, stack, cd, v, pd, dd, dsnap, kind, d, i, 
                               wid, snap, ad, sd, sawLive, ops >>

DcRet(self) == /\ pc[self] = "DcRet"
               /\ pc' = [pc EXCEPT ![self] = Head(stack[self]).pc]
               /\ stack' = [stack EXCEPT ![self] = Tail(stack[self])]
               /\ UNCHANGED << owner, count, cur, pubVer, pubVal, writesLeft, 
                               drainer, dirty, last, pend, sharedPend, owe, 
                               stitchIds, live, board, cd, v, pd, dd, dsnap, 
                               kind, d, i, wid, snap, ad, sd, sawLive, ops >>

Disconnect(self) == DcAcq(self) \/ DcCopy(self) \/ DcRel(self)
                       \/ DcRet(self)

TLoop(self) == /\ pc[self] = "TLoop"
               /\ IF ops[self] > 0
                     THEN /\ ops' = [ops EXCEPT ![self] = ops[self] - 1]
                          /\ \/ /\ Consumer = "none" /\ writesLeft > 0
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
                                /\ UNCHANGED <<ad, sd, sawLive>>
                             \/ /\ writesLeft > 0 /\ live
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
                                /\ UNCHANGED <<ad, sd, sawLive>>
                             \/ /\ Consumer = "none" /\ writesLeft > 0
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
                                /\ UNCHANGED <<ad, sd, sawLive>>
                             \/ /\ Consumer = "none"
                                /\ stack' = [stack EXCEPT ![self] = << [ procedure |->  "Reserve",
                                                                         pc        |->  "TLoop" ] >>
                                                                     \o stack[self]]
                                /\ pc' = [pc EXCEPT ![self] = "RsAcq"]
                                /\ UNCHANGED <<writesLeft, kind, d, i, wid, snap, ad, sd, sawLive>>
                             \/ /\ Consumer = "none" /\ Variant \in ReleasedVariants /\ writesLeft > 0
                                /\ writesLeft' = writesLeft - 1
                                /\ /\ ad' = [ad EXCEPT ![self] = 0]
                                   /\ stack' = [stack EXCEPT ![self] = << [ procedure |->  "Apply",
                                                                            pc        |->  "TLoop",
                                                                            ad        |->  ad[self] ] >>
                                                                        \o stack[self]]
                                /\ pc' = [pc EXCEPT ![self] = "ApAcq"]
                                /\ UNCHANGED <<kind, d, i, wid, snap, sd, sawLive>>
                             \/ /\ Consumer # "none" /\ writesLeft > 0
                                /\ writesLeft' = writesLeft - 1
                                /\ /\ sd' = [sd EXCEPT ![self] = 0]
                                   /\ stack' = [stack EXCEPT ![self] = << [ procedure |->  "Stitch",
                                                                            pc        |->  "TLoop",
                                                                            sawLive   |->  sawLive[self],
                                                                            sd        |->  sd[self] ] >>
                                                                        \o stack[self]]
                                /\ sawLive' = [sawLive EXCEPT ![self] = FALSE]
                                /\ pc' = [pc EXCEPT ![self] = "StAcq"]
                                /\ UNCHANGED <<kind, d, i, wid, snap, ad>>
                             \/ /\ Consumer # "none" /\ live
                                /\ stack' = [stack EXCEPT ![self] = << [ procedure |->  "Disconnect",
                                                                         pc        |->  "TLoop" ] >>
                                                                     \o stack[self]]
                                /\ pc' = [pc EXCEPT ![self] = "DcAcq"]
                                /\ UNCHANGED <<writesLeft, kind, d, i, wid, snap, ad, sd, sawLive>>
                             \/ /\ Consumer # "none"
                                /\ stack' = [stack EXCEPT ![self] = << [ procedure |->  "Mirror",
                                                                         pc        |->  "TLoop" ] >>
                                                                     \o stack[self]]
                                /\ pc' = [pc EXCEPT ![self] = "MiAcq"]
                                /\ UNCHANGED <<writesLeft, kind, d, i, wid, snap, ad, sd, sawLive>>
                     ELSE /\ pc' = [pc EXCEPT ![self] = "Done"]
                          /\ UNCHANGED << writesLeft, stack, kind, d, i, wid, 
                                          snap, ad, sd, sawLive, ops >>
               /\ UNCHANGED << owner, count, cur, pubVer, pubVal, drainer, 
                               dirty, last, pend, sharedPend, owe, stitchIds, 
                               live, board, cd, v, pd, dd, dsnap >>

Thread(self) == TLoop(self)

(* Allow infinite stuttering to prevent deadlock on termination. *)
Terminating == /\ \A self \in ProcSet: pc[self] = "Done"
               /\ UNCHANGED vars

Next == (\E self \in ProcSet:  \/ Reserve(self) \/ Collector(self)
                               \/ Pub(self) \/ Drain(self) \/ Write(self)
                               \/ Apply(self) \/ Mirror(self)
                               \/ Stitch(self) \/ Disconnect(self))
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
\* A write made under a hold of its caller's is owed by the caller's return,
\* not its own: `owe` holds those, and a thread still holding a lock is not
\* back with its caller yet.
OwnWriteOnReturn ==
    \A t \in Threads :
        /\ (pc[t] = "WRet" /\ ~Holds(t)) => (wid[t] = 0 \/ wid[t] \in pubVal)
        /\ (pc[t] \in {"ApRet", "StRet"} /\ ~Holds(t)) => owe[t] \subseteq pubVal

\* A consumer's stitch is on its board once it has gone offline and every
\* call is done.
NoLostStitch ==
    ((\A t \in Threads : pc[t] = "Done") /\ ~live) => stitchIds \subseteq board

\* With no call in flight anywhere, the published view is the state.
AtRest ==
    (\A t \in Threads : stack[t] = <<>>)
        => /\ pubVal = cur.val
           /\ (Variant \in SnapVersioned => pubVer = last.ver)
           /\ (Variant \notin JoinVariants \union SnapVersioned => pubVer = cur.ver)

\* Sanity: nothing is published that was never written.
PubWithinCur == pubVal \subseteq cur.val

\* The published view is a state the replicator was in. `cur` only ever
\* holds 1..n, so a state is a prefix.
PubIsAState ==
    /\ pubVal = 1..Cardinality(pubVal)
    /\ (Variant \notin JoinVariants \union SnapVersioned => pubVer = Cardinality(pubVal))
    \* Deferred, released: the published version names the snapshot that holds the value.
    /\ (Variant \in SnapVersioned => (pubVer = last.ver => pubVal = last.val))

(***************************************************************************)
(* Witnesses. Each is the negation of a state the properties above must    *)
(* be checked through, so TLC must report each one VIOLATED: a witness     *)
(* that holds means the scope never reached that state, and the passes     *)
(* above are vacuous there.                                                *)
(***************************************************************************)

\* Where a thread stands between its release and its publish.
RaceLabels == {"WPubOut", "WDrainPub", "DrPub"}

\* A write made by a collector at the deepest level reaches its return.
WitnessNestedWriteReturns == ~\E t \in Threads : pc[t] = "WRet" /\ d[t] = MaxDepth

\* Two threads stand between their release and their publish at once.
WitnessTwoPublishersRace ==
    ~\E t, u \in Threads : t # u /\ pc[t] \in RaceLabels /\ pc[u] \in RaceLabels

\* A write that changed nothing returns: deferred variants only (it holds
\* vacuously, and so passes, everywhere else).
WitnessNoOpWriteReturns == ~\E t \in Threads : pc[t] = "WRet" /\ wid[t] = 0

\* A control write's caller is resumed and runs a collector: deferred
\* variants only.
WitnessControlCallerResumes ==
    ~\E t \in Threads : pc[t] = "ColStep" /\ Head(stack[t]).pc \in {"WRelC", "WRDone", "ApRet"}

\* A thread publishes what a write made under an outer hold left it: an
\* apply's or a stitch's drain. Released variants only.
WitnessNestedHoldDrains ==
    ~\E t \in Threads : pc[t] = "DrPub" /\ Head(stack[t]).pc \in {"ApComplete", "StRet"}

\* An apply made two node writes under one control hold. Released variants only.
WitnessTwoWriteApply ==
    ~\E t \in Threads : pc[t] = "ApRel" /\ Cardinality(owe[t]) >= 2

\* A stitch is still in flight when the consumer has gone offline. Consumer
\* scenarios only.
WitnessStitchRacesDisconnect ==
    ~(~live /\ \E t \in Threads : pc[t] \in {"StEarly", "StWrite", "StRel", "StDrain", "DrPub"})

\* Every write is spent and every thread is done.
WitnessRestAfterAllWrites ==
    ~((\A t \in Threads : pc[t] = "Done") /\ cur.ver = MaxWrites)

\* The published view never falls: <= in the lattice, and by version.
NeverFalls ==
    [][pubVal \subseteq pubVal' /\ pubVer <= pubVer']_<<pubVal, pubVer>>

=============================================================================
