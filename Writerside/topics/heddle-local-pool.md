# Waiting your turn in a coroutine program

Your build service is a Kotlin program, and each build is a coroutine. What
you want to write is one line: "run this build in web's lane, when it is
web's turn". The line should wait as long as it must, and then run.

`FairSharePool`, in `:kuilt-heddle-coroutines`, is that line. It holds the
engine and the number of agents, and a caller that asks for a slot waits
until fair share says it is its lane's turn. It also owns the one detail that
is easy to get wrong: a caller that gives up at the moment its turn comes.
Get that wrong and the slot is lost for good, and the farm runs one agent
short with nobody noticing. The pool hands that slot back.

> **Beta.** This module is built and heavily tested, and its API can still change.

This page assumes the engine from [Fair share in one program](heddle-local.md),
and uses the same farm: web at weight 3, mobile at 1, and builds of about
three minutes. Every code block is quoted from a compiled sample.

## Run a block in a slot

Hand the engine to a pool, with a slot count, a clock, and how long one unit
of cost is. Then run each build inside `withSlot`:

<!-- verbatim from kuilt-heddle-coroutines/src/commonSamples/kotlin/us/tractat/kuilt/heddle/FairSharePoolSamples.kt#sampleWithSlot -->

```kotlin
val pool = FairSharePool(heddle, slots = 1, TimeSource.Monotonic, costUnit = 1.minutes)

val built = mutableListOf<String>()
coroutineScope {
    // One agent: whichever lane's turn comes second waits for the first build to finish.
    launch { built += pool.withSlot(web) { "web build" } }
    launch { built += pool.withSlot(mobile) { "mobile build" } }
}
check(built.sorted() == listOf("mobile build", "web build"))

// A name the farm does not declare is refused before anything runs.
val refused = try {
    pool.withSlot(GroupId("nightly")) { "never runs" }
} catch (e: SlotRefusedException) {
    "refused: ${e.reason}"
}
check(refused.startsWith("refused"))
```

`withSlot` waits for the lane's turn, runs the block, and charges the lane
the time the block held the slot, measured on the pool's clock in units of
`costUnit`. A build that fails, or is cancelled partway, is charged the time
it held the slot all the same, so a lane whose work fails fast does not get
the farm for free. The clock starts when the block starts, so the moment
between a grant and its caller resuming is never charged.

A lane no lease can end at is refused at once with the engine's own reason,
the `WaitExplanation` from [Explaining a wait](heddle-local-explain.md),
rather than left waiting.

## When the work does not fit in one block

`acquire` is the same wait on its own. It answers `Granted` with a lease, or
`Refused` with a reason. The caller settles the lease with `complete` at what
the work really cost, or `cancel` for work that never ran:

<!-- verbatim from kuilt-heddle-coroutines/src/commonSamples/kotlin/us/tractat/kuilt/heddle/FairSharePoolSamples.kt#sampleAcquireSlot -->

```kotlin
// Waits until fair share grants web a slot: at once, on an idle farm.
val build = pool.acquire(web)
check(build is SlotOutcome.Granted)
// The build took five minutes against the default estimate of three: two are overrun.
check(pool.complete(build.lease.id, actualCost = 5L) == LeaseOutcome.Done(charged = 5L, overrun = 2L, unrecorded = 0L))

// A name the farm does not declare is refused, never left waiting.
check(pool.acquire(GroupId("nightly")) is SlotOutcome.Refused)

val next = pool.acquire(mobile)
check(next is SlotOutcome.Granted)
pool.cancel(next.lease.id)
```

Both `withSlot` and `acquire` take a `reservation`, your estimate of the
work. Every pick is made at the engine's default estimate, so your estimate
does not change who wins this turn. The lease is then sized to it at the
grant. A smaller one is handed back at once with the engine's `shrink`,
which leaves the books as if the lease had been opened at that size. A larger
one is extended, and if the engine cannot extend it, the rest arrives as an
overrun at `complete`.

## Everything else goes through the pool

The pool owns the engine now. Reach it only through `withEngine`, for a
reload, a snapshot, an `explain` or a search for orphans. The block also gets
a `PoolView`, a copy of the pool's queues as the block starts:

<!-- verbatim from kuilt-heddle-coroutines/src/commonSamples/kotlin/us/tractat/kuilt/heddle/FairSharePoolSamples.kt#sampleReloadWhileWaiting -->

