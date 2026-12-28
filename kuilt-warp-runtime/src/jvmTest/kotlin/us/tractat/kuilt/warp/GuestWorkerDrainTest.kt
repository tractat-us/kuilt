package us.tractat.kuilt.warp

import us.tractat.kuilt.test.assertAll
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeoutException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Deterministic tests for [GuestWorker]'s post-timeout drain (#1802).
 *
 * ## What went wrong without it
 *
 * `Future.cancel(true)` returns immediately — it only sets the worker thread's interrupt flag.
 * The old runner threw its [TimeoutException] straight after, so the timed-out coroutine unwound
 * out of `ChicoryWasmRuntime.invokeMutex.withLock` **while the runaway was still on the worker**.
 * The next op then acquired the mutex, submitted, and spent part of its own
 * [WasmSandboxConfig.executionTimeout] queued behind a corpse — exactly the queue-wait skew the
 * mutex was added to remove, relocated from the completion edge to the timeout edge.
 *
 * ## Why these tests carry no wall clock
 *
 * A guest that ignores its interrupt is the definition of something you cannot wait for, so
 * testing it with real time is how you get a flake instead of a proof. [GuestExecutor] is the seam
 * that removes the clock: a fake guest answers at once, stops when interrupted, or never leaves the
 * worker, and the drain has to tell the last two apart. No thread, no `delay`, no `Thread.sleep`.
 *
 * The bounded waits are observable rather than inferred — [FakeGuestExecutor.waits] records each one
 * with its limit, so the tests pin that the drain got its own grace and not a share of the caller's
 * budget. What a task sees of others in the queue is in [GuestWorkerQueueTest].
 */
class GuestWorkerDrainTest {

    private val grace = 250.milliseconds
    private val budget = 200.milliseconds
    private val queueLimit = 10.seconds

    /**
     * The reason the drain has to be *bounded*: a guest that never honours its interrupt would
     * hold the worker forever. The grace expires, the poisoned worker is thrown away, and the next
     * op runs on a fresh one — so its budget starts on a genuinely free worker rather than behind
     * a corpse.
     */
    @Test
    fun aWorkerThatNeverAnswersIsDiscardedSoTheNextOpStartsFree() {
        val spawned = mutableListOf<FakeGuestExecutor>()
        // On worker 0 the runaway ignores its interrupt. Worker 1 is healthy.
        val worker = GuestWorker(drainGrace = grace, queueLimit = queueLimit) {
            FakeGuestExecutor(if (spawned.isEmpty()) Guest.IGNORES_INTERRUPT else Guest.ANSWERS).also { spawned += it }
        }

        assertFailsWith<TimeoutException> { worker.run(budget, Callable { ByteArray(0) }) }
        val next = worker.run(budget, Callable { byteArrayOf(7) })

        assertAll(
            { assertEquals(2, spawned.size, "the poisoned worker was discarded and a fresh one spawned") },
            { assertEquals(1, spawned[0].shutdowns, "the poisoned worker was shut down, not leaked") },
            { assertEquals(1, spawned[0].submits, "only the runaway went to the poisoned worker") },
            { assertEquals(stopped, spawned[0].waits, "the drain got its own bounded grace") },
            { assertContentEquals(byteArrayOf(7), next, "the next op ran, on the fresh worker") },
            { assertEquals(1, spawned[1].submits, "the next op went to the fresh worker") },
        )
    }

