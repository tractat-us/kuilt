package us.tractat.kuilt.warp

import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.warp.test.WasmKernelFixtures
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * What a guest call sees when another one holds the worker (#4649).
 *
 * These use the real executor, because the queue is the executor's.
 */
class GuestWorkerQueueTest {

    private val callers: ExecutorService = Executors.newCachedThreadPool()

    @AfterTest
    fun stopCallers() {
        callers.shutdownNow()
    }

    /**
     * The time a module waits behind another call is not the module's, so it does not use up the
     * module's budget. The other call holds the worker for longer than that budget, and is still
     * within its own.
     */
    @Test
    fun aModuleLoadsAfterWaitingLongerThanItsBudget() {
        val budget = 2.seconds
        val worker = GuestWorker(drainGrace = WEDGE_BACKSTOP, queueLimit = WEDGE_BACKSTOP)
        val runtime = ChicoryWasmRuntime(WasmSandboxConfig(executionTimeout = budget), timedRunner = worker)
        val running = CountDownLatch(1)
        val loadEnded = CountDownLatch(1)
        worker.use {
            val other = callers.submit<ByteArray> {
                worker.run(WEDGE_BACKSTOP) {
                    running.countDown()
                    loadEnded.await(budget + 500.milliseconds)
                    byteArrayOf(1)
                }
            }
            running.awaitOrFail()
            try {
                runtime.load(WasmKernelFixtures.REVERSE)
            } finally {
                loadEnded.countDown()
            }
            assertContentEquals(byteArrayOf(1), other.get(), "the other call was within its own budget")
        }
    }

    /**
     * Giving up on a call ends when that call has ended, whatever is queued behind it. If it waited for
     * the next call too, that one would be interrupted when the grace ran out, and an interrupted guest
     * is retried: a peer could have an endless guest retried forever.
     *
     * The next call here ends only once the first caller has its answer.
     */
    @Test
    fun aTimeoutDoesNotWaitForTheCallBehindIt() {
        val worker = GuestWorker(drainGrace = 2.seconds, queueLimit = WEDGE_BACKSTOP)
        val running = CountDownLatch(1)
        val firstAnswered = CountDownLatch(1)
        worker.use {
            val first = callers.submit {
                try {
                    worker.run(500.milliseconds) {
                        running.countDown()
                        endless()
                    }
                } finally {
                    firstAnswered.countDown()
                }
            }
            running.awaitOrFail()
            val next = worker.run(WEDGE_BACKSTOP) {
                firstAnswered.await()
                byteArrayOf(7)
            }
            assertContentEquals(byteArrayOf(7), next, "the next call was not interrupted")
            assertIs<TimeoutException>(assertFailsWith<ExecutionException> { first.get() }.cause)
        }
    }

    /**
     * A module that never got its turn is refused, and not as a [WasmException], which would fail its
     * task for good. It does not run later either, and the worker is left to the call that holds it.
     *
     * Only the two calls that must be refused get a short wait. The others need the worker thread to start
     * or to come free, which a loaded machine can take a while over.
     */
    @Test
    fun aModuleThatNeverGetsItsTurnIsRefusedForNow() {
        val impatient = AtomicBoolean()
        val worker = GuestWorker(drainGrace = WEDGE_BACKSTOP, queueLimit = WEDGE_BACKSTOP) {
            val real = realGuestExecutor()
            object : GuestExecutor by real {
                override fun submit(task: Callable<ByteArray>): GuestTask {
                    val guest = real.submit(task)
                    return object : GuestTask by guest {
                        override fun awaitStart(limit: Duration) =
                            guest.awaitStart(if (impatient.get()) 50.milliseconds else limit)
                    }
                }
            }
        }
        val runtime = ChicoryWasmRuntime(timedRunner = worker)
        val running = CountDownLatch(1)
        val refused = CountDownLatch(1)
        val refusedTaskRan = AtomicBoolean()
        worker.use {
            val other = callers.submit<ByteArray> {
                worker.run(WEDGE_BACKSTOP) {
                    running.countDown()
                    refused.await()
                    byteArrayOf(1)
                }
            }
            running.awaitOrFail()
            impatient.set(true)
            assertFailsWith<RejectedExecutionException> { runtime.load(WasmKernelFixtures.REVERSE) }
            assertFailsWith<RejectedExecutionException> {
                worker.run(WEDGE_BACKSTOP) {
                    refusedTaskRan.set(true)
                    ByteArray(0)
                }
            }
            impatient.set(false)
            refused.countDown()
            val otherResult = other.get()
            // One thread, in order: had the refused task stayed queued, it would have run before this one.
            val next = worker.run(WEDGE_BACKSTOP) { byteArrayOf(2) }
            assertAll(
                { assertContentEquals(byteArrayOf(1), otherResult, "the call in front was not interrupted") },
                { assertContentEquals(byteArrayOf(2), next, "the worker still serves") },
                { assertFalse(refusedTaskRan.get(), "a refused task never runs") },
            )
        }
    }

    /**
     * A caller interrupted while its task is queued takes the task with it, and leaves the worker to
     * the call that holds it. That call ends only once the interrupted caller has its answer.
     */
    @Test
    fun anInterruptWhileQueuedLeavesTheCallInFrontAlone() {
        val queued = CountDownLatch(2)
        val worker = GuestWorker(drainGrace = 2.seconds, queueLimit = WEDGE_BACKSTOP) {
            val real = realGuestExecutor()
            object : GuestExecutor by real {
                override fun submit(task: Callable<ByteArray>) = real.submit(task).also { queued.countDown() }
            }
        }
        val running = CountDownLatch(1)
        val interruptedCallerAnswered = CountDownLatch(1)
        val outcome = AtomicReference<Throwable>()
        worker.use {
            val front = callers.submit<ByteArray> {
                worker.run(WEDGE_BACKSTOP) {
                    running.countDown()
                    interruptedCallerAnswered.await()
                    byteArrayOf(1)
                }
            }
            running.awaitOrFail()
            val behind = Thread {
                try {
                    worker.run(WEDGE_BACKSTOP) { ByteArray(0) }
                } catch (e: InterruptedException) {
                    outcome.set(e)
                } finally {
                    interruptedCallerAnswered.countDown()
                }
            }.apply { start() }
            queued.awaitOrFail()
            behind.interrupt()

            assertContentEquals(byteArrayOf(1), front.get(), "the call in front was not interrupted")
            assertIs<InterruptedException>(outcome.get())
        }
    }

    private companion object {
        /** Long enough that only a hang reaches it. */
        val WEDGE_BACKSTOP = 60.seconds
    }
}

/** Runs until interrupted, as a guest in an endless loop does. */
private fun endless(): ByteArray {
    CountDownLatch(1).await()
    return ByteArray(0)
}

/** A call that never got going fails the test here, rather than leaving it waiting for good. */
private fun CountDownLatch.awaitOrFail() = assertTrue(await(60.seconds), "nothing arrived within the backstop")

private fun CountDownLatch.await(limit: Duration): Boolean = await(limit.inWholeMilliseconds, TimeUnit.MILLISECONDS)
