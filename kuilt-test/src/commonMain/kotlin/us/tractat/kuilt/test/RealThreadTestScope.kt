package us.tractat.kuilt.test

import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.update
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlin.coroutines.CoroutineContext

/**
 * A root scope for the coroutines a test runs on threads of its own, outside `runTest`, which keeps
 * whatever they throw so the test that threw can fail on it.
 *
 * ```kotlin
 * Executors.newFixedThreadPool(2).asCoroutineDispatcher().use { pool ->
 *     RealThreadTestScope(pool).use { scope ->
 *         val room = SeamRoomFactory(loom, scope, …)
 *         …
 *         assertAll(
 *             { assertTrue(admitted, "…") },
 *             { scope.assertNoneEscaped() },
 *         )
 *     }
 * }
 * ```
 *
 * ## Why a plain `CoroutineScope(SupervisorJob() + pool)` is wrong in a test
 *
 * A coroutine on that scope that throws has no handler to go to, so the throw reaches the global
 * handlers, and kotlinx-coroutines-test installs one. Once any `runTest` has run in the JVM, that
 * handler holds the throw and fails the **next** `runTest` with `UncaughtExceptionsBeforeTest`, in
 * whichever class runs next. The test that threw passes. Main's `ci` went red that way after #4161,
 * on a test that had done nothing wrong (#4169, #4172).
 *
 * Here the scope carries its own [CoroutineExceptionHandler], so the throw never leaves it. The test
 * reads it with [assertNoneEscaped], or [close] asserts it when the test ends. `use` is the right
 * shape for that: a body that fails keeps its own failure, and the escapes ride on it as suppressed.
 * A hand-written `finally { scope.close() }` would replace the body's failure with this one, so a
 * test with a `finally` calls [closeAfter] there, or runs its body in [closingAll], which does the
 * same for several scopes at once.
 *
 * A throw that lands after the last check is still kept, so it still cannot fail another test. Only
 * this test's report misses it.
 *
 * The job is a [SupervisorJob]: one child that fails does not cancel its siblings, as with the plain
 * scope this replaces. [context] is the dispatcher, with a name or other elements if wanted. It may
 * not bring a [Job] or a [CoroutineExceptionHandler] of its own: either would take the place of this
 * scope's.
 */
public class RealThreadTestScope(context: CoroutineContext) : CoroutineScope, AutoCloseable {
    init {
        require(context[Job] == null) { "RealThreadTestScope makes its own job; the context brought ${context[Job]}" }
        require(context[CoroutineExceptionHandler] == null) {
            "RealThreadTestScope keeps what its coroutines throw; a handler in the context would take that over"
        }
    }

    private val caught = atomic(emptyList<Throwable>())

    /** This scope's job. Cancel and join it to wait for every coroutine on the scope to finish. */
    public val job: Job = SupervisorJob()

    override val coroutineContext: CoroutineContext =
        context + job + CoroutineExceptionHandler { _, failure -> caught.update { it + failure } }

    /** What coroutines on this scope have thrown so far, in the order they threw it. */
    public val escaped: List<Throwable> get() = caught.value

    /**
     * Fails if any coroutine on this scope has thrown. The first throw is the error's cause, and the
     * rest are suppressed on it.
     */
    public fun assertNoneEscaped() {
        escapeError(escaped)?.let { throw it }
    }

    /** Cancels the scope, without waiting for it, and then [assertNoneEscaped]. */
    override fun close() {
        job.cancel()
        assertNoneEscaped()
    }

