package us.tractat.kuilt.heddle

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** PROBE for #4128, not for merge: prints what reserve() does on a writer's stack. */
class ReserveOnAWritersStackProbeTest {
    private val root = GroupId("root")
    private val g1 = GroupId("g1")
    private val g2 = GroupId("g2")
    private val e1 = AttachmentId("e1")
    private val e2 = AttachmentId("e2")
    private val topology = listOf(AttachmentRecord(e1, root, g1, Weight.ONE), AttachmentRecord(e2, root, g2, Weight.ONE))

    private fun Any.field(name: String): Any = javaClass.getDeclaredField(name).apply { isAccessible = true }.get(this)
    private fun HeddleNode.nodeLock() = field("lock") as ReentrantLock
    private fun HeddleNode.quilterLock() = field("ledgerReplicator").field("quilter").field("lock").field("lock") as ReentrantLock

    private fun config(seed: Int) = HeddleConfig(
        policy = PolicyConfig(quantum = 10L),
        maxHoldingsPerPeer = 1_000L,
        demandTtl = 30.seconds,
        quilter = QuilterConfig(antiEntropyInterval = 50.milliseconds),
        random = Random(seed),
    )

    private fun report(arm: String, lines: List<String>) = println("PROBE4128 [$arm] ${lines.joinToString(" | ")}")

    // 1. Unconfined, own write (schedule), ledger collector calls reserve.
    @Test
    fun unconfinedOwnWrite() = runTest(UnconfinedTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val seam = InMemoryLoom().host(Pattern("probe-1"))
        val self = ReplicaId(seam.selfId.value)
        val node = HeddleNode(backgroundScope, seam, self, buildInitialLedger(root, mapOf(self to 100L), topology), { Instant.fromEpochMilliseconds(0L) }, MonotonicMillis { 0L }, config(1), epoch = 1L)
        val lines = CopyOnWriteArrayList<String>()
        var writeReturned = false
        backgroundScope.launch {
            node.ledger.collect { s ->
                if (lines.isNotEmpty() || s.holdings(g1, node.self) < 10L) return@collect
                val before = "writeReturned=$writeReturned writing=${node.isWritingLedgerOnThisThreadForTest} node=${node.nodeLock().isHeldByCurrentThread} quilter=${node.quilterLock().isHeldByCurrentThread}"
                lines += "$before reserve=${node.reserve(g1, 10L)}"
            }
        }
        node.advertise(e1, Demand(targetOutstanding = 50L, maximumUsefulGrant = 50L))
        lines += "schedule=${node.schedule(root)}"
        writeReturned = true
        lines += "earmarked=${node.earmarked(g1)} held=${node.ledger.value.holdings(g1, node.self)}"
        report("unconfined own write", lines)
    }

    // 2. Immediate, own write.
    @Test
    fun immediateOwnWrite() {
        val main = Immediate("probe-2")
        val scope = CoroutineScope(SupervisorJob() + main)
        try {
            val seam = runBlocking { InMemoryLoom().host(Pattern("probe-2")) }
            val self = ReplicaId(seam.selfId.value)
            val node = main.onMain { HeddleNode(scope, seam, self, buildInitialLedger(root, mapOf(self to 100L), topology), { Instant.fromEpochMilliseconds(0L) }, MonotonicMillis { 0L }, config(1), epoch = 1L) }
            val lines = CopyOnWriteArrayList<String>()
            val writing = AtomicBoolean(false)
            main.onMain {
                scope.launch {
                    node.ledger.collect { s ->
                        if (lines.isNotEmpty() || s.holdings(g1, node.self) < 10L) return@collect
                        val before = "insideWrite=${writing.get()} writing=${node.isWritingLedgerOnThisThreadForTest} node=${node.nodeLock().isHeldByCurrentThread} quilter=${node.quilterLock().isHeldByCurrentThread}"
                        lines += "$before reserve=${node.reserve(g1, 10L)}"
                    }
                }
            }
            main.onMain {
                writing.set(true)
                node.advertise(e1, Demand(targetOutstanding = 50L, maximumUsefulGrant = 50L))
                lines += "schedule=${node.schedule(root)}"
                writing.set(false)
            }
            repeat(50) { main.onMain {} }
            lines += main.onMain { "earmarked=${node.earmarked(g1)}" }
            report("immediate own write", lines)
        } finally {
            scope.cancel(); main.executor.shutdownNow()
        }
    }

    private inner class Merge(scope: CoroutineScope) {
        val a: HeddleNode
        val gateA: GatedSeam
        init {
            val loom = InMemoryLoom()
            val seamA = runBlocking { loom.host(Pattern("probe-merge")) }
            val seamB = runBlocking { loom.join(InMemoryTag("peer-1")) }
            val idA = ReplicaId(seamA.selfId.value)
            val idB = ReplicaId(seamB.selfId.value)
            val minted = buildInitialLedger(root, mapOf(idA to 100L, idB to 0L), topology)
            val delegated = minted.piece(checkNotNull(minted.delegate(idA, e1, 50L)))
            gateA = GatedSeam(seamA).apply { connected.value = false }
            a = HeddleNode(scope, gateA, idA, minted, { Instant.fromEpochMilliseconds(0L) }, MonotonicMillis { 0L }, config(1), epoch = 1L)
            HeddleNode(scope, seamB, idB, delegated, { Instant.fromEpochMilliseconds(0L) }, MonotonicMillis { 0L }, config(2), epoch = 0L)
        }
    }

