@file:OptIn(ExperimentalAtomicApi::class)

package us.tractat.kuilt.heddle

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.quilter.MonotonicMillis
import us.tractat.kuilt.test.assertAll
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** How a stress caller bounds its wait. */
internal enum class WaitShape {
    /** The timed [HeddleNode.awaitReserve]. */
    TIMED,

    /** The untimed form inside `withTimeoutOrNull`, through [sampleAwaitReserveWithin]'s hand-back. */
    SAFE_WRAPPER,

    /** The untimed form inside a bare `withTimeoutOrNull`: the shape that drops a reservation. */
    NAIVE_WRAPPER,
}

/**
 * What one stress run did, and what it left behind.
 *
 * [made] is every reservation the node took in the run, read off the next id it hands out, and
 * [reserved] every one that reached a caller, so `made - reserved` is how many the wait took and
 * the caller never got: the sample's hand-backs, or the naive shape's leaks.
 */
internal class StressTally(
    val shape: WaitShape,
    val callers: Int,
    val finished: Int,
    val reserved: Int,
    val reservedAfterWaiting: Int,
    val timedOutAfterWaiting: Int,
    val cancelledFromOutside: Int,
    val made: Long,
    val earmarked: Long,
    val waiting: Int,
    val phases: CallerPhases.Report,
) {
    val handedBack: Long get() = made - reserved

    override fun toString(): String =
        "$shape callers=$callers finished=$finished reserved=$reserved reservedAfterWaiting=$reservedAfterWaiting " +
            "timedOutAfterWaiting=$timedOutAfterWaiting cancelledFromOutside=$cancelledFromOutside made=$made " +
            "handedBack=$handedBack earmarked=$earmarked waiting=$waiting $phases"
}

/**
 * [callers] callers at one leaf of a node on [pool], each waiting up to a random 0–3 ms for 1–10
 * units of [FUNDED] (10 for [WaitShape.SAFE_WRAPPER], which runs the sample itself), through
 * [shape]. A third are also cancelled from outside after a random few microseconds. A caller that
 * reserved holds it for a few yields, then completes at no cost or cancels. Once every caller has
 * finished, the tally reads what the node still has earmarked and waiting, which must both be zero:
 * every reservation that reached a caller has been settled, so anything left was dropped.
 *
 * The leaf holds three of the sample's requests, so a queue forms and turns over: most callers wait,
 * the patient ones are served from the queue, and the rest time out there. Every settle charges
 * nothing, so the holdings last the run.
 *
 * Real threads and real time, deliberately: the window this measures, a timeout that fires after a
 * wait returned and before its block did, needs a timeout firing on one thread while the waiter runs
 * on another, which no single-threaded dispatcher can produce.
 */
