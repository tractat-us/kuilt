package us.tractat.kuilt.heddle

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.crdt.piece
import us.tractat.kuilt.quilter.MonotonicMillis
import us.tractat.kuilt.quilter.QuilterConfig
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.LockSupport
import java.util.concurrent.locks.ReentrantLock
import kotlin.coroutines.CoroutineContext
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * The other half of #3820: a merge on one thread never makes a waiter's try on another thread throw.
 *
 * A waiter refuses to reserve when its own thread is inside a write to the ledger, and a merge from a
 * peer is such a write. The replicator answers that question under its lock, which the merge holds
 * throughout, so a waiter on another thread waits the merge out and then reads `false`. A flag read
 * any other way (an atomic, or a field read outside that lock) answers `true` to every thread while
 * any merge is running, and a waiter on a dispatching dispatcher then throws for no reason.
 *
 * The rig holds that window open until a waiter is in it, without loading the machine. Peer B
 * charges its own leaf from a plain feeder thread, [FEEDS] times, and each charge reaches A as a
 * merge on A's replicator collector. A collector of A's ledger on a dispatcher that never dispatches
 * runs on each merge's stack, under A's replicator lock, and holds the merge open there until a
 * waiter's try, on another thread, queues on that lock. A's [WAITERS] waiters, on a four-thread
 * pool, queue three to a leaf that holds two and take turns through [ROUNDS] reservations each. They start only once the first merge
 * is held, so at least one merge meets them. While all three run, a queue at the leaf always forms,
 * and its head's next try asks the replicator's lock and queues behind the held merge. So every
 * merge held while all three run is contended by construction, not by timing (#4041: holding a merge
 * for a fixed 200 µs let a busy runner see 80 held merges and no contention at all).
 *
 * Once one waiter has finished, only two remain for two slots, no queue forms and no try asks the
 * lock, so a merge held then could wait forever. The hold lets it go at once and leaves it out of
 * the count. A merge that waits [HOLD_BOUND] with all three still running counts as held and not
 * contended, which reds the rig's arm, and stops later merges waiting.
 *
 * Real threads and real time, deliberately: a false positive needs the merge and the take on two
 * threads at once, which no single-threaded dispatcher can produce.
 */
class HeddleNodeAwaitReserveMergeOnAnotherThreadTest {

    private val root = GroupId("root")
    private val g1 = GroupId("g1")
    private val g2 = GroupId("g2")
    private val e1 = AttachmentId("e1")
    private val e2 = AttachmentId("e2")

