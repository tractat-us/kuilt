package us.tractat.kuilt.heddle

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.quilter.MonotonicMillis
import us.tractat.kuilt.test.RealThreadTestScope
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import java.util.concurrent.Callable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.coroutines.CoroutineContext
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * [HeddleNode.awaitReserve] on a dispatcher shaped like `Dispatchers.Main.immediate`, the default of
 * an Android `viewModelScope` (#3559). Such a dispatcher runs a resumed coroutine inline when it is
 * already on its own thread, so a node write made there resumes the ledger wake, and any waiter it
 * wakes, on the writer's own stack. Before #4128 that was inside the node lock and the replicator's
 * lock: a waiter that reserved there, and went on to [HeddleNode.schedule], re-entered the allocator
 * in the middle of the outer round, and the outer round's adopted wake memory then overwrote the
 * inner one's. A write now publishes only once it has let go of both, so a resume holds neither.
 *
 * Each test drives the node from its own "main" thread, as a click handler would, and records the
 * locks held when the waiter resumes and whether the write had returned yet. Locks are read by
 * reflection, so a renamed field fails loudly rather than passing.
 *
 * Real threads, but no race to win: the dispatcher is one hand-made single-thread executor, so the
 * order is forced. No `Dispatchers.*` is involved.
 */
class HeddleNodeAwaitReserveImmediateDispatcherTest {

    private val root = GroupId("root")
    private val g1 = GroupId("g1")
    private val g2 = GroupId("g2")
    private val e1 = AttachmentId("e1")
    private val e2 = AttachmentId("e2")

    @Test
    fun aScheduleOnTheNodesOwnThreadResumesTheWaiterOnlyAfterItReturns() = immediateRig { rig ->
        rig.queueWaiter()
        rig.write {
            node.advertise(e1, Demand(targetOutstanding = 50L, maximumUsefulGrant = 50L))
            node.schedule(root)
        }
        rig.awaitResumed()
        rig.assertResumedOutsideTheWrite(expected = "resumed Reserved")
    }

    @Test
    fun anActivateOnTheNodesOwnThreadAnswersTheWaiterOnlyAfterItReturns() = immediateRig { rig ->
        rig.queueWaiter()
        val under = AttachmentRecord(AttachmentId("e3"), g1, GroupId("g3"), Weight.ONE)
        rig.write { node.prepare(under) && node.activate(under.id) }
        rig.awaitResumed()
        rig.assertResumedOutsideTheWrite(expected = "resumed Unreservable")
    }

    @Test
    fun aCompleteOnTheNodesOwnThreadResumesTheWaiterOnlyAfterItReturns() = immediateRig { rig ->
        rig.write {
            node.advertise(e1, Demand(targetOutstanding = 50L, maximumUsefulGrant = 50L))
            node.schedule(root)
        }
        rig.drainUntil("g1 funded") { rig.node.ledger.value.holdings(g1, rig.node.self) == 50L }
        val hold = rig.onMain { (rig.node.reserve(g1, 50L) as ReserveOutcome.Reserved).id }
        rig.queueWaiter()
        rig.write { node.complete(hold, actualCost = 30L) }
        rig.awaitResumed()
        rig.assertResumedOutsideTheWrite(expected = "resumed Reserved")
    }

    /**
     * A fresh call, not a woken waiter (#4080): a collector of the node's ledger, resumed inline by a
     * `schedule` on the main thread, calls [HeddleNode.awaitReserve] there, inside the write's call,
     * with g1 just funded and nobody queued. The write publishes only once it has let go of the node's
     * lock and the replicator's (#4128), so the call arrives, and reserves, with neither held. Before
     * #4128 it arrived under both, and had to yield off the write's stack before it could reserve.
     */
    @Test
    fun aFreshCallFromALedgerCollectorOnTheNodesOwnThreadReservesWithNoLockHeld() = immediateRig { rig ->
        rig.callFromALedgerCollector()
        rig.write {
            node.advertise(e1, Demand(targetOutstanding = 50L, maximumUsefulGrant = 50L))
            node.schedule(root)
        }
        rig.awaitResumed()
        rig.assertCalledInsideTheWriteWithNoLockHeld()
        rig.assertResumedWithNoLockHeld(expected = "resumed Reserved")
    }

    /**
     * The ledger wake itself, not the waiter it wakes: it runs with no lock held, since the write
     * publishes only once it has let go of both (#4128), and it yields before it takes the node's
     * lock to find the waiters, so it runs after the write's call has returned.
     */
    @Test
    fun theLedgerWakeRunsOnlyAfterAWriteOnTheNodesOwnThreadReturns() = immediateRig { rig ->
        rig.watchLedgerWake()
        rig.write {
            node.advertise(e1, Demand(targetOutstanding = 50L, maximumUsefulGrant = 50L))
            node.schedule(root)
        }
        rig.drainUntil("the ledger wake ran") { rig.ledgerWakes.isNotEmpty() }
        val wakes = rig.ledgerWakes.toList()
        assertAll(
            { assertTrue(wakes.none { it.nodeLock }, "no ledger wake ran under the node lock: $wakes") },
            { assertTrue(wakes.none { it.quilterLock }, "no ledger wake ran under the replicator's lock: $wakes") },
            { assertTrue(wakes.none { it.insideWrite }, "every ledger wake ran after the write returned: $wakes") },
        )
    }

    /**
     * The consequence, not the mechanism: a waiter that schedules from its resume leaves the allocator
     * remembering what a sequential run remembers. The sequential run is the same script on a
     * dispatcher that always dispatches, where nothing can run inside the write.
     */
    @Test
    fun aWaiterThatSchedulesFromItsResumeLeavesTheAllocatorAsASequentialRunWould() {
        val inline = scheduleFromTheResume(alwaysDispatch = false)
        val sequential = scheduleFromTheResume(alwaysDispatch = true)
        assertAll(
            { assertEquals(2, sequential.schedules, "the rig: the outer schedule and the waiter's both ran") },
            { assertEquals(sequential.schedules, inline.schedules) },
            { assertEquals(sequential.memory, inline.memory, "the allocator's wake memory") },
            { assertEquals(sequential.ledger, inline.ledger, "the ledger") },
        )
    }

    private class AfterBothSchedules(val schedules: Int, val memory: AllocatorMemory, val ledger: EntitlementLedger)

    private fun scheduleFromTheResume(alwaysDispatch: Boolean): AfterBothSchedules {
        var result: AfterBothSchedules? = null
        immediateRig(alwaysDispatch) { rig ->
            var schedules = 0
            rig.queueWaiter { schedules++; rig.node.schedule(root) }
            rig.write {
                node.advertise(e1, Demand(targetOutstanding = 50L, maximumUsefulGrant = 50L))
                node.advertise(e2, Demand(targetOutstanding = 50L, maximumUsefulGrant = 50L))
                schedules++
                node.schedule(root)
            }
            rig.awaitResumed()
            result = rig.onMain { AfterBothSchedules(schedules, rig.node.allocatorMemoryForTest, rig.node.ledger.value) }
        }
        return checkNotNull(result) { "the rig: the run never finished" }
    }

    private fun immediateRig(alwaysDispatch: Boolean = false, body: (Rig) -> Unit) {
        val main = ImmediateDispatcher(alwaysDispatch)
        val scope = RealThreadTestScope(main)
        try {
            val seam = runBlocking { InMemoryLoom().host(Pattern("await-reserve-immediate")) }
            val self = ReplicaId(seam.selfId.value)
            val topology = listOf(AttachmentRecord(e1, root, g1, Weight.ONE), AttachmentRecord(e2, root, g2, Weight.ONE))
            val ledger = buildInitialLedger(root, mapOf(self to 100L), topology)
            val config = HeddleConfig(
                policy = PolicyConfig(quantum = 10L),
                maxHoldingsPerPeer = 1_000L,
                demandTtl = 30.seconds,
                random = Random(1),
            )
            val node = main.onMain {
                HeddleNode(scope, seam, self, ledger, { Instant.fromEpochMilliseconds(0L) }, MonotonicMillis { 0L }, config, epoch = 1L)
            }
            val oracle = LedgerOracle(node)
            body(Rig(main, scope, node))
            main.onMain { oracle.assertRanAndHeld() }
            scope.assertNoneEscaped()
        } finally {
            scope.cancel()
            main.executor.shutdownNow()
        }
    }

    /** What was seen when the waiter resumed: its outcome, the locks this thread held, and whether a write was still running. */
    private data class Seen(val what: String, val nodeLock: Boolean, val quilterLock: Boolean, val insideWrite: Boolean)

    private inner class Rig(val main: ImmediateDispatcher, val scope: CoroutineScope, val node: HeddleNode) {
        private val nodeLock = node.field("lock").field("lock") as ReentrantLock
        private val quilterLock = node.field("ledgerReplicator").field("quilter").field("lock").field("lock") as ReentrantLock
        private val writing = AtomicBoolean(false)
        private val seen = CopyOnWriteArrayList<Seen>()
        private val resumed = AtomicBoolean(false)

        private fun look(what: String) =
            Seen(what, nodeLock.isHeldByCurrentThread, quilterLock.isHeldByCurrentThread, writing.get())

        fun <T> onMain(block: () -> T): T = main.onMain(block)

        /** What each ledger wake saw, from the node's test hook after the wake's `yield`. */
        val ledgerWakes = CopyOnWriteArrayList<Seen>()

        fun watchLedgerWake() {
            node.beforeLedgerWakeForTest = { ledgerWakes += look("ledger wake") }
        }

        /** Launch one waiter for 10 at g1 from the main thread, run [then] once it resumes, and wait until it has queued. */
        fun queueWaiter(then: () -> Unit = {}) {
            onMain {
                scope.launch {
                    val outcome = node.awaitReserve(g1, 10L)
                    seen += look("resumed ${outcome::class.simpleName}")
                    then()
                    resumed.set(true)
                }
            }
            drainUntil("the waiter queued") { node.waitersForTest == 1 }
        }

        /** What each fresh call from [callFromALedgerCollector] saw as it was made. */
        private val calls = CopyOnWriteArrayList<Seen>()

        /**
         * From the main thread, collect the ledger and, the first time g1 can cover 10, call
         * [HeddleNode.awaitReserve] for it from inside the collector: a fresh call, made wherever the
         * ledger's change resumed the collector.
         */
        fun callFromALedgerCollector() {
            onMain {
                scope.launch {
                    node.ledger.collect { s ->
                        if (calls.isNotEmpty() || s.holdings(g1, node.self) < 10L) return@collect
                        calls += look("called")
                        seen += look("resumed ${node.awaitReserve(g1, 10L)::class.simpleName}")
                        resumed.set(true)
                    }
                }
            }
        }

        /** The fresh call was made inside the write's call (the rig), and with neither lock held. */
        fun assertCalledInsideTheWriteWithNoLockHeld() {
            val calls = calls.toList()
            assertAll(
                { assertEquals(1, calls.size, "the rig: one fresh call: $calls") },
                { assertTrue(calls.all { it.insideWrite }, "the rig: it was made inside the write's call: $calls") },
                { assertTrue(calls.none { it.nodeLock || it.quilterLock }, "it was made with no lock held: $calls") },
            )
        }

        /** The waiter was answered once, as [expected], with no lock held, wherever it ran. */
        fun assertResumedWithNoLockHeld(expected: String) {
            val seen = seen.toList()
            assertAll(
                { assertEquals(listOf(expected), seen.map { it.what }, "the rig: answered once") },
                { assertTrue(seen.none { it.nodeLock || it.quilterLock }, "nothing answered under a lock: $seen") },
            )
        }

        /** Run [block] on the main thread as one plain task, marked as a write for its whole duration. */
        fun write(block: Rig.() -> Unit) {
            onMain {
                writing.set(true)
                try {
                    block()
                } finally {
                    writing.set(false)
                }
            }
        }

        fun awaitResumed() = drainUntil("the waiter resumed") { resumed.get() }

        /** Run every task queued on main until [done] holds, or fail naming [what]. */
        fun drainUntil(what: String, done: () -> Boolean) {
            repeat(DRAIN_LIMIT) {
                if (onMain(done)) return
            }
            fail("the rig: $what never happened in $DRAIN_LIMIT turns of main; seen $seen")
        }

        /** The waiter resumed once, as [expected], with no lock held and after the write had returned. */
        fun assertResumedOutsideTheWrite(expected: String) {
            val seen = seen.toList()
            assertAll(
                { assertEquals(listOf(expected), seen.map { it.what }, "the rig: the waiter resumed once") },
                { assertTrue(seen.none { it.nodeLock }, "nothing resumed under the node lock: $seen") },
                { assertTrue(seen.none { it.quilterLock }, "nothing resumed under the replicator's lock: $seen") },
                { assertTrue(seen.none { it.insideWrite }, "resumed only after the write returned: $seen") },
            )
        }
    }

    private fun Any.field(name: String): Any =
        javaClass.getDeclaredField(name).apply { isAccessible = true }.get(this)

    /**
     * `Dispatchers.Main.immediate`'s shape over one thread: dispatch only when not already on it, or,
     * with [alwaysDispatch], every time, which is the sequential reference.
     */
    private class ImmediateDispatcher(private val alwaysDispatch: Boolean) : CoroutineDispatcher() {
        val executor: ExecutorService = Executors.newSingleThreadExecutor { r -> Thread(r, "immediate-main").apply { isDaemon = true } }
        private val thread: Thread = executor.submit(Callable { Thread.currentThread() }).get()

        override fun isDispatchNeeded(context: CoroutineContext): Boolean = alwaysDispatch || Thread.currentThread() !== thread
        override fun dispatch(context: CoroutineContext, block: Runnable) = executor.execute(block)

        /** Run [block] as one task on the thread, after everything already queued there. */
        fun <T> onMain(block: () -> T): T =
            executor.submit(Callable(block)).get(TEST_WEDGE_BACKSTOP.inWholeMilliseconds, TimeUnit.MILLISECONDS)
    }

    private companion object {
        const val DRAIN_LIMIT = 1_000
    }
}