```kotlin
// Everything that touches the engine goes through the pool, which hands over a view of its
// queues too: why web waits, as the pool's next pick sees it.
val why = pool.withEngine { engine, view -> engine.explain(web, view.waiting, view.waiting) }
check(why == WaitExplanation.AtCeiling(web, limit = 1L))

// A reload, a snapshot, a search for orphans: the same way in.
val uncapped = Topology("farm", listOf(Topology.Lane("web", Weight.of(3)), Topology.Lane("mobile")))
val reload = pool.withEngine { engine, _ -> engine.apply(uncapped, generation = 1L) }
check(reload.refusals.isEmpty())
```

Pass `view.waiting` wherever the engine asks for a waiting set, since a
guessed one skews later picks. When the block ends, the pool frees the slot
of any lease the block closed, refuses the waiters of a lane a reload
removed, and grants whoever the change let through. Here web was at its
ceiling of one, the reload lifted it, and web's waiting build was granted.
`resize` changes the slot count; lowering it closes nothing, and only holds
back the next grant.

A status page that wants only the queues needs no engine at all:

<!-- verbatim from kuilt-heddle-coroutines/src/commonSamples/kotlin/us/tractat/kuilt/heddle/FairSharePoolSamples.kt#samplePreviewThePool -->

```kotlin
// A gauge needs no engine: each lane's queued estimates, head first, and the slots in use.
val view = pool.view()
check(view.queues == mapOf(web to listOf(3L, 12L, 3L), mobile to listOf(3L, 3L)))
check(view.open == 2 && view.slots == 2)

// Who goes next is a question for the engine, about the pool's own queues: ask it inside
// withEngine, so the view and the answer are of the same moment.
val next = pool.withEngine { engine, queued -> engine.previewPicks(queued.queues, queued.waiting) }
check(next == listOf(web, mobile, web, mobile, web))
```

`previewPicks` over the pool's own queues plays each pick at the default
estimate and then sizes it to the winner's next job, exactly as the pool
will. [Showing who goes next](heddle-local-preview.md) covers previews.

## After a restart

The pool has a clock as well as an engine. Persist `now()` beside the
engine's snapshot, and pass it back as `clockStart` after a restart, so the
leases the old program left open read the time they really ran:

<!-- verbatim from kuilt-heddle-coroutines/src/commonSamples/kotlin/us/tractat/kuilt/heddle/FairSharePoolSamples.kt#sampleRestartAPool -->

```kotlin
// After the crash: restore under a raised epoch, your persisted boot counter, and start the
// pool's clock where it stopped. Both leases are adopted: every slot is taken.
val restored = LocalHeddle.restore(snapshot, policy, epoch = snapshot.epoch + 1)
val pool = FairSharePool(restored, slots = 2, clock, costUnit = 1.minutes, clockStart = stoppedAt)

coroutineScope {
    val next = async(start = CoroutineStart.UNDISPATCHED) { pool.acquire(web) }
    check(!next.isCompleted) // both slots are held by builds that died with the old program

    // None of the old builds is running, so name none as live, and settle each orphan at the
    // default: the two minutes it ran. With the default clockStart of 0, now() would read 0,
    // and every default settlement would read 0 too.
    val found = pool.withEngine { engine, _ -> engine.reconcileLeases(live = emptySet(), now = pool.now()) }
    check(found.orphaned.map { it.defaultSettlement } == listOf(2L, 2L))
    found.orphaned.forEach { pool.complete(it.lease.id, it.defaultSettlement) }

    val granted = next.await()
    check(granted is SlotOutcome.Granted)
    pool.complete(granted.lease.id, actualCost = 3L)
}
```

The engine's open leases are adopted, and count against the slots. A caller
that held one died with the old program, so nothing will ever settle it, and
a pool whose slots were all busy at the crash grants nothing until you do.
Settle the orphans once the new pool is built, as above.
[After a crash](heddle-local.md#after-a-crash) explains orphans and their
default settlement.

## What the pool promises

- **No lost slot on cancel.** A waiter cancelled while queued leaves its
  queue. One cancelled after its grant was made but before it resumed hands
  the lease back to the engine, charged nothing.
- **First come, first served within a lane.** Each lane keeps its waiters in
  order. Across lanes, fair share decides.
- **One lock.** The pool's lock guards the engine, the queues and the open
  leases. Waiters are resumed only after it is released.
- **Failures reach the waiters.** If handing out slots fails, the waiters get
  the failure, and the call that set the hand-out going returns as usual.
  With nobody left to tell, the pool logs it once at error, since it means the
  engine has a bug.

The [module reference](https://tractat-us.github.io/kuilt/api/kuilt-heddle-coroutines/index.html)
has the rest. The pool waits on the single-process engine only; the networked
node in `:kuilt-heddle` has its own way to wait.
