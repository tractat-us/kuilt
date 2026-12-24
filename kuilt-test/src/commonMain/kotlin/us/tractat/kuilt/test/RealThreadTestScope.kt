package us.tractat.kuilt.test

import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.update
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
     * returned when it is null. After a body that returned this is [close]. After one that failed it
     * throws nothing, and the escapes ride on [failure] as suppressed, so a `finally` can call it
     * without hiding the body's own failure.
     *
     * They go on the last throwable in [failure]'s cause chain, which is [failure] itself when it has
     * no cause. A failure that crosses a coroutine boundary on its way out of the test, such as the
     * `TimeoutCancellationException` a `withTimeout` throws, is replaced there by a copy whose cause
     * is the throwable it was copied from. Something suppressed on the copy we caught would be lost,
     * and on that original it is still printed (#4423).
     */
    public fun closeAfter(failure: Throwable?) {
        job.cancel()
        if (failure == null) assertNoneEscaped() else escapeError(escaped)?.let(rootCause(failure)::addSuppressed)
    }
}

/**
 * Runs [block], then cancels every one of [scopes] and reports what their coroutines threw. All are
 * cancelled before any is checked, so one scope's throw cannot leave another running. When [block]
 * returns, the escapes are this call's failure. When it fails, its own failure is what the test
 * reports, and the escapes ride on it as suppressed, where [RealThreadTestScope.closeAfter] puts
 * them. A timeout is a failure too, so a test that times out because a coroutine on a scope threw
 * reports that throw with it.
 */
public inline fun <R> closingAll(vararg scopes: RealThreadTestScope, block: () -> R): R {
    val result = try {
        block()
    } catch (failure: Throwable) {
        scopes.forEach { it.job.cancel() }
        scopes.forEach { it.closeAfter(failure) }
        throw failure
    }
    scopes.forEach { it.job.cancel() }
    escapeError(scopes.flatMap { it.escaped })?.let { throw it }
    return result
}

/** The last throwable in [failure]'s cause chain, stopping at a throwable seen before. */
private fun rootCause(failure: Throwable): Throwable {
    val seen = mutableSetOf(failure)
    var root = failure
    while (true) {
        val next = root.cause ?: return root
        if (!seen.add(next)) return root
        root = next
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
