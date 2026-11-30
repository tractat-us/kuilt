package us.tractat.kuilt.heddle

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
 * The rig makes that window wide without loading the machine. Peer B charges its own leaf from a
 * plain feeder thread, [FEEDS] times, and each charge reaches A as a merge on A's replicator
 * collector. A collector of A's ledger on a dispatcher that never dispatches runs on each merge's
 * stack, under A's replicator lock, and parks there for [HOLD_NANOS]: the merge stays open while A's
 * [WAITERS] waiters, on a four-thread pool, queue three to a leaf that holds two, and take turns
 * through [ROUNDS] reservations each. Every merge wakes the heads, so takes keep arriving while a
 * merge is held open, and the rig counts the held merges that found another thread queued on A's
 * replicator lock.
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
        val executor = Executors.newFixedThreadPool(4) { r -> Thread(r, "merge-other-thread").apply { isDaemon = true } }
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

            // On every merge's stack, under A's replicator lock: hold the merge open, then note whether
            // another thread queued on the lock meanwhile.
            val held = AtomicInteger(0)
            val contended = AtomicInteger(0)
            CoroutineScope(holdJob + NeverDispatches).launch {
                a.ledger.collect {
                    if (quilterLock.isHeldByCurrentThread) {
                        LockSupport.parkNanos(HOLD_NANOS)
                        held.incrementAndGet()
                        if (quilterLock.hasQueuedThreads()) contended.incrementAndGet()
                    }
                }
            }

            val refusals = ConcurrentLinkedQueue<IllegalStateException>()
            val reserved = AtomicInteger(0)
            val waiters = (0 until WAITERS).map {
                scope.launch {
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
                { assertTrue(contended.get() > 0, "the rig: another thread queued on A's replicator lock during a held merge (${contended.get()} of ${held.get()})") },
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

        /** How long each merge is held open: 200 µs, so 600 merges hold the lock for about 120 ms in all. */
        const val HOLD_NANOS = 200_000L
    }
}
