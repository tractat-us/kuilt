@file:OptIn(ExperimentalAtomicApi::class)

package us.tractat.kuilt.heddle

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.test.assertAll
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertTrue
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

/** What one stress run did, and what it left behind. */
internal class StressTally(
    val callers: Int,
    val finished: Int,
    val reserved: Int,
    val timedOut: Int,
    val cancelledFromOutside: Int,
    val earmarked: Long,
    val waiting: Int,
) {
    override fun toString(): String =
        "callers=$callers finished=$finished reserved=$reserved timedOut=$timedOut " +
            "cancelledFromOutside=$cancelledFromOutside earmarked=$earmarked waiting=$waiting"
}

/**
 * [callers] callers at one leaf of a node on [pool], each waiting up to a random 0–2 ms for 1–10
 * units of [FUNDED] (10 for [WaitShape.SAFE_WRAPPER], which runs the sample itself), through
 * [shape]. A third are also cancelled from outside after a random few microseconds. A caller that
 * reserved completes, charging 0 or 1, or cancels, after a random yield. Once every caller
 * has finished, the tally reads what the node still has earmarked and waiting, which must both be
 * zero: every reservation that reached a caller has been settled, so anything left was dropped.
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
        val seam = InMemoryLoom().host(Pattern("await-reserve-stress-$seed"))
        val self = ReplicaId(seam.selfId.value)
        val ledger = buildInitialLedger(root, mapOf(self to 1_000_000L), listOf(AttachmentRecord(edge, root, leaf, Weight.ONE)))
        val config = HeddleConfig(
            policy = PolicyConfig(quantum = 10L),
            maxHoldingsPerPeer = 10_000_000L,
            demandTtl = 30.seconds,
            random = Random(seed),
        )
        val node = HeddleNode(scope, seam, self, ledger, { Instant.fromEpochMilliseconds(0L) }, config, epoch = 1L)
        node.advertise(edge, Demand(targetOutstanding = FUNDED, maximumUsefulGrant = FUNDED))
        node.schedule(root)
        check(node.ledger.value.holdings(leaf, self) == FUNDED) { "the rig: the leaf was not funded" }

        val finished = AtomicInt(0)
        val reserved = AtomicInt(0)
        val timedOut = AtomicInt(0)
        val cancelledFromOutside = AtomicInt(0)
        val jobs = (0 until callers).map { i ->
            val r = Random(seed * 1_000_003 + i)
            // The sample asks for a fixed 10; the other shapes draw their own size.
            val cost = if (shape == WaitShape.SAFE_WRAPPER) SAMPLE_COST else r.nextLong(1, 11)
            val patience = r.nextLong(0, 3).milliseconds
            // Arrivals spread over 20 ms, so the queue turns over and many callers reach the head.
            val arrival = r.nextLong(0, 20_000).microseconds
            val outsideCancel = arrival + r.nextLong(0, 1_500).microseconds
            val yieldFirst = r.nextBoolean()
            val charge = if (r.nextBoolean()) r.nextLong(0, 2) else null
            val caller = scope.launch {
                var held: ReservationId? = null
                try {
                    delay(arrival)
                    held = node.acquire(shape, leaf, cost, patience)
                    if (held == null) {
                        timedOut.incrementAndFetch()
                    } else {
                        reserved.incrementAndFetch()
                        if (yieldFirst) yield()
                        if (charge != null) node.complete(held, actualCost = charge) else node.cancel(held)
                    }
                } finally {
                    // Settling twice is a no-op, so this covers a caller cancelled between reserving and settling.
                    held?.let(node::cancel)
                    finished.incrementAndFetch()
                }
            }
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
        return StressTally(
            callers = callers,
            finished = finished.load(),
            reserved = reserved.load(),
            timedOut = timedOut.load(),
            cancelledFromOutside = cancelledFromOutside.load(),
            earmarked = node.earmarked(leaf),
            waiting = node.waitersForTest,
        )
    } finally {
        // Joined, not just cancelled: the caller closes [pool] next, and on Kotlin/Native a dispatch
        // onto a closed pool from a node coroutine still unwinding is fatal.
        withContext(NonCancellable) { nodeJob.cancelAndJoin() }
    }
}

/** What [sampleAwaitReserveWithin] asks for. */
private const val SAMPLE_COST = 10L

/** What the leaf holds at the start. Completes charge 0 or 1, so it lasts the run. */
private const val FUNDED = 100L

/** One caller's wait, in [shape]: the id it holds, or `null` when it holds nothing. */
private suspend fun HeddleNode.acquire(shape: WaitShape, leaf: GroupId, cost: Long, patience: kotlin.time.Duration): ReservationId? =
    when (shape) {
        WaitShape.TIMED -> (awaitReserve(leaf, cost, patience) as? ReserveOutcome.Reserved)?.id
        WaitShape.SAFE_WRAPPER -> sampleAwaitReserveWithin(leaf, patience).also { check(cost == SAMPLE_COST) }
        WaitShape.NAIVE_WRAPPER -> withTimeoutOrNull(patience) { (awaitReserve(leaf, cost) as? ReserveOutcome.Reserved)?.id }
    }

/**
 * Nothing left earmarked or waiting, and the run did what it claims: every caller finished, and
 * enough of them reserved, timed out and were cancelled from outside for each path to have run.
 */
internal fun assertStressLeftNothing(tally: StressTally) {
    assertAll(
        { assertEquals(tally.callers, tally.finished, "the rig: every caller finished: $tally") },
        { assertTrue(tally.reserved > 0, "the rig: some callers reserved: $tally") },
        { assertTrue(tally.timedOut >= tally.callers / 10, "the rig: at least a tenth timed out: $tally") },
        { assertTrue(tally.cancelledFromOutside > 0, "the rig: some callers were cancelled mid-wait: $tally") },
        { assertEquals(0L, tally.earmarked, "nothing stays earmarked: $tally") },
        { assertEquals(0, tally.waiting, "nobody is left waiting: $tally") },
    )
}
