package us.tractat.kuilt.heddle

/**
 * A status page that shows why every queued user is waiting: take one wait line and look each row
 * up, rather than asking the engine once per row. Each row reads exactly what a single `explain`
 * would say, and asking moves nothing.
 */
@Suppress("unused")
internal fun sampleWaitLine() {
    val tree = draft("pool") {
        group("users") { template() }
        lane("nightly")
    }
    val (heddle, booted) = LocalHeddle.fromTopology(tree, LocalPolicy(defaultReservation = 1L), epoch = 0L)
    check(booted.refusals.isEmpty())
    heddle.reconcileCapacity(totalSlots = 2L)
    val users = listOf("ana", "ben", "cy").map { name ->
        check(heddle.attach(listOf("users"), name, generation = 1L).refusals.isEmpty())
        tree.attachedChildId(listOf("users"), name)
    }
    val nightly = tree.groupId("nightly")

    // Everyone is queued, but this slot cannot run the nightly build.
    val queued = users.toSet() + nightly
    val runnable = users.toSet()
    val line = heddle.waitLine(waiting = queued, eligible = runnable)
    val table = queued.associateWith { line.explain(it) }

    check(table.getValue(nightly) == WaitExplanation.NotEligible)
    // One user goes next; the others are behind at the users group, which the pick goes into.
    val next = users.single { table.getValue(it) == WaitExplanation.WouldBePickedNext }
    check(users.filter { it != next }.all { (table.getValue(it) as WaitExplanation.BehindAtLevel).parent == tree.groupId("users") })
    // Each row is the answer a single explain gives.
    check(queued.all { table.getValue(it) == heddle.explain(it, queued, runnable) })
    check((heddle.acquire(queued, runnable, startedAt = 0L) as AcquireOutcome.Acquired).lease.leaf == next)
}
