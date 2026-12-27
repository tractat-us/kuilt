package us.tractat.kuilt.warp

import java.util.concurrent.Callable
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.time.Duration

/**
 * The single-thread worker every guest call of one [ChicoryWasmRuntime] is confined to.
 *
 * With [GuestTask], this is the whole dependency [GuestWorker] has on real threads, so a test can
 * supply a fake that models a worker which never answers — the state the drain exists to detect —
 * with no thread and no wall clock anywhere.
 */
internal interface GuestExecutor {
    /** Queues [task] on the worker thread. */
    fun submit(task: Callable<ByteArray>): GuestTask

    /** Interrupts the worker and cancels anything still queued. The executor is unusable after. */
    fun shutdownNow()
}

/** One task on a [GuestExecutor], from the queue to its end. */
internal interface GuestTask {
    /**
     * Waits up to [limit] for the task to leave the queue: it started, or a shutdown cancelled it.
     * `false` if it is still queued.
     */
    fun awaitStart(limit: Duration): Boolean

    /** Takes the task out of the queue, so that it never runs. `false` if it has left the queue already. */
    fun withdraw(): Boolean

    /**
     * Waits up to [limit] for the result. Throws what a [java.util.concurrent.Future] does:
     * [TimeoutException], [ExecutionException] round the task's own failure, and
     * [CancellationException] if a shutdown cancelled the task.
     */
    fun result(limit: Duration): ByteArray

    /** Interrupts the task, which has started. Returns at once; [awaitEnd] says when it is over. */
    fun interrupt()

    /** Waits up to [limit] until the worker thread is done with the task. `false` if it is still on it. */
    fun awaitEnd(limit: Duration): Boolean
}

/** Numbers the guest threads, so an abandoned runaway is identifiable in a thread dump. */
private val guestThreadGeneration = AtomicInteger()

/** The production [GuestExecutor]: one daemon thread, named for its generation. */
internal fun realGuestExecutor(): GuestExecutor = object : GuestExecutor {
    private val delegate: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "warp-wasm-guest-${guestThreadGeneration.getAndIncrement()}")
            .apply { isDaemon = true }
    }

    override fun submit(task: Callable<ByteArray>): GuestTask = RealGuestTask(task).also(delegate::execute)

    override fun shutdownNow() {
        // It hands back the tasks that never started, and nothing else would ever complete them.
        delegate.shutdownNow().forEach { neverStarted -> (neverStarted as RealGuestTask).withdraw() }
    }
}

/** A [GuestTask] that is also what the executor runs. */
private class RealGuestTask(task: Callable<ByteArray>) : GuestTask, Runnable {
    private val future = FutureTask(task)

    /** Set by whichever comes first, the start or the withdrawal, so that a task is never both. */
    private val leftQueue = AtomicBoolean()
    private val outOfQueue = CountDownLatch(1)
    private val ended = CountDownLatch(1)

    override fun run() {
        if (!leftQueue.compareAndSet(false, true)) return
        outOfQueue.countDown()
        // FutureTask.run holds the thread until a concurrent cancel has delivered its interrupt, so
        // once `ended` is open no interrupt meant for this task can reach the next one.
        try {
            future.run()
        } finally {
            ended.countDown()
        }
    }

    override fun awaitStart(limit: Duration): Boolean =
        outOfQueue.await(limit.inWholeMilliseconds, TimeUnit.MILLISECONDS)

    override fun withdraw(): Boolean {
        if (!leftQueue.compareAndSet(false, true)) return false
        future.cancel(false)
        outOfQueue.countDown()
        ended.countDown()
        return true
    }

    override fun result(limit: Duration): ByteArray =
        future.get(limit.inWholeMilliseconds, TimeUnit.MILLISECONDS)

    override fun interrupt() {
        future.cancel(true)
    }

    override fun awaitEnd(limit: Duration): Boolean =
        ended.await(limit.inWholeMilliseconds, TimeUnit.MILLISECONDS)
}