internal suspend fun awaitReserveStress(pool: CoroutineDispatcher, shape: WaitShape, callers: Int, seed: Int): StressTally {
    val nodeJob = SupervisorJob()
    val scope = CoroutineScope(nodeJob + pool)
    try {
        val root = GroupId("root")
        val leaf = GroupId("g1")
        val edge = AttachmentId("e1")
        // A second leaf no caller uses, so the count of reservations made can be read off it even
        // when a leak has left the callers' leaf fully earmarked.
        val probeLeaf = GroupId("probe")
        val probeEdge = AttachmentId("e-probe")
        val seam = InMemoryLoom().host(Pattern("await-reserve-stress-$seed"))
        val self = ReplicaId(seam.selfId.value)
        val ledger = buildInitialLedger(root, mapOf(self to 1_000_000L), listOf(AttachmentRecord(edge, root, leaf, Weight.ONE), AttachmentRecord(probeEdge, root, probeLeaf, Weight.ONE)))
        val config = HeddleConfig(
            policy = PolicyConfig(quantum = 10L),
            maxHoldingsPerPeer = 10_000_000L,
            demandTtl = 30.seconds,
            random = Random(seed),
        )
        val node = HeddleNode(scope, seam, self, ledger, { Instant.fromEpochMilliseconds(0L) }, MonotonicMillis { 0L }, config, epoch = 1L)
        node.advertise(edge, Demand(targetOutstanding = FUNDED, maximumUsefulGrant = FUNDED))
        node.advertise(probeEdge, Demand(targetOutstanding = 1L, maximumUsefulGrant = 1L))
        node.schedule(root)
        check(node.ledger.value.holdings(leaf, self) == FUNDED) { "the rig: the leaf was not funded" }
        check(node.ledger.value.holdings(probeLeaf, self) >= 1L) { "the rig: the probe leaf was not funded" }

        val finished = AtomicInt(0)
        val reserved = AtomicInt(0)
        val reservedAfterWaiting = AtomicInt(0)
        val timedOutAfterWaiting = AtomicInt(0)
        val cancelledFromOutside = AtomicInt(0)
        val phases = CallerPhases(callers)
        val jobs = (0 until callers).map { i ->
            val r = Random(seed * 1_000_003 + i)
            // The sample asks for a fixed 10; the other shapes draw their own size.
            val cost = if (shape == WaitShape.SAFE_WRAPPER) SAMPLE_COST else r.nextLong(1, 11)
            val patience = r.nextLong(0, 4).milliseconds
            // Arrivals spread over 20 ms, so the queue turns over and many callers reach the head.
            val arrival = r.nextLong(0, 20_000).microseconds
            val outsideCancel = arrival + r.nextLong(0, 1_500).microseconds
            val holdFor = r.nextInt(0, 4)
            val settle = r.nextBoolean()
            val caller = scope.launch {
                phases.enter(i, CallerPhases.Phase.ARRIVING)
                var held: ReservationId? = null
                try {
                    delay(arrival)
                    phases.enter(i, CallerPhases.Phase.WAITING)
                    val wait = observingSuspension { node.acquire(shape, leaf, cost, patience) }
                    held = wait.value
                    if (held == null) {
                        if (wait.suspended) timedOutAfterWaiting.incrementAndFetch()
                    } else {
                        phases.enter(i, CallerPhases.Phase.HOLDING)
                        reserved.incrementAndFetch()
                        if (wait.suspended) reservedAfterWaiting.incrementAndFetch()
                        repeat(holdFor) { yield() }
                        if (settle) node.complete(held, actualCost = 0L) else node.cancel(held)
                    }
                } finally {
                    // Settling twice is a no-op, so this covers a caller cancelled between reserving and settling.
                    held?.let(node::cancel)
                    finished.incrementAndFetch()
                    phases.enter(i, CallerPhases.Phase.FINISHED)
                }
            }
            phases.track(i, caller)
            if (i % 3 == 0) {
                scope.launch {
                    delay(outsideCancel)
                    if (caller.isActive) cancelledFromOutside.incrementAndFetch()
                    caller.cancelAndJoin()
                }
            } else {
                caller
            }
        }
        jobs.joinAll()
        val earmarked = node.earmarked(leaf)
        val waiting = node.waitersForTest
        return StressTally(
            shape = shape,
            callers = callers,
            finished = finished.load(),
            reserved = reserved.load(),
            reservedAfterWaiting = reservedAfterWaiting.load(),
            timedOutAfterWaiting = timedOutAfterWaiting.load(),
            cancelledFromOutside = cancelledFromOutside.load(),
            made = node.reservationsMadeSoFar(probeLeaf),
            earmarked = earmarked,
            waiting = waiting,
            phases = phases.report { it % 3 == 0 },
        )
    } finally {
        // Joined, not just cancelled: the caller closes [pool] next, and on Kotlin/Native a dispatch
        // onto a closed pool from a node coroutine still unwinding is fatal.
        withContext(NonCancellable) { nodeJob.cancelAndJoin() }
    }
}

/**
 * How many reservations this node has made: ids are numbered from zero in the order they are made,
 * across every leaf, so a probe reservation's number at [probeLeaf] is the count before it. The
 * probe is cancelled at once.
 */
private fun HeddleNode.reservationsMadeSoFar(probeLeaf: GroupId): Long {
    val probe = (reserve(probeLeaf, 1L) as ReserveOutcome.Reserved).id
    cancel(probe)
    return probe.value.substringAfterLast('#').toLong()
}

/** What [sampleAwaitReserveWithin] asks for. */
private const val SAMPLE_COST = 10L

/** What the leaf holds: three of the sample's requests. Every settle charges nothing, so it lasts the run. */
private const val FUNDED = 30L

/** One caller's wait, in [shape]: the id it holds, or `null` when it holds nothing. */
private suspend fun HeddleNode.acquire(shape: WaitShape, leaf: GroupId, cost: Long, patience: Duration): ReservationId? =
    when (shape) {
        WaitShape.TIMED -> (awaitReserve(leaf, cost, patience) as? ReserveOutcome.Reserved)?.id
        WaitShape.SAFE_WRAPPER -> sampleAwaitReserveWithin(leaf, patience).also { check(cost == SAMPLE_COST) }
        WaitShape.NAIVE_WRAPPER -> withTimeoutOrNull(patience) { (awaitReserve(leaf, cost) as? ReserveOutcome.Reserved)?.id }
    }

/**
 * Every run left nothing earmarked or waiting, and every caller finished, except one cancelled from
 * outside before a thread ever ran it ([CallerPhases]). Every reservation the timed
 * form made reached its caller, since no suspension lies between its reservation and its caller.
 *
 * These are the safety half, and hold on every run. Whether a run opened the windows it exists for
 * depends on how the threads fell, so that half is [assertStressWindowsOpened], run only in the
 * gated `AwaitReserveTimeoutWindowsConcurrencyTest`. The window the sample's hand-back covers is
 * pinned deterministically, on one thread, by `HeddleNodeAwaitReserveTest`'s hand-back arms.
 */
