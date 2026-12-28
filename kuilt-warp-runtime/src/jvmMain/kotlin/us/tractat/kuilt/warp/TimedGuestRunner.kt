package us.tractat.kuilt.warp

import java.util.concurrent.Callable
import java.util.concurrent.TimeoutException
import kotlin.time.Duration

/**
 * Runs a guest [task] callable under a wall-clock [timeout], returning the guest's
 * [ByteArray] response. Covers **every** guest execution: each ABI round trip AND module
 * instantiation at load (which runs a module's `(start)` function — see
 * [ChicoryWasmRuntime]'s load-phase execution bound; instantiation tasks return a sentinel
 * empty array).
 *
 * Returns the task's result on success; throws [TimeoutException] if the deadline is exceeded;
 * throws any exception raised by [task] directly (callers see the original exception, not an
 * [java.util.concurrent.ExecutionException] wrapper).
 *
 * [ChicoryWasmRuntime] fails the task for good on a [TimeoutException], and lets any other exception
 * the runner raises on its own account through for the task to be retried. So a runner that was shut
 * down, whose calling thread was interrupted, or that could not start [task], must not report a timeout.
 *
 * **Production:** [ChicoryWasmRuntime] provides a default backed by its dedicated single-thread
 * executor. The real implementation submits [task] to the guest executor, gives it [timeout] from
 * the moment it starts, interrupts the worker on [TimeoutException] so Chicory's interpreter
 * terminates the runaway guest, and unwraps any [java.util.concurrent.ExecutionException] before
 * rethrowing.
 *
 * **Tests:** inject a fake implementation that is deterministically controllable without relying on
 * real wall-clock timing — the primary purpose of this seam. See [ChicoryWasmRuntimeTimingTest].
 *
 * @see ChicoryWasmRuntime
 */
public fun interface TimedGuestRunner {
    /** @throws TimeoutException if [task] does not finish within [timeout] of starting. */
    public fun run(timeout: Duration, task: Callable<ByteArray>): ByteArray
}
