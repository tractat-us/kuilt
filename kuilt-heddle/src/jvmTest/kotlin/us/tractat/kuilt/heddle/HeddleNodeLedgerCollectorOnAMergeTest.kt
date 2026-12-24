package us.tractat.kuilt.heddle

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.crdt.piece
import us.tractat.kuilt.quilter.MonotonicMillis
import us.tractat.kuilt.quilter.QuilterConfig
import us.tractat.kuilt.test.RealThreadTestScope
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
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
 * #4128, the probe's forced-deadlock arms: a collector of [HeddleNode.ledger] that a merge from a peer
 * resumed on an immediate dispatcher calls the node while another thread's `schedule` is under way.
 *
 * Before #4128 the merge published the ledger holding the replicator's lock, so the collector ran
 * under it, and the call took the node's lock second. The other thread's `schedule` takes them the
 * other way round, node then replicator, and the rig makes it hold the node's lock and queue on the
 * replicator's before the collector calls. The two threads then wait on each other for ever. Now the
 * merge publishes after it lets go, so the collector holds no lock, the other thread's `schedule`
 * runs to its end, and the call returns.
 *
 * Each arm asserts its rig fired: the collector was resumed inline, with the replicator's code on its
 * stack rather than as a fresh task off the dispatcher's queue. That is not always the merge's own
 * frame: on an immediate dispatcher a resume nested in another is queued on the thread's event loop
 * and runs when the outer one returns to it, which before #4128 was inside a send the anti-entropy
 * tick launched under the replicator's lock. The other thread's `schedule` was either queued
 * on the replicator's lock holding the node's (the deadlock's interleaving) or already done. Arms 1
 * and 2 of the probe, a collector resumed inside the node's own `schedule`, still run under the
 * node's lock and need the node's half of #4128.
 */
class HeddleNodeLedgerCollectorOnAMergeTest {
    private val root = GroupId("root")
    private val g1 = GroupId("g1")
    private val e1 = AttachmentId("e1")
    private val e2 = AttachmentId("e2")
    private val topology = listOf(
        AttachmentRecord(e1, root, g1, Weight.ONE),
        AttachmentRecord(e2, root, GroupId("g2"), Weight.ONE),
    )

    @Test
    fun aReserveFromAMergesCollectorReturnsWhileAnotherThreadSchedules() = arm { a -> "${a.reserve(g1, 10L)}" }

    @Test
    fun anEarmarkedFromAMergesCollectorReturnsWhileAnotherThreadSchedules() = arm { a -> "${a.earmarked(g1)}" }

    @Test
    fun anAdvertiseFromAMergesCollectorReturnsWhileAnotherThreadSchedules() = arm { a ->
        a.advertise(e1, Demand(targetOutstanding = 5L, maximumUsefulGrant = 5L))
        "advertised"
    }

    /** What the collector saw and did, written on the node's thread and read once [returned] counts down. */
    private class Witness {
        @Volatile var ran = false

        @Volatile var inlineFromReplicator = false

        @Volatile var heldAtTheCall = "unseen"

        @Volatile var otherThread = "not started"

        @Volatile var answer = "none"

        @Volatile var frames = ""
        val returned = CountDownLatch(1)
    }

    private fun arm(call: (HeddleNode) -> String) {
        val main = Immediate("ledger-collector-merge")
        val scope = RealThreadTestScope(main)
        try {
            val rig = main.onMain { Merge(scope) }
            val a = rig.a
            val oracle = LedgerOracle(a)
            val nodeLock = a.field("lock").field("lock") as ReentrantLock
            val quilterLock = a.field("ledgerReplicator").field("quilter").field("lock").field("lock") as ReentrantLock
            val witness = Witness()
            main.onMain {
                scope.launch {
                    a.ledger.collect { ledger ->
                        if (witness.ran || ledger.holdings(g1, a.self) < 10L) return@collect
                        witness.ran = true
                        val frames = Thread.currentThread().stackTrace
                        witness.inlineFromReplicator = frames.any { it.className.startsWith("us.tractat.kuilt.quilter.") }
                        witness.frames = frames.filter { it.className.startsWith("us.tractat.kuilt.quilter") }.joinToString { "${it.className}.${it.methodName}" }
                        witness.heldAtTheCall = "node=${nodeLock.isHeldByCurrentThread} replicator=${quilterLock.isHeldByCurrentThread}"
                        // Demand on g2, so the other thread's schedule writes the ledger and needs the replicator's lock.
                        a.advertise(e2, Demand(targetOutstanding = 50L, maximumUsefulGrant = 50L))
                        val other = Thread { a.schedule(root) }.apply { isDaemon = true; name = "other-scheduler" }
                        other.start()
                        witness.otherThread = awaitOther(other, nodeLock, quilterLock)
                        witness.answer = call(a)
                        witness.returned.countDown()
                    }
                }
            }
            main.onMain { rig.gateA.connected.value = true }
            val returned = witness.returned.await(10, TimeUnit.SECONDS)
            assertAll(
                { assertTrue(witness.inlineFromReplicator, "the collector was resumed inline from the replicator's code (the rig fired): ${witness.frames}") },
                {
                    assertTrue(
                        witness.otherThread in setOf("queued on the replicator's lock holding the node's", "done"),
                        "the other thread reached the deadlock's interleaving or finished: ${witness.otherThread}",
                    )
                },
                { assertTrue(returned, "the call returned (other thread: ${witness.otherThread})") },
                { assertEquals("node=false replicator=false", witness.heldAtTheCall, "locks held by the collector at the call") },
                { oracle.assertRanAndHeld() },
                { scope.assertNoneEscaped() },
            )
        } finally {
            scope.cancel()
            main.executor.shutdownNow()
        }
    }

    /** Waits, bounded, until [other] holds the node's lock and queues on the replicator's, or finishes. */
    private fun awaitOther(other: Thread, nodeLock: ReentrantLock, quilterLock: ReentrantLock): String {
        val deadline = System.nanoTime() + 5.seconds.inWholeNanoseconds
        while (System.nanoTime() < deadline) {
            if (!other.isAlive) return "done"
            if (quilterLock.hasQueuedThread(other) && nodeLock.isLocked) return "queued on the replicator's lock holding the node's"
            Thread.sleep(1)
        }
        return "neither within 5 s: ${other.state}"
    }

    /** Two nodes, b holding a's delegation; a's inbound is shut until the test opens it, so the merge is a's first. */
    private inner class Merge(scope: CoroutineScope) {
        val a: HeddleNode
        val gateA: GatedSeam

        init {
            val loom = InMemoryLoom()
            val seamA = runBlocking { loom.host(Pattern("ledger-collector-merge")) }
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

    private fun config(seed: Int) = HeddleConfig(
        policy = PolicyConfig(quantum = 10L),
        maxHoldingsPerPeer = 1_000L,
        demandTtl = 30.seconds,
        quilter = QuilterConfig(antiEntropyInterval = 50.milliseconds),
        random = Random(seed),
    )

    private fun Any.field(name: String): Any =
        javaClass.getDeclaredField(name).apply { isAccessible = true }.get(this)

    /** `Main.immediate`'s shape: dispatches only from another thread. */
    private class Immediate(name: String) : CoroutineDispatcher() {
        val executor: ExecutorService = Executors.newSingleThreadExecutor { r -> Thread(r, name).apply { isDaemon = true } }
        private val thread: Thread = executor.submit(Callable { Thread.currentThread() }).get()

        override fun isDispatchNeeded(context: CoroutineContext): Boolean = Thread.currentThread() !== thread

        override fun dispatch(context: CoroutineContext, block: Runnable) = executor.execute(block)

        fun <T> onMain(block: () -> T): T =
            executor.submit(Callable(block)).get(TEST_WEDGE_BACKSTOP.inWholeMilliseconds, TimeUnit.MILLISECONDS)
    }
}