    /**
     * The complementary arm, and the reason the drain is a *grace* rather than an unconditional
     * discard: a conforming guest honours its interrupt promptly and leaves the worker well inside
     * the grace, and the worker must then be **kept**. A drain that threw the worker away every time would
     * pass the arm above and fail here.
     */
    @Test
    fun aWorkerThatAnswersWithinTheGraceIsKeptRatherThanThrownAway() {
        val spawned = mutableListOf<FakeGuestExecutor>()
        val worker = GuestWorker(drainGrace = grace, queueLimit = queueLimit) {
            FakeGuestExecutor(Guest.STOPS_WHEN_INTERRUPTED, Guest.ANSWERS).also { spawned += it }
        }

        assertFailsWith<TimeoutException> { worker.run(budget, Callable { ByteArray(0) }) }
        val next = worker.run(budget, Callable { byteArrayOf(7) })

        assertAll(
            { assertEquals(1, spawned.size, "a worker that drained was not respawned") },
            { assertEquals(0, spawned[0].shutdowns, "and was not shut down") },
            { assertEquals(2, spawned[0].submits, "the runaway, then the next op on the same worker") },
            { assertEquals(stopped + answered, spawned[0].waits, "the drain's wait was the grace") },
            { assertContentEquals(byteArrayOf(7), next, "the next op ran on the drained worker") },
        )
    }

    /**
     * The drain is timeout-only. An ordinary completion must not wait out a grace, and must not churn the worker — otherwise every healthy invocation would pay
     * for the runaway case.
     */
    @Test
    fun anOrdinaryCompletionNeitherDrainsNorRespawns() {
        val spawned = mutableListOf<FakeGuestExecutor>()
        val worker = GuestWorker(drainGrace = grace, queueLimit = queueLimit) {
            FakeGuestExecutor(Guest.ANSWERS).also { spawned += it }
        }

        val first = worker.run(budget, Callable { byteArrayOf(1) })
        val second = worker.run(budget, Callable { byteArrayOf(2) })

        assertAll(
            { assertContentEquals(byteArrayOf(1), first) },
            { assertContentEquals(byteArrayOf(2), second) },
            { assertEquals(1, spawned.size, "one worker served both") },
            { assertEquals(2, spawned[0].submits) },
            { assertEquals(answered + answered, spawned[0].waits, "no grace was ever waited out") },
        )
    }

    /** [GuestWorker.close] shuts the live worker down — including one spawned by a discard. */
    @Test
    fun closeShutsDownTheWorkerThatIsLiveAtTheTime() {
        val spawned = mutableListOf<FakeGuestExecutor>()
        val worker = GuestWorker(drainGrace = grace, queueLimit = queueLimit) {
            FakeGuestExecutor(if (spawned.isEmpty()) Guest.IGNORES_INTERRUPT else Guest.ANSWERS).also { spawned += it }
        }

        assertFailsWith<TimeoutException> { worker.run(budget, Callable { ByteArray(0) }) }
        worker.close()

        assertAll(
            { assertEquals(2, spawned.size, "the poisoned worker was replaced") },
            { assertEquals(1, spawned[1].shutdowns, "close shut down the live worker") },
        )
    }

    /**
     * A task still queued when the worker closes never ran, so it ends at once, and as a refusal, not
     * as a [TimeoutException], which a caller reads as a guest that used up its budget (#4631).
     *
     * The one test here on the real executor, because the queue is the executor's. Nothing is timed:
     * the first task holds the worker until it is interrupted, and [close][GuestWorker.close] waits for
     * the second to be queued. The budget is only how long the defect would take to show.
     */
    @Test
    fun closeRefusesATaskThatIsStillQueued() {
        val bothQueued = CountDownLatch(2)
        val worker = GuestWorker(drainGrace = grace, queueLimit = queueLimit) {
            val real = realGuestExecutor()
            object : GuestExecutor by real {
                override fun submit(task: Callable<ByteArray>) = real.submit(task).also { bothQueued.countDown() }
            }
        }
        val firstStarted = CountDownLatch(1)
        val callers = Executors.newFixedThreadPool(2)
        try {
            val first = callers.submit<ByteArray> {
                worker.run(5.seconds) {
                    firstStarted.countDown()
                    CountDownLatch(1).await()
                    ByteArray(0)
                }
            }
            firstStarted.await()
            val queued = callers.submit<ByteArray> { worker.run(5.seconds) { byteArrayOf(7) } }
            bothQueued.await()
            worker.close()

            assertAll(
                { assertIs<InterruptedException>(assertFailsWith<ExecutionException> { first.get() }.cause) },
                { assertIs<RejectedExecutionException>(assertFailsWith<ExecutionException> { queued.get() }.cause) },
            )
        } finally {
            callers.shutdownNow()
        }
    }

