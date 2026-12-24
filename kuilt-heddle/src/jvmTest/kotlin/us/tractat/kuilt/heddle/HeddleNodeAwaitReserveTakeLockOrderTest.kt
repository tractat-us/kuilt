package us.tractat.kuilt.heddle

import kotlinx.coroutines.Deferred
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
import us.tractat.kuilt.test.RealThreadTestScope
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
 * A waiter's try never waits for the replicator's lock while it holds the node's (#3820 review), and
 * neither does a fresh call (#4080). Since #4128 neither takes the replicator's lock at all: the try
 * reads the ledger as the replicator holds it ([us.tractat.kuilt.quilter.Quilter.current]) without it.
 *
 * Another thread can hold that lock for a long time: a full-state encode, or the decode and merge of
 * every incoming frame. A try that waited for it under the node's lock held the node's lock through
 * that wait, and every node call (`schedule`, `reserve`, `complete`, `earmarked`, demand receives)
 * queued behind it. Before #4128 the try asked the replicator's lock whether its thread was inside a
 * write, before taking the node's; that question is gone with the write-stack refusal it served, and
 * the read under the node's lock is the one left to keep off the replicator's.
 *
 * The rig holds the replicator's lock on the test thread, then either wakes a queued waiter by
 * cancelling the reservation it waits behind, which releases an earmark and touches neither the
 * ledger nor the replicator, or starts a fresh call at a free leaf. The call must reserve while the
 * rig still holds the lock, its thread never queued on it, and a third thread's
 * [HeddleNode.earmarked] must finish meanwhile.
 *
 * Real threads, but no race to win: the waiter is on its own single-thread executor, the test
 * thread holds the lock until every observation is made, and each wait is for a state the rig
 * forces. No `Dispatchers.*` is involved. The one bound on real time is the third thread's read,
 * which nothing holds up unless the take sits on the node's lock waiting for the replicator's; then
 * the read blocks until the test thread lets go, so the bound decides the verdict however loaded the
 * box is.
 */
class HeddleNodeAwaitReserveTakeLockOrderTest {

    private val root = GroupId("root")
    private val g1 = GroupId("g1")
    private val e1 = AttachmentId("e1")

    @Test
    fun aWaitersTryReservesWithoutTheReplicatorsLock() = reservesWithoutTheReplicatorsLock(fresh = false)

    @Test
    fun aFreshCallReservesWithoutTheReplicatorsLock() = reservesWithoutTheReplicatorsLock(fresh = true)

    /** [fresh]: the call starts while the rig holds the lock; otherwise a queued waiter is woken then. */
    private fun reservesWithoutTheReplicatorsLock(fresh: Boolean) {
        val nodeExecutor = Executors.newFixedThreadPool(2) { r -> Thread(r, "take-lock-node").apply { isDaemon = true } }
        val waiterExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "take-lock-waiter").apply { isDaemon = true } }
        val readerExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "take-lock-reader").apply { isDaemon = true } }
        val waiterThread = waiterExecutor.submit(Callable { Thread.currentThread() }).get()
        val nodeScope = RealThreadTestScope(nodeExecutor.asCoroutineDispatcher())
        val waiterScope = RealThreadTestScope(waiterExecutor.asCoroutineDispatcher())
        try {
            val seam = runBlocking { InMemoryLoom().host(Pattern("await-reserve-take-lock-order")) }
            val self = ReplicaId(seam.selfId.value)
            val minted = buildInitialLedger(root, mapOf(self to 100L), listOf(AttachmentRecord(e1, root, g1, Weight.ONE)))
            val funded = minted.piece(checkNotNull(minted.delegate(self, e1, 1L)) { "rig: the delegation refused" })
            val node = HeddleNode(
                nodeScope,
                seam,
                self,
                funded,
                { Instant.fromEpochMilliseconds(0L) },
                MonotonicMillis { 0L },
                config(),
                epoch = 1L,
            )
            val quilterLock = node.field("ledgerReplicator").field("quilter").field("lock").field("lock") as ReentrantLock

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
            val answeredWhileTheRigHeldIt: Boolean
            val readMeanwhile: Long?
            try {
                waiter = sendTheCall()
                awaitUntil("the call answered, or blocked on the replicator's lock") { quilterLock.hasQueuedThread(waiterThread) || waiter.isCompleted }
                blockedOnTheReplicatorsLock = quilterLock.hasQueuedThread(waiterThread)
                answeredWhileTheRigHeldIt = waiter.isCompleted && quilterLock.isHeldByCurrentThread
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
                { assertFalse(blockedOnTheReplicatorsLock, "the take never queued on the replicator's lock") },
                { assertTrue(answeredWhileTheRigHeldIt, "the call was answered while the rig held the replicator's lock") },
                { assertEquals(1L, readMeanwhile, "earmarked finished on a third thread meanwhile, and saw the reservation (null: it blocked)") },
                { assertTrue(outcome is ReserveOutcome.Reserved, "the call reserved: $outcome") },
                { nodeScope.assertNoneEscaped() },
                { waiterScope.assertNoneEscaped() },
            )
        } finally {
            runBlocking {
                waiterScope.job.cancelAndJoin()
                nodeScope.job.cancelAndJoin()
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