/**
 * [ChicoryWasmRuntime]'s production [TimedGuestRunner]: submits a guest task to the runtime's
 * single-thread worker and bounds it by the caller's wall-clock budget.
 *
 * ## The budget starts when the task does (#4649)
 *
 * [ChicoryWasmRuntime.load] does not wait for `invokeMutex`, so a task can find the worker busy. The
 * time it then spends in the queue is not its own, and is not taken from its budget: that would fail a
 * good module for good because of its neighbour. The wait has its own bound, [queueLimit]. A task that
 * reaches it is withdrawn and refused with a [RejectedExecutionException], which is retried, because
 * the guest never ran. A guest that does run always ends within its own budget, or fails for good.
 *
 * ## The post-timeout drain (#1802)
 *
 * On [TimeoutException] the worker is interrupted — Chicory's interpreter throws
 * `ChicoryInterruptedException` at the next call entry / backward branch, terminating the runaway
 * guest. But `Future.cancel(true)` returns **immediately**: it only sets the interrupt flag. Before
 * #1802 the runner threw straight after, so the timed-out caller unwound out of
 * [ChicoryWasmRuntime]'s `invokeMutex` while the runaway was still on the worker — and the next op
 * acquired the mutex, submitted, and spent part of its own
 * [WasmSandboxConfig.executionTimeout] queued behind a corpse. Its budget then under-measures,
 * which under CPU starvation records a spurious terminal [WasmExecutionException] on a perfectly
 * good kernel; terminal failures are not retried.
 *
 * So before returning, the runner **proves the worker is free**: it waits up to [drainGrace] for the
 * cancelled task to report that it has left the worker thread. That is direct evidence rather than an
 * inference. If the grace expires the worker is **discarded** — shut down and replaced — and the next
 * op gets a fresh one.
 *
 * It waits for that task and nothing else. A barrier queued behind it would also wait for any task
 * already queued in between, and that one now has a full budget of its own. The grace would run out
 * first, and the discard would interrupt a guest that had done nothing wrong. An interrupted guest is
 * retried, so a peer could have an endless one retried forever.
 *
 * An interrupt of the thread that called [run] leaves the worker in the same state, so it cancels the
 * task and drains in the same way before the [InterruptedException] goes on (#4631). If the task was
 * still queued it is withdrawn instead, and the worker is left to whoever is using it.
 *
 * An unbounded wait was rejected as worse than the bug: a guest that never honours its interrupt
 * would hold the mutex forever, turning a spurious rejection into a hang.
 *
 * ## What a discard costs, and why it is still right
 *
 * The abandoned thread keeps running: `shutdownNow` re-interrupts a guest that has already ignored
 * one interrupt, so it stops being *waited for*, not stopped. It and the fresh worker can then both
 * touch the same Chicory `Instance`, which is single-threaded. That is a real cost, and it is the
 * lesser one: the alternative is every later op on this runtime inheriting an unbounded queue wait,
 * i.e. the defect above made permanent.
 *
 * It is also a branch the interpreter-only contract says is unreachable. Chicory's
 * `InterpreterMachine` checks `Thread.isInterrupted()` at every function-call entry and every
 * backward branch, and unbounded guest CPU requires a loop or recursion — exactly those sites. A
 * worker that outlasts the grace has therefore already broken that contract (the AOT-machine-factory
 * hazard [ChicoryWasmRuntime]'s KDoc warns against), and a runtime whose worker cannot be
 * interrupted is not reusable no matter what this class does.
 *
 * ## What the caller sees when the guest is not at fault
 *
 * None of these is a [TimeoutException], which means the task used up its budget (#4631):
 * - [RejectedExecutionException]: the task never started. The worker was shut down first, or the task
 *   was still queued after [queueLimit].
 * - [InterruptedException]: the calling thread was interrupted while it waited.
 *
 * A task that was running when the worker was shut down fails with whatever it throws on an interrupt.
 *
 * @param drainGrace How long a cancelled task is given to actually terminate before its worker is
 *   discarded. Derived by [ChicoryWasmRuntime] from the guest budget — see its `guestWorker` field.
 * @param queueLimit How long a task may wait for the worker before it is refused.
 * @param newExecutor Spawns a worker. Injected so tests can drive drain and discard deterministically.
 */
