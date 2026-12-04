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
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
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
 * pool, queue three to a leaf that holds two and take turns through [ROUNDS] reservations each. They
 * wait for the first merge to be held, so at least one merge meets them, and then for one another at
 * a start barrier, so none enters its loop until all three have started.
 *
 * Every call asks the replicator's lock, a fresh one before `arrive` and a woken one before its try
 * (#4080), so a waiter that runs while a merge is held queues behind it. The barrier was what made a
 * queue certain when `arrive`'s fast path never asked: a waiter scheduled early then finished every
 * round inside the first hold and left nothing held to count (#4074). It still keeps all three
 * running together. So every merge held while all three run is contended by construction, not by
 * timing (#4041: holding a merge for a fixed 200 µs let a busy runner see 80 held merges and no
 * contention at all).
 *
 * A held merge is let go by whichever call queues first, fresh or woken, so the rig also counts the
 * holds a woken try (`takeTurn`) met and requires at least one: without it a run whose holds were all
 * met by fresh calls would pass without a woken try ever asking during a merge. The tallies' "in the
 * first hold" columns cannot witness that, since any call that asks waits until the hold has ended.
 *
 * Once one waiter has finished, a merge held then is let go at once and left out of the count. A merge that waits [HOLD_BOUND] with all three still running counts as held and not
 * contended, which reds the rig's arm, and stops later merges waiting.
 *
 * A red on either rig arm carries the evidence that decides it (#4074): how each of the first holds
 * ended, on which thread and after how long; who was queued on A's replicator lock as the first hold
 * let go; and, per waiter, when it ran relative to the first hold, how many of its reservations came
 * through `arrive`'s fast path or a woken `takeTurn`, and how
 * many returned on a thread inside that lock. No arm asserts on any of it.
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
        val poolThreadNumber = AtomicInteger(0)
        val executor = Executors.newFixedThreadPool(4) { r ->
            Thread(r, "merge-other-thread-${poolThreadNumber.getAndIncrement()}").apply { isDaemon = true }
                .also { poolThreads += it }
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

            // A waiter's call queued on A's replicator lock: a pool thread parked on the lock with
            // [frame] on its stack. `isWritingOnThisThread` is the node's write-stack question, which a
            // fresh call and a woken try both ask (#4080); `takeTurn` is on a woken try's stack alone.
            // Any other thread queued there, such as A's anti-entropy encoding its state, is not the
            // contention this rig is for, so it does not count.
            fun aCallIsQueuedThrough(frame: String): Boolean = quilterLock.hasQueuedThreads() && poolThreads.any { thread ->
                quilterLock.hasQueuedThread(thread) && thread.stackTrace.any { it.methodName == frame }
            }

            fun aWaitersTryIsQueued(): Boolean = aCallIsQueuedThrough("isWritingOnThisThread")

            // On every merge's stack, under A's replicator lock: hold the merge open until a waiter's
            // try queues on the lock, while all three waiters run.
            val held = AtomicInteger(0)
            val contended = AtomicInteger(0)
            // Of those, the holds a woken waiter's try met, not only a fresh call.
            val contendedByATurn = AtomicInteger(0)
            val released = AtomicInteger(0)
            val aWaiterFinished = AtomicBoolean(false)
            val gaveUp = AtomicBoolean(false)
            val firstHold = CompletableDeferred<Unit>()
            // Evidence for a red (#4074), on which no arm asserts: each hold's exit arm, holder and
            // length; who was queued on the lock as the first hold let go; and when each waiter ran,
            // relative to the first hold, and which path each of its reservations took.
            val holds = ConcurrentLinkedQueue<HoldRecord>()
            val holdCount = AtomicInteger(0)
            val firstHoldStart = AtomicLong(0L)
            val firstHoldOpen = AtomicBoolean(false)
            val queuedAtFirstExit = AtomicReference("(the first hold never let go)")
            CoroutineScope(holdJob + NeverDispatches).launch {
                a.ledger.collect {
                    if (quilterLock.isHeldByCurrentThread) {
                        val start = System.nanoTime()
                        val first = firstHoldStart.compareAndSet(0L, start)
                        if (first) firstHoldOpen.set(true)
                        firstHold.complete(Unit)
                        val deadline = start + HOLD_BOUND.inWholeNanoseconds
                        while (!aWaitersTryIsQueued() && !aWaiterFinished.get() && !gaveUp.get() &&
                            System.nanoTime() < deadline
                        ) {
                            LockSupport.parkNanos(POLL_NANOS)
                        }
                        val arm = when {
                            aWaitersTryIsQueued() -> {
                                held.incrementAndGet()
                                contended.incrementAndGet()
                                if (aCallIsQueuedThrough("takeTurn")) contendedByATurn.incrementAndGet()
                                "contended"
                            }
                            aWaiterFinished.get() -> {
                                released.incrementAndGet()
                                "released"
                            }
                            else -> {
                                held.incrementAndGet()
                                gaveUp.set(true)
                                "gave up"
                            }
                        }
                        if (first) {
                            queuedAtFirstExit.set(threadsQueuedOn(quilterLock))
                            firstHoldOpen.set(false)
                        }
                        val ordinal = holdCount.incrementAndGet()
                        if (ordinal <= HOLDS_REPORTED) {
                            holds += HoldRecord(ordinal, arm, Thread.currentThread().name, System.nanoTime() - start)
                        }
                    }
                }
            }

            val refusals = ConcurrentLinkedQueue<IllegalStateException>()
            val reserved = AtomicInteger(0)
            // `afterReservedForTest` runs only when a woken waiter's `takeTurn` reserved, on the
            // waiter's own thread and with no suspension before `awaitReserve` returns there. So a
            // reservation that returns with it unset came through `arrive`'s fast path.
            val reservedThroughTurn = ThreadLocal.withInitial { false }
            a.afterReservedForTest = { reservedThroughTurn.set(true) }
            val tallies = List(WAITERS) { WaiterTally() }
            // The start barrier (#4074): no waiter enters its loop until all three have started.
            val arrivedAtBarrier = AtomicInteger(0)
            val allStarted = CompletableDeferred<Unit>()
            val waiters = tallies.map { tally ->
                scope.launch {
                    // Bounded, so a rig whose merges never reach the hold still runs and reds on `held`.
                    withTimeoutOrNull(HOLD_BOUND) { firstHold.await() }
                    if (arrivedAtBarrier.incrementAndGet() == WAITERS) allStarted.complete(Unit)
                    allStarted.await()
                    tally.started = System.nanoTime()
                    try {
                        repeat(ROUNDS) {
                            try {
                                reservedThroughTurn.set(false)
                                val outcome = a.awaitReserve(g1, 1L)
                                tally.count(
                                    throughTurn = reservedThroughTurn.get(),
                                    duringFirstHold = firstHoldOpen.get(),
                                    insideTheLock = quilterLock.isHeldByCurrentThread,
                                )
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
                        tally.finished = System.nanoTime()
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

            val evidence = evidence(
                released = released.get(),
                gaveUp = gaveUp.get(),
                fed = fed.get(),
                holdCount = holdCount.get(),
                holds = holds.toList(),
                queuedAtFirstExit = queuedAtFirstExit.get(),
                firstHoldStart = firstHoldStart.get(),
                tallies = tallies,
            )
            assertAll(
                { assertEquals(FEEDS, fed.get(), "the rig: the feeder charged B's leaf every time") },
                { assertTrue(held.get() > 0, "the rig: merges were held open under A's replicator lock (${held.get()})$evidence") },
                {
                    assertEquals(
                        held.get(),
                        contended.get(),
                        "the rig: every merge held while all three waiters ran found a waiter's try queued on A's " +
                            "replicator lock (${contended.get()} of ${held.get()}; ${released.get()} let go after a waiter " +
                            "finished)$evidence",
                    )
                },
                {
                    assertTrue(
                        contendedByATurn.get() > 0,
                        "the rig: a woken waiter's try, not only a fresh call, met a held merge " +
                            "(${contendedByATurn.get()} of ${contended.get()})$evidence",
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

    /** One hold's end: which arm let it go, on which thread, after how long. */
    private class HoldRecord(val ordinal: Int, val arm: String, val thread: String, val nanos: Long)

    /**
     * How one waiter reserved, through `arrive`'s fast path or a woken `takeTurn`, split by whether
     * the first hold was still open when the reservation returned; and when the waiter started and
     * finished. [insideTheLock] counts reservations returned on a thread inside A's replicator lock,
     * which the contract forbids. Written only by its own waiter's coroutine, and read after the join.
     */
    private class WaiterTally {
        var fast = 0
        var fastDuringFirstHold = 0
        var turn = 0
        var turnDuringFirstHold = 0
        var insideTheLock = 0
        var started = 0L
        var finished = 0L

        fun count(throughTurn: Boolean, duringFirstHold: Boolean, insideTheLock: Boolean) {
            if (insideTheLock) this.insideTheLock++
            when {
                throughTurn && duringFirstHold -> turnDuringFirstHold++
                throughTurn -> turn++
                duringFirstHold -> fastDuringFirstHold++
                else -> fast++
            }
        }
    }

    /** Every thread queued on [lock], with its top frames above the lock's own parking frames. */
    private fun threadsQueuedOn(lock: ReentrantLock): String {
        val queued = Thread.getAllStackTraces().filterKeys { lock.hasQueuedThread(it) }
        if (queued.isEmpty()) return "none"
        return queued.entries.joinToString("") { (thread, frames) ->
            val above = frames.dropWhile { frame -> PARKING_FRAMES.any { frame.className.startsWith(it) } }
            "\n      ${thread.name}:" + above.take(QUEUED_FRAMES).joinToString("") { "\n        at $it" }
        }
    }

    /** What decides a red on the rig's arms (#4074), appended to their messages. */
    private fun evidence(
        released: Int,
        gaveUp: Boolean,
        fed: Int,
        holdCount: Int,
        holds: List<HoldRecord>,
        queuedAtFirstExit: String,
        firstHoldStart: Long,
        tallies: List<WaiterTally>,
    ): String {
        fun offset(nanos: Long) =
            if (nanos == 0L || firstHoldStart == 0L) "never" else "%+.3f ms".format((nanos - firstHoldStart) / 1e6)
        val holdLines = holds.sortedBy { it.ordinal }.joinToString("") {
            "\n    hold ${it.ordinal}: ${it.arm} on ${it.thread} after %.3f ms".format(it.nanos / 1e6)
        }
        val waiterLines = tallies.withIndex().joinToString("") { (index, t) ->
            "\n    waiter $index: fast path ${t.fast + t.fastDuringFirstHold} (${t.fastDuringFirstHold} in the first hold), " +
                "takeTurn ${t.turn + t.turnDuringFirstHold} (${t.turnDuringFirstHold} in the first hold), " +
                "${t.insideTheLock} inside A's replicator lock; " +
                "started ${offset(t.started)}, finished ${offset(t.finished)}, from the first hold"
        }
        return "\n  evidence (#4074): released=$released gaveUp=$gaveUp fed=$fed holds=$holdCount" +
            "\n  the first $HOLDS_REPORTED holds:$holdLines" +
            "\n  queued on A's replicator lock as the first hold let go: $queuedAtFirstExit" +
            "\n  waiters:$waiterLines"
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

        /** How many holds, from the first, the failure message describes. */
        const val HOLDS_REPORTED = 5

        /** How many of a queued thread's top frames the failure message shows. */
        const val QUEUED_FRAMES = 8

        /** The frames a thread parked on a lock shows above its caller, which say nothing about who it is. */
        val PARKING_FRAMES = listOf("jdk.internal.misc.", "java.util.concurrent.locks.")

        /** How often a held merge looks for a thread queued on A's replicator lock. */
        const val POLL_NANOS = 20_000L

        /**
         * How long a held merge waits for a queued thread before the rig gives up and reds, well inside
         * [TEST_WEDGE_BACKSTOP] so the assertions report rather than the waiters' join timing out.
         */
        val HOLD_BOUND = 5.seconds
    }
}