internal fun assertStressLeftNothing(tallies: List<StressTally>) {
    val shape = tallies.map { it.shape }.distinct().single()
    assertAll(
        *tallies.flatMap { t ->
            listOf(
                { assertEquals(t.callers, t.finished + t.phases.notStarted, "every caller finished, or was cancelled before it started: $t") },
                { assertEquals(emptyList(), t.phases.notStartedWithoutAnOutsideCancel, "only a cancel kept a caller from starting: $t") },
                { assertEquals(emptyList(), t.phases.lost, "no caller that started was lost: $t") },
                { assertEquals(0L, t.earmarked, "nothing stays earmarked: $t") },
                { assertEquals(0, t.waiting, "nobody is left waiting: $t") },
                { if (shape == WaitShape.TIMED) assertEquals(0L, t.handedBack, "every reservation the timed form made reached its caller: $t") },
            )
        }.toTypedArray(),
    )
}

/**
 * The runs opened their windows between them: some callers were served from the queue, some timed
 * out in it and some were cancelled from outside, and for the sample at least one reservation was
 * handed back. Summed across [tallies], since one run can miss a window, and still a measurement of
 * thread timing rather than a property, so it is asserted only behind `-Pconcurrency.stress.tests`.
 *
 * The first assertion is the rig's own witness and the last is the subject (#3830). A grant after a
 * wait is what the hand-back acts on, so a red on the first says the rig never reached the window,
 * and a red on the last alone says it reached the window and nothing was handed back. Neither count
 * includes the other: a handed-back reservation never reached its caller, so it is not in
 * [StressTally.reservedAfterWaiting].
 */
internal fun assertStressWindowsOpened(tallies: List<StressTally>) {
    val shape = tallies.map { it.shape }.distinct().single()
    val servedAfterWaiting = tallies.sumOf { it.reservedAfterWaiting }
    assertAll(
        { assertTrue(servedAfterWaiting >= WINDOW_REACHED_FLOOR, windowNotReached(tallies, servedAfterWaiting)) },
        { assertTrue(tallies.sumOf { it.timedOutAfterWaiting } > 0, "some callers timed out after waiting: $tallies") },
        { assertTrue(tallies.sumOf { it.cancelledFromOutside } > 0, "some callers were cancelled mid-wait: $tallies") },
        {
            if (shape == WaitShape.SAFE_WRAPPER) {
                assertTrue(
                    tallies.sumOf { it.handedBack } > 0L,
                    "the hand-back ran: none in ${tallies.size} rounds, against $servedAfterWaiting callers served after waiting: $tallies",
                )
            }
        },
    )
}

/**
 * The naive shape's positive control saw a leak in one of [tallies]. That alone is the verdict; the
 * first assertion only says why a red is red (#3830). With no leak and no caller served after a
 * wait, the rig never reached the window a leak needs, and both assertions fail. With callers served
 * after a wait and still no leak, only the second fails. A leak passes both whatever the first count
 * is, since a leaked reservation never reached its caller and so is not in
 * [StressTally.reservedAfterWaiting].
 */
internal fun assertControlLeaked(tallies: List<StressTally>) {
    check(tallies.all { it.shape == WaitShape.NAIVE_WRAPPER }) { "the control runs the naive shape only: $tallies" }
    val leaked = tallies.any { it.earmarked > 0L }
    val servedAfterWaiting = tallies.sumOf { it.reservedAfterWaiting }
    assertAll(
        { assertTrue(leaked || servedAfterWaiting >= WINDOW_REACHED_FLOOR, windowNotReached(tallies, servedAfterWaiting)) },
        {
            assertTrue(
                leaked,
                "a leak was seen: a bare withTimeoutOrNull never leaked in ${tallies.size} rounds, " +
                    "against $servedAfterWaiting callers served after waiting: $tallies",
            )
        },
    )
}

private fun windowNotReached(tallies: List<StressTally>, servedAfterWaiting: Int): String =
    "the rig reached the window: $servedAfterWaiting callers served after waiting in ${tallies.size} rounds, " +
        "under $WINDOW_REACHED_FLOOR: $tallies"

/**
 * Prints one round's tally as one line, on green as well as red, so it lands in the results XML's
 * `<system-out>` and every probe run carries the distribution (#3830).
 */
internal fun printTally(round: Int, tally: StressTally) {
    println("stress-tally round=$round $tally")
}

/** How many grants after a wait, summed over a run's rounds, count as the rig reaching the window. */
private const val WINDOW_REACHED_FLOOR = 1
