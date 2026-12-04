package us.tractat.kuilt.heddle

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.crdt.piece
import us.tractat.kuilt.quilter.MonotonicMillis
import us.tractat.kuilt.quilter.QuilterConfig
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.locks.ReentrantLock
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * A waiter's try never holds the node's lock while it waits for the replicator's (#3820 review), and
 * neither does a fresh call, which asks the same question before `arrive` (#4080).
 *
 * The try asks whether its own thread is inside the replicator's lock, and asking takes that lock.
 * Another thread can hold it for a long time: a full-state encode, or the decode and merge of every
 * incoming frame. Asked under the node's lock, the try held the node's lock through that wait, and
 * every node call (`schedule`, `reserve`, `complete`, `earmarked`, demand receives) queued behind it.
 *
 * The rig holds the replicator's lock on the test thread, then either wakes a queued waiter by
 * cancelling the reservation it waits behind, which releases an earmark and touches neither the
 * ledger nor the replicator, or starts a fresh call at a free leaf. The waiter's thread then blocks
 * on the replicator's lock, which the rig observes on the lock itself (`hasQueuedThread`), and a
 * third thread's [HeddleNode.earmarked] must still finish.
 *
 * Real threads, but no race to win: the waiter is on its own single-thread executor, the test
 * thread holds the lock until every observation is made, and each wait is for a state the rig
 * forces. No `Dispatchers.*` is involved. The one bound on real time is the third thread's read,
 * which nothing holds up once the take is off the node's lock; with the take on it, the read
 * blocks until the test thread lets go, so the bound decides the verdict however loaded the box is.
 */
class HeddleNodeAwaitReserveTakeLockOrderTest {

    private val root = GroupId("root")
    private val g1 = GroupId("g1")
    private val e1 = AttachmentId("e1")

    @Test
    fun aWaitersTryWaitsForTheReplicatorsLockWithoutHoldingTheNodesLock() = waitsForTheReplicatorsLock(fresh = false)

    @Test
    fun aFreshCallWaitsForTheReplicatorsLockWithoutHoldingTheNodesLock() = waitsForTheReplicatorsLock(fresh = true)

    /** [fresh]: the call starts while the rig holds the lock; otherwise a queued waiter is woken then. */
    private fun waitsForTheReplicatorsLock(fresh: Boolean) {
        val nodeExecutor = Executors.newFixedThreadPool(2) { r -> Thread(r, "take-lock-node").apply { isDaemon = true } }
        val waiterExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "take-lock-waiter").apply { isDaemon = true } }
        val readerExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "take-lock-reader").apply { isDaemon = true } }
        val waiterThread = waiterExecutor.submit(Callable { Thread.currentThread() }).get()
        val nodeJob = SupervisorJob()
        val waiterJob = SupervisorJob()
        try {
            val seam = runBlocking { InMemoryLoom().host(Pattern("await-reserve-take-lock-order")) }
            val self = ReplicaId(seam.selfId.value)
            val minted = buildInitialLedger(root, mapOf(self to 100L), listOf(AttachmentRecord(e1, root, g1, Weight.ONE)))
            val funded = minted.piece(checkNotNull(minted.delegate(self, e1, 1L)) { "rig: the delegation refused" })
            val node = HeddleNode(
                CoroutineScope(nodeJob + nodeExecutor.asCoroutineDispatcher()),
                seam,
                self,
                funded,
                { Instant.fromEpochMilliseconds(0L) },
                MonotonicMillis { 0L },
                config(),
                epoch = 1L,
            )
            val nodeLock = node.field("lock").field("lock") as ReentrantLock
            val quilterLock = node.field("ledgerReplicator").field("quilter").field("lock").field("lock") as ReentrantLock

            val waiterScope = CoroutineScope(waiterJob + waiterExecutor.asCoroutineDispatcher())
            // Run once the rig holds the replicator's lock: send the call there, and hand back its answer.
            val sendTheCall: () -> Deferred<AwaitReserveOutcome> = if (fresh) {
                { waiterScope.async { node.awaitReserve(g1, 1L) } }
            } else {
                val hold = (node.reserve(g1, 1L) as ReserveOutcome.Reserved).id
                val queued = waiterScope.async { node.awaitReserve(g1, 1L) }
                awaitUntil("the waiter queued") { node.waitersForTest == 1 }
                val wake: () -> Deferred<AwaitReserveOutcome> = {
                    node.cancel(hold)
                    queued
                }
                wake
            }

            quilterLock.lock()
            val waiter: Deferred<AwaitReserveOutcome>
            val blockedOnTheReplicatorsLock: Boolean
            val nodeLockHeldMeanwhile: Boolean
            val readMeanwhile: Long?
            try {
                waiter = sendTheCall()
                // Or answered without ever asking, as a fresh call did before #4080: the arm below then reds at once.
                awaitUntil("the waiter's try blocked on the replicator's lock") { quilterLock.hasQueuedThread(waiterThread) || waiter.isCompleted }
                blockedOnTheReplicatorsLock = quilterLock.hasQueuedThread(waiterThread)
                nodeLockHeldMeanwhile = nodeLock.isLocked
                val read = readerExecutor.submit(Callable { node.earmarked(g1) })
                readMeanwhile = try {
                    read.get(READ_BOUND_SECONDS, TimeUnit.SECONDS)
                } catch (_: TimeoutException) {
                    null
                }
            } finally {
                quilterLock.unlock()
            }
            val outcome = runBlocking { withTimeout(TEST_WEDGE_BACKSTOP) { waiter.await() } }

            assertAll(
                { assertTrue(blockedOnTheReplicatorsLock, "the rig: the waiter's thread was queued on the replicator's lock") },
                { assertFalse(nodeLockHeldMeanwhile, "nobody held the node's lock while the take waited for the replicator's") },
                { assertEquals(0L, readMeanwhile, "earmarked finished on a third thread while the take waited (null: it blocked)") },
                { assertTrue(outcome is ReserveOutcome.Reserved, "the waiter reserved once the lock was let go: $outcome") },
            )
        } finally {
            runBlocking {
                waiterJob.cancelAndJoin()
                nodeJob.cancelAndJoin()
            }
            listOf(nodeExecutor, waiterExecutor, readerExecutor).forEach {
                it.shutdownNow()
                it.awaitTermination(5, TimeUnit.SECONDS)
            }
        }
    }

    private fun config() = HeddleConfig(
        policy = PolicyConfig(quantum = 10L),
        maxHoldingsPerPeer = 1_000L,
        demandTtl = 30.seconds,
        // No anti-entropy round while the rig holds the replicator's lock: nothing else queues on it.
        quilter = QuilterConfig(antiEntropyInterval = 1.hours),
        random = Random(1),
    )

    /** Spin, yielding the CPU between looks, until [done] holds, or fail naming [what]. */
    private fun awaitUntil(what: String, done: () -> Boolean) {
        val deadline = System.nanoTime() + TEST_WEDGE_BACKSTOP.inWholeNanoseconds
        while (!done()) {
            if (System.nanoTime() > deadline) fail("the rig: $what never happened within $TEST_WEDGE_BACKSTOP")
            Thread.sleep(1L)
        }
    }

    private fun Any.field(name: String): Any =
        javaClass.getDeclaredField(name).apply { isAccessible = true }.get(this)

    private companion object {
        /** How long the third thread's read may take; it blocks indefinitely when the take holds the node's lock. */
        const val READ_BOUND_SECONDS = 5L
    }
}
