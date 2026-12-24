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
 * test with a `finally` cancels the scope there and calls [assertNoneEscaped] in its own assertions.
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
        val failures = escaped
        if (failures.isEmpty()) return
        throw AssertionError(
            "${failures.size} coroutine(s) on the test's own threads threw, and nothing else saw it: $failures",
            failures.first(),
        ).also { error -> failures.drop(1).forEach(error::addSuppressed) }
    }

    /** Cancels the scope, without waiting for it, and then [assertNoneEscaped]. */
    override fun close() {
        job.cancel()
        assertNoneEscaped()
    }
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