    /**
     * A guest over its budget is reported as over its budget even if the worker closes while it is
     * being drained. Reported as a closed worker instead, it would be run again.
     */
    @Test
    fun aTimeoutIsStillATimeoutIfTheWorkerClosesDuringTheDrain() {
        val spawned = mutableListOf<FakeGuestExecutor>()
        lateinit var worker: GuestWorker
        worker = GuestWorker(drainGrace = grace, queueLimit = queueLimit) {
            FakeGuestExecutor(Guest.IGNORES_INTERRUPT, onDrain = { worker.close() }).also { spawned += it }
        }

        assertFailsWith<TimeoutException> { worker.run(budget) { ByteArray(0) } }

        assertAll(
            { assertEquals(1, spawned.size, "a closed runner spawns no new worker") },
            { assertEquals(1, spawned[0].shutdowns, "the close, and no discard after it") },
        )
    }

    /**
     * A guest task that fails is reported to the caller unwrapped — the executor's
     * [java.util.concurrent.ExecutionException] envelope must not reach `ChicoryWasmRuntime.invoke`,
     * which discriminates on the original exception's type.
     */
    @Test
    fun aFailingGuestTaskSurfacesUnwrapped() {
        val worker = GuestWorker(drainGrace = grace, queueLimit = queueLimit) { FakeGuestExecutor(Guest.ANSWERS) }

        val boom = IllegalStateException("guest blew up")
        val thrown = assertFailsWith<IllegalStateException> {
            worker.run(budget, Callable { throw boom })
        }

        assertSame(boom, thrown, "the original exception, not an ExecutionException wrapper")
    }

    /** The waits behind a guest that answers. */
    private val answered = listOf("start" to queueLimit, "result" to budget)

    /** The waits behind a guest that uses up its budget. */
    private val stopped = answered + ("end" to grace)
}

/** What a [FakeGuestExecutor] has a task do. */
private enum class Guest { ANSWERS, STOPS_WHEN_INTERRUPTED, IGNORES_INTERRUPT }

/**
 * A [GuestExecutor] with no thread and no clock: a wait that would run out reports so at once.
 *
 * @param guests What each task does, in the order they are submitted. The last one repeats.
 * @param onDrain Runs when [GuestWorker] starts to wait for an interrupted task to end.
 */
private class FakeGuestExecutor(
    private vararg val guests: Guest,
    private val onDrain: () -> Unit = {},
) : GuestExecutor {

    /** How many tasks were queued. */
    var submits: Int = 0
        private set

    /** How many times this worker was thrown away. */
    var shutdowns: Int = 0
        private set

    /** What each bounded wait was for, and its limit, in order. */
    val waits: MutableList<Pair<String, Duration>> = mutableListOf()

    override fun submit(task: Callable<ByteArray>): GuestTask =
        FakeGuestTask(guests.getOrElse(submits++) { guests.last() }, task)

    override fun shutdownNow() {
        shutdowns++
    }

    private inner class FakeGuestTask(private val guest: Guest, private val task: Callable<ByteArray>) : GuestTask {
        private var interrupted = false

        override fun awaitStart(limit: Duration): Boolean {
            waits += "start" to limit
            return true
        }

        override fun withdraw(): Boolean = false

        override fun result(limit: Duration): ByteArray {
            waits += "result" to limit
            if (guest != Guest.ANSWERS) throw TimeoutException("the guest did not answer")
            return try {
                task.call()
            } catch (e: Exception) {
                throw ExecutionException(e)
            }
        }

        override fun interrupt() {
            interrupted = true
        }

        override fun awaitEnd(limit: Duration): Boolean {
            waits += "end" to limit
            onDrain()
            return interrupted && guest == Guest.STOPS_WHEN_INTERRUPTED
        }
    }
}