    // 3. Unconfined, merge from a peer.
    @Test
    fun unconfinedMerge() = runTest {
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        try {
            val rig = Merge(scope)
            val a = rig.a
            val lines = CopyOnWriteArrayList<String>()
            scope.launch {
                a.ledger.collect { s ->
                    if (lines.isNotEmpty() || s.holdings(g1, a.self) < 10L) return@collect
                    val before = "writing=${a.isWritingLedgerOnThisThreadForTest} node=${a.nodeLock().isHeldByCurrentThread} quilter=${a.quilterLock().isHeldByCurrentThread}"
                    val r = a.reserve(g1, 10L)
                    lines += "$before reserve=$r (nodeLock was taken under the replicator's: ${!a.nodeLock().isHeldByCurrentThread && a.quilterLock().isHeldByCurrentThread})"
                }
            }
            rig.gateA.connected.value = true
            var steps = 0
            while (lines.isEmpty() && steps < 200) { testScheduler.advanceTimeBy(50.milliseconds); testScheduler.runCurrent(); steps++ }
            lines += "earmarked=${a.earmarked(g1)}"
            report("unconfined merge", lines)
        } finally { scope.cancel() }
    }

    // 4. Immediate, merge from a peer; and 5. a forced deadlock on that stack.
    @Test
    fun immediateMerge() = immediateMerge(forceDeadlock = false)

    @Test
    fun immediateMergeForcedDeadlock() = immediateMerge(forceDeadlock = true)

    @Test
    fun immediateMergeForcedDeadlockEarmarked() = immediateMerge(forceDeadlock = true, call = { a -> "earmarked ${a.earmarked(g1)}" }, tag = "earmarked")

    @Test
    fun immediateMergeForcedDeadlockAdvertise() = immediateMerge(forceDeadlock = true, call = { a -> a.advertise(e1, Demand(targetOutstanding = 5L, maximumUsefulGrant = 5L)); "advertised" }, tag = "advertise")

    private fun immediateMerge(forceDeadlock: Boolean, call: (HeddleNode) -> String = { a -> "${a.reserve(g1, 10L)}" }, tag: String = "reserve") {
        val main = Immediate("probe-merge-main")
        val scope = CoroutineScope(SupervisorJob() + main)
        try {
            val rig = main.onMain { Merge(scope) }
            val a = rig.a
            val lines = CopyOnWriteArrayList<String>()
            val mainThread = AtomicBoolean(false)
            var other: Thread? = null
            main.onMain {
                scope.launch {
                    a.ledger.collect { s ->
                        if (lines.isNotEmpty() || s.holdings(g1, a.self) < 10L) return@collect
                        val before = "writing=${a.isWritingLedgerOnThisThreadForTest} node=${a.nodeLock().isHeldByCurrentThread} quilter=${a.quilterLock().isHeldByCurrentThread}"
                        lines += before
                        if (forceDeadlock && a.quilterLock().isHeldByCurrentThread) {
                            // Another thread schedules: it takes the node lock, then wants the replicator's.
                            a.advertise(e2, Demand(targetOutstanding = 50L, maximumUsefulGrant = 50L))
                            val t = Thread { a.schedule(root) }.apply { isDaemon = true; name = "probe-scheduler" }
                            other = t
                            t.start()
                            val deadline = System.nanoTime() + 5_000_000_000L
                            while (!(a.quilterLock().hasQueuedThread(t) && a.nodeLock().isLocked) && System.nanoTime() < deadline) Thread.sleep(1)
                            lines += "other holds node lock and queues on replicator's: ${a.quilterLock().hasQueuedThread(t) && a.nodeLock().isLocked}"
                            mainThread.set(true)
                        }
                        lines += "reserve=${call(a)}"
                    }
                }
            }
            main.onMain { rig.gateA.connected.value = true }
            val deadline = System.nanoTime() + 10_000_000_000L
            while (System.nanoTime() < deadline && lines.none { it.startsWith("reserve=") }) {
                if (mainThread.get()) {
                    Thread.sleep(2_000)
                    val t = other
                    val mainQueuedOnNode = a.nodeLock().hasQueuedThreads()
                    val otherQueuedOnQuilter = t != null && a.quilterLock().hasQueuedThread(t)
                    lines += "after 2 s: main queued on node lock=$mainQueuedOnNode, scheduler queued on replicator lock=$otherQueuedOnQuilter, reserve returned=${lines.any { it.startsWith("reserve=") }}"
                    break
                }
                Thread.sleep(5)
            }
            if (!mainThread.get()) lines += main.onMain { "earmarked=${a.earmarked(g1)}" }
            report(if (forceDeadlock) "immediate merge, forced, $tag" else "immediate merge", lines)
        } finally {
            scope.cancel(); main.executor.shutdownNow()
        }
    }

    private class Immediate(name: String) : CoroutineDispatcher() {
        val executor: ExecutorService = Executors.newSingleThreadExecutor { r -> Thread(r, name).apply { isDaemon = true } }
        private val thread: Thread = executor.submit(Callable { Thread.currentThread() }).get()
        override fun isDispatchNeeded(context: CoroutineContext): Boolean = Thread.currentThread() !== thread
        override fun dispatch(context: CoroutineContext, block: Runnable) = executor.execute(block)
        fun <T> onMain(block: () -> T): T = executor.submit(Callable(block)).get(TEST_WEDGE_BACKSTOP.inWholeMilliseconds, TimeUnit.MILLISECONDS)
    }
}