    @Test
    fun aMergeOnAnotherThreadNeverMakesAWaitersTryThrow() {
        val poolThreads = ConcurrentLinkedQueue<Thread>()
        val executor = Executors.newFixedThreadPool(4) { r ->
            Thread(r, "merge-other-thread").apply { isDaemon = true }.also { poolThreads += it }
        }
        val pool = executor.asCoroutineDispatcher()
        val nodeJob = SupervisorJob()
        val scope = CoroutineScope(nodeJob + pool)
        val holdJob = SupervisorJob()
        try {
            val loom = InMemoryLoom()
            val seamA = runBlocking { loom.host(Pattern("await-reserve-merge-other-thread")) }
            val seamB = runBlocking { loom.join(InMemoryTag("peer-1")) }
            val idA = ReplicaId(seamA.selfId.value)
            val idB = ReplicaId(seamB.selfId.value)
            val topology = listOf(AttachmentRecord(e1, root, g1, Weight.ONE), AttachmentRecord(e2, root, g2, Weight.ONE))
            val minted = buildInitialLedger(root, mapOf(idA to 100L, idB to 1_000_000L), topology)
            val fundA = checkNotNull(minted.delegate(idA, e1, LEAF_HOLDINGS)) { "rig: A's delegation refused" }
            val fundB = checkNotNull(minted.piece(fundA).delegate(idB, e2, FEEDS.toLong())) { "rig: B's delegation refused" }
            val funded = minted.piece(fundA).piece(fundB)
            val clock: () -> Instant = { Instant.fromEpochMilliseconds(0L) }
            val replicationClock = MonotonicMillis { 0L }
            val a = HeddleNode(scope, seamA, idA, funded, clock, replicationClock, config(seed = 1), epoch = 1L)
            val b = HeddleNode(scope, seamB, idB, funded, clock, replicationClock, config(seed = 2), epoch = 0L)
            val quilterLock = a.field("ledgerReplicator").field("quilter").field("lock").field("lock") as ReentrantLock

            // A waiter's try queued on A's replicator lock: a pool thread parked on the lock with the
            // node's `takeTurn` on its stack. Any other thread queued there, such as A's anti-entropy
            // encoding its state, is not the contention this rig is for, so it does not count.
            fun aWaitersTryIsQueued(): Boolean = quilterLock.hasQueuedThreads() && poolThreads.any { thread ->
                quilterLock.hasQueuedThread(thread) && thread.stackTrace.any { it.methodName == "takeTurn" }
            }

            // On every merge's stack, under A's replicator lock: hold the merge open until a waiter's
            // try queues on the lock, while all three waiters run.
            val held = AtomicInteger(0)
            val contended = AtomicInteger(0)
            val released = AtomicInteger(0)
            val aWaiterFinished = AtomicBoolean(false)
            val gaveUp = AtomicBoolean(false)
            val firstHold = CompletableDeferred<Unit>()
            CoroutineScope(holdJob + NeverDispatches).launch {
                a.ledger.collect {
                    if (quilterLock.isHeldByCurrentThread) {
                        firstHold.complete(Unit)
                        val deadline = System.nanoTime() + HOLD_BOUND.inWholeNanoseconds
                        while (!aWaitersTryIsQueued() && !aWaiterFinished.get() && !gaveUp.get() &&
                            System.nanoTime() < deadline
                        ) {
                            LockSupport.parkNanos(POLL_NANOS)
                        }
                        when {
                            aWaitersTryIsQueued() -> {
                                held.incrementAndGet()
                                contended.incrementAndGet()
                            }
                            aWaiterFinished.get() -> released.incrementAndGet()
                            else -> {
                                held.incrementAndGet()
                                gaveUp.set(true)
                            }
                        }
                    }
                }
            }

            val refusals = ConcurrentLinkedQueue<IllegalStateException>()
            val reserved = AtomicInteger(0)
            val waiters = (0 until WAITERS).map {
                scope.launch {
                    // Bounded, so a rig whose merges never reach the hold still runs and reds on `held`.
                    withTimeoutOrNull(HOLD_BOUND) { firstHold.await() }
                    try {
                        repeat(ROUNDS) {
                            try {
                                val outcome = a.awaitReserve(g1, 1L)
                                val id = (outcome as ReserveOutcome.Reserved).id
                                reserved.incrementAndGet()
                                yield()
                                a.complete(id, actualCost = 0L)
                            } catch (refused: IllegalStateException) {
                                currentCoroutineContext().ensureActive()
                                refusals += refused
                            }
                        }
                    } finally {
                        aWaiterFinished.set(true)
                    }
                }
            }
            val fed = AtomicInteger(0)
            val feeder = Thread({
                repeat(FEEDS) {
                    val id = (b.reserve(g2, 1L) as ReserveOutcome.Reserved).id
                    b.complete(id, actualCost = 1L)
                    fed.incrementAndGet()
                }
            }, "merge-feeder").apply { isDaemon = true }
            feeder.start()
            runBlocking { withTimeout(TEST_WEDGE_BACKSTOP) { waiters.joinAll() } }
            feeder.join(TEST_WEDGE_BACKSTOP.inWholeMilliseconds)

            assertAll(
                { assertEquals(FEEDS, fed.get(), "the rig: the feeder charged B's leaf every time") },
                { assertTrue(held.get() > 0, "the rig: merges were held open under A's replicator lock (${held.get()})") },
                {
                    assertEquals(
                        held.get(),
                        contended.get(),
                        "the rig: every merge held while all three waiters ran found a waiter's try queued on A's " +
                            "replicator lock (${contended.get()} of ${held.get()}; ${released.get()} let go after a waiter finished)",
                    )
                },
                { assertEquals(emptyList(), refusals.map { it.message }, "no waiter refused on a thread the merge was not on") },
                { assertEquals(WAITERS * ROUNDS, reserved.get(), "every waiter reserved every round") },
                { assertEquals(0L, a.earmarked(g1), "nothing is left earmarked") },
                { assertEquals(0, a.waitersForTest, "nobody is left waiting") },
            )
        } finally {
            runBlocking {
                holdJob.cancelAndJoin()
                nodeJob.cancelAndJoin()
            }
            executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS)
        }
    }

    private fun config(seed: Int) = HeddleConfig(
        policy = PolicyConfig(quantum = 10L),
        maxHoldingsPerPeer = 10_000_000L,
        demandTtl = 30.seconds,
        quilter = QuilterConfig(antiEntropyInterval = 50.milliseconds),
        random = Random(seed),
    )

    private fun Any.field(name: String): Any =
        javaClass.getDeclaredField(name).apply { isAccessible = true }.get(this)

    /** Runs every resume on the resumer's own stack, as `Dispatchers.Unconfined` does: here, the merge's. */
    private object NeverDispatches : CoroutineDispatcher() {
        override fun isDispatchNeeded(context: CoroutineContext): Boolean = false
        override fun dispatch(context: CoroutineContext, block: Runnable) = block.run()
    }

    private companion object {
        /** A's holdings at the waiters' leaf: fewer than [WAITERS], so a queue forms and turns over. */
        const val LEAF_HOLDINGS = 2L
        const val WAITERS = 3
        const val ROUNDS = 300
        const val FEEDS = 600

        /** How often a held merge looks for a thread queued on A's replicator lock. */
        const val POLL_NANOS = 20_000L

        /**
         * How long a held merge waits for a queued thread before the rig gives up and reds, well inside
         * [TEST_WEDGE_BACKSTOP] so the assertions report rather than the waiters' join timing out.
         */
        val HOLD_BOUND = 5.seconds
    }
}