internal class GuestWorker(
    private val drainGrace: Duration,
    private val queueLimit: Duration,
    private val newExecutor: () -> GuestExecutor = ::realGuestExecutor,
) : TimedGuestRunner, AutoCloseable {

    private val lock = ReentrantLock()

    /** The live worker. Swapped under [lock] when one has to be discarded; never null while open. */
    private var current: GuestExecutor = newExecutor()

    /** Set by [close]; stops a concurrent discard from resurrecting a worker on a closed runtime. */
    private var closed: Boolean = false

    override fun run(timeout: Duration, task: Callable<ByteArray>): ByteArray {
        val executor = lock.withLock { current }
        val guest = executor.submit(task)
        try {
            if (!guest.awaitStart(queueLimit) && guest.withdraw()) {
                throw RejectedExecutionException("the guest worker was still busy after $queueLimit")
            }
            return guest.result(timeout)
        } catch (e: TimeoutException) {
            stop(guest, executor)
            throw e
        } catch (e: InterruptedException) {
            if (!guest.withdraw()) stop(guest, executor)
            throw e
        } catch (e: CancellationException) {
            // Only a shutdown cancels a task that this method is still waiting for. The type must not
            // escape: it is also a coroutine's cancellation, and the coroutine that called is not cancelled.
            throw RejectedExecutionException("the guest worker was shut down before the task started", e)
        } catch (e: ExecutionException) {
            // Unwrap so invoke sees the original exception (ChicoryException, etc.), not a wrapper.
            throw e.cause ?: e
        }
    }

    /**
     * Ends [guest], which has started and which the caller has stopped waiting for. Returns once it has
     * left its worker, or the worker has been discarded.
     */
    private fun stop(guest: GuestTask, executor: GuestExecutor) {
        // Interrupt the worker; Chicory's interpreter throws ChicoryInterruptedException at
        // the next call entry / backward branch, terminating the runaway guest.
        guest.interrupt()
        // Do NOT return while the runaway may still hold the worker: the caller is about to
        // release invokeMutex, and the next op would have to wait behind it (#1802).
        if (!hasEnded(guest)) discard(executor)
    }

    /**
     * Waits up to [drainGrace] for [guest] to leave the worker. `false` if it is still there, or if
     * this thread was interrupted before it could tell.
     *
     * Total by construction: this runs on the throw path of a [TimeoutException] or
     * [InterruptedException] the caller must still see, so nothing may escape it.
     */
    private fun hasEnded(guest: GuestTask): Boolean =
        try {
            guest.awaitEnd(drainGrace)
        } catch (_: InterruptedException) {
            // Our own waiting thread was interrupted, so we learned nothing about the worker.
            // Restore the flag for whoever interrupted us and take the safe branch: never reuse a
            // worker that has not been proven free.
            Thread.currentThread().interrupt()
            false
        }

    /**
     * Replaces [poisoned] with a fresh worker and shuts it down, unless it has already been
     * replaced or the runner was closed. Only the caller that wins the swap shuts the old worker
     * down, so a concurrent [load] and [run] cannot double-shutdown or leak one.
     */
    private fun discard(poisoned: GuestExecutor) {
        val replaced = lock.withLock {
            if (closed || current !== poisoned) {
                false
            } else {
                current = newExecutor()
                true
            }
        }
        if (replaced) poisoned.shutdownNow()
    }

    /** Shuts down the live worker. The runner is unusable afterwards. */
    override fun close() {
        val doomed = lock.withLock {
            closed = true
            current
        }
        doomed.shutdownNow()
    }
}
