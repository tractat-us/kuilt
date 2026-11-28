package us.tractat.kuilt.heddle

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.crdt.ReplicaId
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
 * already on its own thread, so a node write made there resumes the ledger wake on the writer's own
 * stack. Before the wake yielded first, the wake then served and resumed a waiter while the writer
 * still held the node lock and the replicator's lock: a waiter that called [HeddleNode.schedule] from
 * there re-entered the allocator mid-round.
 *
 * Each test drives the node from its own "main" thread, as a click handler would, and records the
 * locks held at each grant and at each waiter's resume, and whether the write had returned yet.
 * Locks are read by reflection, so a renamed field fails loudly rather than passing.
 *
 * Real threads, but no race to win: the dispatcher is one hand-made single-thread executor, so the
 * order is forced. No `Dispatchers.*` is involved.
 */
class HeddleNodeAwaitReserveImmediateDispatcherTest {

    private val root = GroupId("root")
    private val g1 = GroupId("g1")
    private val e1 = AttachmentId("e1")

    @Test
    fun aScheduleOnTheNodesOwnThreadResumesTheWaiterOnlyAfterItReturns() = immediateRig { rig ->
        rig.queueWaiter()
        rig.write {
            node.advertise(e1, Demand(targetOutstanding = 50L, maximumUsefulGrant = 50L))
            node.schedule(root)
        }
        rig.awaitResumed()
        rig.assertResumedOutsideTheLocks(expected = listOf("grant", "resumed Reserved"), afterTheWrite = true)
    }

    @Test
    fun anActivateOnTheNodesOwnThreadAnswersTheWaiterOnlyAfterItReturns() = immediateRig { rig ->
        rig.queueWaiter()
        val under = AttachmentRecord(AttachmentId("e3"), g1, GroupId("g3"), Weight.ONE)
        rig.write { node.prepare(under) && node.activate(under.id) }
        rig.awaitResumed()
        rig.assertResumedOutsideTheLocks(expected = listOf("resumed Unreservable"), afterTheWrite = true)
    }

    /**
     * `complete` serves its own leaf directly and resumes outside the node lock, so this arm is a
     * confirmation of that path rather than a control for the wake: its own ledger write is made while
     * the earmark is still held, so the wake finds nothing to grant.
     */
    @Test
    fun aCompleteOnTheNodesOwnThreadResumesTheWaiterOutsideItsLocks() = immediateRig { rig ->
        rig.write {
            node.advertise(e1, Demand(targetOutstanding = 50L, maximumUsefulGrant = 50L))
            node.schedule(root)
        }
        rig.drainUntil("g1 funded") { rig.node.ledger.value.holdings(g1, rig.node.self) == 50L }
        val hold = rig.onMain { (rig.node.reserve(g1, 50L) as ReserveOutcome.Reserved).id }
        rig.queueWaiter()
        rig.write { node.complete(hold, actualCost = 30L) }
        rig.awaitResumed()
        // `complete` resumes on its own stack by design, once it has let go of the lock.
        rig.assertResumedOutsideTheLocks(expected = listOf("grant", "resumed Reserved"), afterTheWrite = false)
    }

    private fun immediateRig(body: (Rig) -> Unit) {
        val main = ImmediateDispatcher()
        val scope = CoroutineScope(SupervisorJob() + main)
        try {
            val seam = runBlocking { InMemoryLoom().host(Pattern("await-reserve-immediate")) }
            val self = ReplicaId(seam.selfId.value)
            val ledger = buildInitialLedger(root, mapOf(self to 100L), listOf(AttachmentRecord(e1, root, g1, Weight.ONE)))
            val config = HeddleConfig(
                policy = PolicyConfig(quantum = 10L),
                maxHoldingsPerPeer = 1_000L,
                demandTtl = 30.seconds,
                random = Random(1),
            )
            val node = main.onMain {
                HeddleNode(scope, seam, self, ledger, { Instant.fromEpochMilliseconds(0L) }, config, epoch = 1L)
            }
            body(Rig(main, scope, node))
        } finally {
            scope.cancel()
            main.executor.shutdownNow()
        }
    }

    /** What was seen at a grant or a resume: its name, the locks this thread held, and whether a write was still running. */
    private data class Seen(val what: String, val nodeLock: Boolean, val quilterLock: Boolean, val insideWrite: Boolean)

    private inner class Rig(val main: ImmediateDispatcher, val scope: CoroutineScope, val node: HeddleNode) {
        private val nodeLock = node.field("lock") as ReentrantLock
        private val quilterLock = node.field("ledgerQuilter").field("lock") as ReentrantLock
        private val writing = AtomicBoolean(false)
        private val seen = CopyOnWriteArrayList<Seen>()
        private val resumed = AtomicBoolean(false)

        private fun look(what: String) =
            Seen(what, nodeLock.isHeldByCurrentThread, quilterLock.isHeldByCurrentThread, writing.get())

        init {
            node.beforeGrantResumeForTest = { seen += look("grant") }
        }

        fun <T> onMain(block: () -> T): T = main.onMain(block)

        /** Launch one waiter for 10 at g1 from the main thread, and wait until it has queued. */
        fun queueWaiter() {
            onMain {
                scope.launch {
                    val outcome = node.awaitReserve(g1, 10L)
                    seen += look("resumed ${outcome::class.simpleName}")
                    resumed.set(true)
                }
            }
            drainUntil("the waiter queued") { node.waitersForTest == 1 }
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

        /** What fired, once each, with no lock held at any of it; and, when [afterTheWrite], none of it on the write's stack. */
        fun assertResumedOutsideTheLocks(expected: List<String>, afterTheWrite: Boolean) {
            val seen = seen.toList()
            assertAll(
                { assertEquals(expected, seen.map { it.what }, "the rig: what fired, once each") },
                { assertTrue(seen.none { it.nodeLock }, "nothing resumed under the node lock: $seen") },
                { assertTrue(seen.none { it.quilterLock }, "nothing resumed under the replicator's lock: $seen") },
                { if (afterTheWrite) assertTrue(seen.none { it.insideWrite }, "served only after the write returned: $seen") },
            )
        }
    }

    private fun Any.field(name: String): Any =
        javaClass.getDeclaredField(name).apply { isAccessible = true }.get(this)

    /** `Dispatchers.Main.immediate`'s shape over one thread: dispatch only when not already on it. */
    private class ImmediateDispatcher : CoroutineDispatcher() {
        val executor: ExecutorService = Executors.newSingleThreadExecutor { r -> Thread(r, "immediate-main").apply { isDaemon = true } }
        private val thread: Thread = executor.submit(Callable { Thread.currentThread() }).get()

        override fun isDispatchNeeded(context: CoroutineContext): Boolean = Thread.currentThread() !== thread
        override fun dispatch(context: CoroutineContext, block: Runnable) = executor.execute(block)

        /** Run [block] as one task on the thread, after everything already queued there. */
        fun <T> onMain(block: () -> T): T =
            executor.submit(Callable(block)).get(TEST_WEDGE_BACKSTOP.inWholeMilliseconds, TimeUnit.MILLISECONDS)
    }

    private companion object {
        const val DRAIN_LIMIT = 1_000
    }
}
