package us.tractat.kuilt.warp

import us.tractat.kuilt.warp.test.WasmKernelFixtures
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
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
        val worker = GuestWorker(drainGrace = WEDGE_BACKSTOP)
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
            running.await()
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
        val worker = GuestWorker(drainGrace = 2.seconds)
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
            running.await()
            val next = worker.run(WEDGE_BACKSTOP) {
                firstAnswered.await()
                byteArrayOf(7)
            }
            assertContentEquals(byteArrayOf(7), next, "the next call was not interrupted")
            assertIs<TimeoutException>(assertFailsWith<ExecutionException> { first.get() }.cause)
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

private fun CountDownLatch.await(limit: Duration): Boolean = await(limit.inWholeMilliseconds, TimeUnit.MILLISECONDS)
