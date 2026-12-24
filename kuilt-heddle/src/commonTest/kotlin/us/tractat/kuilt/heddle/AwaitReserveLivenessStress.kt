@file:OptIn(ExperimentalAtomicApi::class)

package us.tractat.kuilt.heddle

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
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
import us.tractat.kuilt.test.RealThreadTestScope
import us.tractat.kuilt.test.assertAll
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** What one liveness run did, and what it left behind. */
internal class LivenessTally(
    val seed: Int,
    val callers: Int,
    val finishedInTime: Boolean,
    val finished: Int,
    val reservedAfterWaiting: Int,
    val cancelledFromOutside: Int,
    val earmarked: Long,
    val waiting: Int,
    val ledgerMoved: Boolean,
    val phases: CallerPhases.Report,
) {
    override fun toString(): String =
        "seed=$seed finishedInTime=$finishedInTime finished=$finished/$callers " +
            "reservedAfterWaiting=$reservedAfterWaiting cancelledFromOutside=$cancelledFromOutside " +
            "earmarked=$earmarked waiting=$waiting ledgerMoved=$ledgerMoved $phases"
}

/**
 * [callers] callers of the **untimed** [HeddleNode.awaitReserve] at one leaf funded with [FUNDED], on
 * [pool], each asking for 1 to [FUNDED] units and then completing or cancelling after a random yield;
 * a quarter are also cancelled from outside after a random few microseconds. Nothing moves the ledger
 * during the run, which the tally checks, so the only wakes are the ones a release and a leaving head
 * send: a lost one leaves a waiter, and every caller behind it, waiting for ever, and the run does not
 * finish inside [cap].
 *
 * Every waiter is untimed, so no timer can rescue a waiter whose wake was lost. That is what makes a
 * hang the signal: the conflated wake channel, `complete`'s wake and the head's pass-on are each the
 * only thing that wakes some waiter here.
 */
internal suspend fun awaitReserveLivenessStress(pool: CoroutineDispatcher, callers: Int, seed: Int, cap: Duration): LivenessTally {
    // Its own handler: with none, a node coroutine's throw on [pool] would fail the next `runTest`
    // in the process instead of this run (#4172).
    val scope = RealThreadTestScope(pool)
    try {
        val root = GroupId("root")
        val leaf = GroupId("g1")
        val edge = AttachmentId("e1")
        val seam = InMemoryLoom().host(Pattern("await-reserve-liveness-$seed"))
        val self = ReplicaId(seam.selfId.value)
        val ledger = buildInitialLedger(root, mapOf(self to 1_000_000L), listOf(AttachmentRecord(edge, root, leaf, Weight.ONE)))
        val config = HeddleConfig(
            policy = PolicyConfig(quantum = 10L),
            maxHoldingsPerPeer = 10_000_000L,
            demandTtl = 30.seconds,
            random = Random(seed),
        )
        val node = HeddleNode(scope, seam, self, ledger, { Instant.fromEpochMilliseconds(0L) }, MonotonicMillis { 0L }, config, epoch = 1L)
        node.advertise(edge, Demand(targetOutstanding = FUNDED, maximumUsefulGrant = FUNDED))
        node.schedule(root)
        check(node.ledger.value.holdings(leaf, self) == FUNDED) { "the rig: the leaf was not funded" }
        val atStart = node.ledger.value

        val finished = AtomicInt(0)
        val reservedAfterWaiting = AtomicInt(0)
        val cancelledFromOutside = AtomicInt(0)
        val phases = CallerPhases(callers)
        val finishedInTime = withTimeoutOrNull(cap) {
            val jobs = (0 until callers).map { i ->
                val r = Random(seed * 7_919 + i)
                val cost = r.nextLong(1, FUNDED + 1)
                val arrival = r.nextLong(0, 30_000).microseconds
                val settle = r.nextInt(4)
                val caller = scope.launch {
                    phases.enter(i, CallerPhases.Phase.ARRIVING)
                    var held: ReservationId? = null
                    try {
                        delay(arrival)
                        phases.enter(i, CallerPhases.Phase.WAITING)
                        val wait = observingSuspension { node.awaitReserve(leaf, cost) }
                        held = (wait.value as ReserveOutcome.Reserved).id
                        phases.enter(i, CallerPhases.Phase.HOLDING)
                        if (wait.suspended) reservedAfterWaiting.incrementAndFetch()
                        if (settle == 0) yield()
                        // Only zero-cost settles: a charge would move the ledger and wake every leaf.
                        if (settle == 1) node.complete(held, actualCost = 0L) else node.cancel(held)
                    } finally {
                        held?.let(node::cancel)
                        finished.incrementAndFetch()
                        phases.enter(i, CallerPhases.Phase.FINISHED)
                    }
                }
                phases.track(i, caller)
                if (i % 4 == 0) {
                    scope.launch {
                        delay(arrival + r.nextLong(0, 3_000).microseconds)
                        if (caller.isActive) cancelledFromOutside.incrementAndFetch()
                        caller.cancelAndJoin()
                    }
                } else {
                    caller
                }
            }
            jobs.joinAll()
            true
        } ?: false
        scope.assertNoneEscaped()
        return LivenessTally(
            seed = seed,
            callers = callers,
            finishedInTime = finishedInTime,
            finished = finished.load(),
            reservedAfterWaiting = reservedAfterWaiting.load(),
            cancelledFromOutside = cancelledFromOutside.load(),
            earmarked = node.earmarked(leaf),
            waiting = node.waitersForTest,
            ledgerMoved = node.ledger.value != atStart,
            phases = phases.report { it % 4 == 0 },
        )
    } finally {
        // Joined, not just cancelled: the caller closes [pool] next, and on Kotlin/Native a dispatch
        // onto a closed pool from a node coroutine still unwinding is fatal.
        withContext(NonCancellable) { scope.job.cancelAndJoin() }
    }
}

/** What the liveness leaf holds: the largest request, so one caller can hold the whole leaf. */
private const val FUNDED = 20L

/**
 * Every run finished in time with nothing left earmarked or waiting, and did what it claims: the
 * ledger never moved, and callers really queued and were served after waiting, so the wakes under
 * test are the ones that served them.
 */
internal fun assertLivenessHeld(tallies: List<LivenessTally>) {
    assertAll(
        *tallies.flatMap { t ->
            listOf(
                { assertTrue(t.finishedInTime, "every caller was served or cancelled in time, so no wake was lost: $t") },
                { assertEquals(t.callers, t.finished + t.phases.notStarted, "every caller finished, or was cancelled before it started: $t") },
                { assertEquals(emptyList(), t.phases.notStartedWithoutAnOutsideCancel, "only a cancel kept a caller from starting: $t") },
                { assertEquals(emptyList(), t.phases.lost, "no caller that started was lost: $t") },
                { assertTrue(!t.ledgerMoved, "the rig: the ledger never moved, so no ledger wake ran: $t") },
                { assertTrue(t.reservedAfterWaiting >= t.callers / 10, "the rig: at least a tenth reserved after waiting: $t") },
                { assertTrue(t.cancelledFromOutside > 0, "the rig: some callers were cancelled mid-wait: $t") },
                { assertEquals(0L, t.earmarked, "nothing stays earmarked: $t") },
                { assertEquals(0, t.waiting, "nobody is left waiting: $t") },
            )
        }.toTypedArray(),
    )
}