    /**
     * Cancels the scope, without waiting for it, after a body that ended with [failure], or that
     * returned when it is null. After a body that returned this is [close]. After one that failed,
     * the escapes are reported with [failure], so a `finally` can call it without hiding the body's
     * own failure:
     *
     * - When [failure] is a [CancellationException], this throws the escapes' error, with [failure]
     *   suppressed on it. A test that times out, at `runTest`'s own timeout or at a `withTimeout`
     *   inside it, ends with a cancellation, and `runTest` leaves its own cancellation out of the
     *   report. A failure that is not a cancellation is what it reports instead (#4423).
     * - Otherwise this throws nothing, and the escapes go on the last throwable in [failure]'s cause
     *   chain, which is [failure] itself when it has no cause. A failure that crosses a coroutine
     *   boundary on its way out of the test is replaced there by a copy whose cause is the
     *   throwable it was copied from, so something suppressed on the copy we caught would be lost.
     *
     * An escape already in [failure]'s cause chain is left out: the report already shows it.
     */
    public fun closeAfter(failure: Throwable?) {
        job.cancel()
        if (failure == null) {
            assertNoneEscaped()
            return
        }
        val reported = reportedWith(failure, escaped)
        if (reported !== failure) throw reported
    }
}

/**
 * Runs [block], then cancels every one of [scopes] and reports what their coroutines threw. All are
 * cancelled before any is checked, so one scope's throw cannot leave another running. When [block]
 * returns, the escapes are this call's failure. When it fails, the escapes are reported with its
 * failure as [RealThreadTestScope.closeAfter] reports them: on a cancellation, such as a timeout, the
 * escapes' error is thrown with the cancellation suppressed on it; on anything else, the body's
 * failure is thrown with the escapes suppressed in its cause chain. So a test that times out because
 * a coroutine on a scope threw reports that throw.
 */
public inline fun <R> closingAll(vararg scopes: RealThreadTestScope, block: () -> R): R {
    val result = try {
        block()
    } catch (failure: Throwable) {
        scopes.forEach { it.job.cancel() }
        throw reportedWith(failure, scopes.flatMap { it.escaped })
    }
    scopes.forEach { it.job.cancel() }
    escapeError(scopes.flatMap { it.escaped })?.let { throw it }
    return result
}

/**
 * What to throw for a body that ended with [failure] while [escapes] were kept: see
 * [RealThreadTestScope.closeAfter]. It is [failure] itself unless that is a cancellation with an
 * escape to report.
 */
@PublishedApi
internal fun reportedWith(failure: Throwable, escapes: List<Throwable>): Throwable {
    val chain = causeChain(failure)
    val error = escapeError(escapes.filterNot { escape -> chain.any { it === escape } }) ?: return failure
    if (failure is CancellationException) {
        error.addSuppressed(failure)
        return error
    }
    chain.last().addSuppressed(error)
    return failure
}

/** [failure] and its causes in order, stopping at a throwable seen before. */
private fun causeChain(failure: Throwable): List<Throwable> {
    val chain = mutableListOf(failure)
    while (true) {
        val next = chain.last().cause ?: return chain
        if (chain.any { it === next }) return chain
        chain += next
    }
}

/** The error that reports [failures], or null when there are none: the first is its cause, the rest suppressed. */
@PublishedApi
internal fun escapeError(failures: List<Throwable>): AssertionError? = failures.firstOrNull()?.let { first ->
    AssertionError(
        "${failures.size} coroutine(s) on the test's own threads threw, and nothing else saw it: $failures",
        first,
    ).also { error -> failures.drop(1).forEach(error::addSuppressed) }
}

/**
 * This context without its [Job] or [CoroutineExceptionHandler], so a [RealThreadTestScope] can be
 * built from the context a test already runs in and keep its dispatcher:
 * `RealThreadTestScope(currentCoroutineContext().withoutJobOrHandler())`.
 *
 * Under `runTest`, including Ktor's `testApplication`, the context's handler is the `TestScope`'s.
 * A root scope that kept it would report a throw to the test only while the test runs. A throw that
 * lands after the test returns, from a coroutine still unwinding a `cancel`, fails the next
 * `runTest` in the JVM instead (#4423). The [RealThreadTestScope] keeps it.
 */
public fun CoroutineContext.withoutJobOrHandler(): CoroutineContext = minusKey(Job).minusKey(CoroutineExceptionHandler)
