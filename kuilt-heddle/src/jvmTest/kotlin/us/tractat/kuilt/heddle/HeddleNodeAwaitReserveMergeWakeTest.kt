package us.tractat.kuilt.heddle

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.crdt.piece
import us.tractat.kuilt.quilter.MonotonicMillis
import us.tractat.kuilt.quilter.QuilterConfig
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import java.util.concurrent.Callable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.coroutines.CoroutineContext
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * The one ledger write [HeddleNode]'s `writing` guard cannot see (#3559): a merge from another peer,
 * which peer A's replicator applies under its own lock, on its own collector, outside any write of
 * A's. The design answer is that nothing reserves on that stack anyway: A's ledger wake yields before
 * it takes A's node lock, and a woken waiter yields again before it tries. This pins it on
 * `Dispatchers.Main.immediate`'s shape, the supported dispatcher that resumes inline.
 *
 * Not on `UnconfinedTestDispatcher`, where it does not hold: a `yield` there stays on the merge's
 * stack, so the ledger wake and the waiter both run with A's replicator lock held. That dispatcher
 * is unsupported, and the second arm pins that the waiter says so (#3820): its try asks A's
 * replicator whether this thread is inside one of its writes, and throws instead of reserving.
 * Before that check it reserved there, with the lock held.
 *
 * The merge is the restart case: A has forgotten delegating 50 to g1, B still carries it, and A is
 * cut off until its waiter has queued, so the merge is the only thing that can raise A's holdings.
 * Locks are read by reflection, so a renamed field fails loudly rather than passing.
 */
class HeddleNodeAwaitReserveMergeWakeTest {

    private val root = GroupId("root")
    private val g1 = GroupId("g1")
    private val g2 = GroupId("g2")
    private val e1 = AttachmentId("e1")
    private val e2 = AttachmentId("e2")

    @Test
    fun aMergeOnAnImmediateDispatcherWakesTheWaiterOnlyOffTheReplicatorsStack() {
        val main = ImmediateDispatcher()
        val scope = CoroutineScope(SupervisorJob() + main)
        try {
            val rig = main.onMain { MergeRig(scope, realTimeConfig(seed = 1), realTimeConfig(seed = 2)) }
            main.onMain { rig.queueWaiter() }
            main.awaitTrue("the waiter queued") { rig.a.waitersForTest == 1 }
            main.onMain { rig.gateA.connected.value = true }
            main.awaitTrue("the merge reached the waiter") { rig.outcome.isNotEmpty() }
            rig.assertServedOffTheReplicatorsStack()
        } finally {
            scope.cancel()
            main.executor.shutdownNow()
        }
    }

    @Test
    fun aMergeOnUnconfinedTestDispatcherMakesItsWaiterThrowInsteadOfReservingUnderTheReplicatorsLock() = runTest {
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val rig = MergeRig(scope, realTimeConfig(seed = 1), realTimeConfig(seed = 2))
            rig.queueWaiter()
            assertEquals(1, rig.a.waitersForTest, "the rig: the waiter queued")
            rig.gateA.connected.value = true
            // Anti-entropy carries the merge, on virtual time: step it until the waiter has answered.
            var steps = 0
            while (rig.outcome.isEmpty() && steps < MAX_STEPS) {
                testScheduler.advanceTimeBy(50.milliseconds)
                testScheduler.runCurrent()
                steps++
            }
            rig.assertRefusedOnTheReplicatorsStack()
        } finally {
            scope.cancel()
        }
    }

    /** What a wake or the waiter saw: the locks of A's this thread held. */
    private data class Seen(val what: String, val nodeLock: Boolean, val quilterLock: Boolean)

    private inner class MergeRig(
        private val scope: CoroutineScope,
        configA: HeddleConfig,
        configB: HeddleConfig,
    ) {
        val a: HeddleNode
        val gateA: GatedSeam
        val outcome = CopyOnWriteArrayList<Seen>()
        val wakes = CopyOnWriteArrayList<Seen>()

        private val nodeLock: ReentrantLock
        private val quilterLock: ReentrantLock

        init {
            val loom = InMemoryLoom()
            val seamA = runBlocking { loom.host(Pattern("await-reserve-merge-wake")) }
            val seamB = runBlocking { loom.join(InMemoryTag("peer-1")) }
            val idA = ReplicaId(seamA.selfId.value)
            val idB = ReplicaId(seamB.selfId.value)
            val topology = listOf(AttachmentRecord(e1, root, g1, Weight.ONE), AttachmentRecord(e2, root, g2, Weight.ONE))
            val minted = buildInitialLedger(root, mapOf(idA to 100L, idB to 0L), topology)
            val delegated = minted.piece(checkNotNull(minted.delegate(idA, e1, 50L)) { "rig: the delegation refused" })
            val clock: () -> Instant = { Instant.fromEpochMilliseconds(0L) }
            val replicationClock = MonotonicMillis { 0L }
            gateA = GatedSeam(seamA).apply { connected.value = false }
            a = HeddleNode(scope, gateA, idA, minted, clock, replicationClock, configA, epoch = 1L)
            HeddleNode(scope, seamB, idB, delegated, clock, replicationClock, configB, epoch = 0L)
            nodeLock = a.field("lock").field("lock") as ReentrantLock
            quilterLock = a.field("ledgerReplicator").field("quilter").field("lock").field("lock") as ReentrantLock
            a.beforeLedgerWakeForTest = { wakes += look("ledger wake") }
        }

        private fun look(what: String) = Seen(what, nodeLock.isHeldByCurrentThread, quilterLock.isHeldByCurrentThread)

        /** What the waiter threw, if it refused rather than answered. */
        @Volatile
        var refusal: IllegalStateException? = null

        fun queueWaiter() {
            scope.launch {
                val what = try {
                    "resumed ${a.awaitReserve(g1, 10L)::class.simpleName}"
                } catch (refused: IllegalStateException) {
                    currentCoroutineContext().ensureActive()
                    refusal = refused
                    "threw"
                }
                outcome += look(what)
            }
        }

        fun assertRefusedOnTheReplicatorsStack() {
            val seen = outcome.toList()
            val wakes = wakes.toList()
            assertAll(
                { assertEquals(50L, a.ledger.value.holdings(g1, a.self), "the rig: the merge brought A's 50 back") },
                { assertTrue(wakes.isNotEmpty(), "the rig: the ledger wake ran") },
                { assertTrue(wakes.all { it.quilterLock }, "the rig: the wake ran on the merge's stack, under A's replicator lock: $wakes") },
                { assertEquals(listOf("threw"), seen.map { it.what }, "the waiter refused, and did not reserve: $seen") },
                { assertTrue(seen.all { it.quilterLock }, "it refused on the merge's stack: $seen") },
                {
                    val message = refusal?.message.orEmpty()
                    assertTrue("UnconfinedTestDispatcher" in message && "merge" in message, "the refusal names the merge and the dispatcher: $message")
                },
                { assertEquals(0L, a.earmarked(g1), "nothing was earmarked") },
                { assertEquals(0, a.waitersForTest, "and the waiter left its queue") },
            )
        }

        fun assertServedOffTheReplicatorsStack() {
            val seen = outcome.toList()
            val wakes = wakes.toList()
            assertAll(
                { assertEquals(50L, a.ledger.value.holdings(g1, a.self), "the rig: the merge brought A's 50 back") },
                { assertTrue(wakes.isNotEmpty(), "the rig: the ledger wake ran") },
                { assertTrue(wakes.none { it.quilterLock }, "no ledger wake ran under A's replicator lock: $wakes") },
                { assertTrue(wakes.none { it.nodeLock }, "no ledger wake ran under A's node lock: $wakes") },
                { assertEquals(listOf("resumed Reserved"), seen.map { it.what }, "the waiter reserved, once") },
                { assertTrue(seen.none { it.quilterLock || it.nodeLock }, "and with none of A's locks held: $seen") },
                { assertEquals(10L, a.earmarked(g1)) },
                { assertEquals(0, a.waitersForTest) },
            )
        }
    }

    /** Real time, since the immediate rig runs on a real thread: anti-entropy every 50 ms. */
    private fun realTimeConfig(seed: Int) = HeddleConfig(
        policy = PolicyConfig(quantum = 10L),
        maxHoldingsPerPeer = 1_000L,
        demandTtl = 30.seconds,
        quilter = QuilterConfig(antiEntropyInterval = 50.milliseconds),
        random = Random(seed),
    )

    private fun Any.field(name: String): Any =
        javaClass.getDeclaredField(name).apply { isAccessible = true }.get(this)

    /** `Dispatchers.Main.immediate`'s shape over one thread: dispatch only when not already on it. */
    private class ImmediateDispatcher : CoroutineDispatcher() {
        val executor: ExecutorService = Executors.newSingleThreadExecutor { r -> Thread(r, "merge-wake-main").apply { isDaemon = true } }
        private val thread: Thread = executor.submit(Callable { Thread.currentThread() }).get()

        override fun isDispatchNeeded(context: CoroutineContext): Boolean = Thread.currentThread() !== thread
        override fun dispatch(context: CoroutineContext, block: Runnable) = executor.execute(block)

        fun <T> onMain(block: () -> T): T =
            executor.submit(Callable(block)).get(TEST_WEDGE_BACKSTOP.inWholeMilliseconds, TimeUnit.MILLISECONDS)

        /** Poll [done] on the main thread, between its other tasks, until it holds or [AWAIT_LIMIT] passes. */
        fun awaitTrue(what: String, done: () -> Boolean) {
            val deadline = System.nanoTime() + AWAIT_LIMIT.inWholeNanoseconds
            while (System.nanoTime() < deadline) {
                if (onMain(done)) return
                Thread.sleep(5L)
            }
            fail("the rig: $what never happened in $AWAIT_LIMIT")
        }
    }

    private companion object {
        val AWAIT_LIMIT = 10.seconds

        /** Anti-entropy steps of 50 ms the Unconfined arm allows the merge: 10 s of virtual time. */
        const val MAX_STEPS = 200
    }
}
