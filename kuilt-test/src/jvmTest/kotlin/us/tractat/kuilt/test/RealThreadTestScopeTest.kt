package us.tractat.kuilt.test

import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors
import kotlin.coroutines.ContinuationInterceptor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * A throw on a test's own pool fails that test and leaves the next `runTest` in the JVM alone.
 *
 * Each arm reads the next `runTest` itself, inside the arm, rather than leaving it to whichever
 * test the JVM runs next. So an arm that leaks catches its own leak, and one red here never turns
 * into a red somewhere else. Each arm runs a `runTest` first, because kotlinx-coroutines-test holds
 * an uncaught throw for the next `runTest` only once one has run in the JVM.
 */
class RealThreadTestScopeTest {

    /** The rig: a bare scope on a pool leaks its throw into the next `runTest`, which this scope exists to stop. */
    @Test
    fun aBareScopeOnAPoolFailsTheNextRunTestAndNotItself() = onAPool { pool ->
        runTest { }
        val boom = IllegalStateException("thrown on the test's own thread")
        val scope = CoroutineScope(SupervisorJob() + pool)
        try {
            runBlocking { scope.launch { throw boom }.join() }
        } finally {
            scope.cancel()
        }
        val next = nextRunTest()
        assertAll(
            // By name: the type is internal to kotlinx-coroutines-test.
            { assertEquals("UncaughtExceptionsBeforeTest", next?.let { it::class.simpleName }, "the next runTest failed instead: $next") },
            { assertEquals(listOf<Throwable>(boom), next?.suppressedExceptions, "and carried the throw") },
        )
    }

    @Test
    fun aThrowOnThePoolFailsTheTestThatThrewWhenTheScopeCloses() = onAPool { pool ->
        runTest { }
        val boom = IllegalStateException("thrown on the test's own thread")
        val closed = thrownBy {
            RealThreadTestScope(pool).use { scope ->
                runBlocking { scope.launch { throw boom }.join() }
            }
        }
        val next = nextRunTest()
        assertAll(
            { assertIs<AssertionError>(closed, "the scope's close failed the test that threw") },
            { assertSame(boom, closed?.cause, "with the throw as the cause") },
            { assertNull(next, "and the next runTest saw nothing") },
        )
    }

    @Test
    fun assertNoneEscapedReportsEveryThrowAndTheNextRunTestSeesNone() = onAPool { pool ->
        runTest { }
        val first = IllegalStateException("first")
        val second = IllegalArgumentException("second")
        val scope = RealThreadTestScope(pool)
        val reported = try {
            runBlocking {
                scope.launch { throw first }.join()
                scope.launch { throw second }.join()
            }
            thrownBy { scope.assertNoneEscaped() }
        } finally {
            scope.cancel()
        }
        val next = nextRunTest()
        assertAll(
            { assertEquals(listOf<Throwable>(first, second), scope.escaped, "both throws kept, in order") },
            { assertIs<AssertionError>(reported, "assertNoneEscaped failed") },
            { assertSame(first, reported?.cause, "the first is the cause") },
            { assertEquals(listOf<Throwable>(second), reported?.suppressedExceptions, "the rest ride on it") },
            { assertNull(next, "and the next runTest saw nothing") },
        )
    }

    @Test
    fun aBodyThatFailsKeepsItsOwnFailureWithTheEscapesSuppressedOnIt() = onAPool { pool ->
        runTest { }
        val boom = IllegalStateException("thrown on the test's own thread")
        val body = AssertionError("the body's own failure")
        val thrown = thrownBy {
            RealThreadTestScope(pool).use { scope ->
                runBlocking { scope.launch { throw boom }.join() }
                throw body
            }
        }
        val next = nextRunTest()
        assertAll(
            { assertSame(body, thrown, "the body's failure is what the test reports") },
            { assertSame(boom, thrown?.suppressedExceptions?.singleOrNull()?.cause, "with the escape on it") },
            { assertNull(next, "and the next runTest saw nothing") },
        )
    }

    @Test
    fun aScopeWithNothingThrownClosesQuietly() = onAPool { pool ->
        val scope = RealThreadTestScope(pool)
        runBlocking { scope.launch { }.join() }
        scope.close()
        assertAll(
            { assertEquals(emptyList(), scope.escaped) },
            { assertEquals(true, scope.job.isCancelled, "close cancelled the scope") },
        )
    }

    @Test
    fun aContextBringingItsOwnJobOrHandlerIsRefused() = onAPool { pool ->
        assertAll(
            { assertFailsWith<IllegalArgumentException> { RealThreadTestScope(pool + Job()) } },
            { assertFailsWith<IllegalArgumentException> { RealThreadTestScope(pool + CoroutineExceptionHandler { _, _ -> }) } },
        )
    }

    @Test
    fun closingAllCancelsEveryScopeAndFailsWithEveryEscapeWhenTheBodyReturns() = onAPool { pool ->
        runTest { }
        val first = IllegalStateException("first scope")
        val second = IllegalArgumentException("second scope")
        val a = RealThreadTestScope(pool)
        val b = RealThreadTestScope(pool)
        val thrown = thrownBy {
            closingAll(a, b) {
                runBlocking {
                    a.launch { throw first }.join()
                    b.launch { throw second }.join()
                }
            }
        }
        val next = nextRunTest()
        assertAll(
            { assertIs<AssertionError>(thrown, "the body returned, so the escapes are the failure") },
            { assertSame(first, thrown?.cause, "the first is the cause") },
            { assertEquals(listOf<Throwable>(second), thrown?.suppressedExceptions, "the other scope's rides on it") },
            { assertTrue(a.job.isCancelled && b.job.isCancelled, "both scopes were cancelled") },
            { assertNull(next, "and the next runTest saw nothing") },
        )
    }

    @Test
    fun closingAllKeepsTheBodysFailureWithEachScopesEscapesSuppressedOnIt() = onAPool { pool ->
        val boom = IllegalStateException("thrown on the test's own thread")
        val body = AssertionError("the body's own failure")
        val a = RealThreadTestScope(pool)
        val quiet = RealThreadTestScope(pool)
        val thrown = thrownBy {
            closingAll(a, quiet) {
                runBlocking { a.launch { throw boom }.join() }
                throw body
            }
        }
        assertAll(
            { assertSame(body, thrown, "the body's failure is what the test reports") },
            { assertSame(boom, thrown?.suppressedExceptions?.singleOrNull()?.cause, "with the escape on it, once") },
            { assertTrue(a.job.isCancelled && quiet.job.isCancelled, "both scopes were cancelled") },
        )
    }

    /**
     * The shape that matters in a hub test: a coroutine on the scope throws, so the test times out.
     * The `TimeoutCancellationException` that leaves `runTest` is a copy made at a coroutine boundary,
     * so the escape has to be on the original, its cause, to reach the report.
     */
    @Test
    fun aTimeoutThatLeavesRunTestCarriesTheEscapeInItsCauseChain() = onAPool { pool ->
        val boom = IllegalStateException("the accept loop threw")
        val scope = RealThreadTestScope(pool)
        val thrown = thrownBy {
            runTest {
                // A second boundary, as Ktor's testApplication has: it is where the copy is made again.
                withContext(pool) {
                    closingAll(scope) {
                        scope.launch { throw boom }.join()
                        withTimeout(10) { awaitCancellation() }
                    }
                }
            }
        }
        val chain = generateSequence(thrown) { it.cause }.toList()
        assertAll(
            { assertIs<TimeoutCancellationException>(thrown, "rig: the test timed out") },
            {
                assertSame(
                    boom,
                    chain.flatMap { it.suppressedExceptions }.singleOrNull()?.cause,
                    "the escape rides once on the timeout's cause chain: $chain",
                )
            },
        )
    }

    @Test
    fun closeAfterAFailureThrowsNothingAndPutsTheEscapesOnIt() = onAPool { pool ->
        val boom = IllegalStateException("thrown on the test's own thread")
        val body = AssertionError("the body's own failure")
        val scope = RealThreadTestScope(pool)
        runBlocking { scope.launch { throw boom }.join() }
        val thrown = thrownBy { scope.closeAfter(body) }
        assertAll(
            { assertNull(thrown, "closeAfter a failure throws nothing") },
            { assertSame(boom, body.suppressedExceptions.singleOrNull()?.cause, "the escape rides on the body's failure") },
            { assertTrue(scope.job.isCancelled, "the scope was cancelled") },
            { assertIs<AssertionError>(thrownBy { scope.closeAfter(null) }, "closeAfter a body that returned is close") },
        )
    }

    @Test
    fun withoutJobOrHandlerKeepsTheDispatcherAndDropsTheJobAndHandler() = onAPool { pool ->
        val name = CoroutineName("kept")
        val context = pool + name + Job() + CoroutineExceptionHandler { _, _ -> }
        val stripped = context.withoutJobOrHandler()
        assertAll(
            { assertNull(stripped[Job], "the job is gone") },
            { assertNull(stripped[CoroutineExceptionHandler], "the handler is gone") },
            { assertSame(pool, stripped[ContinuationInterceptor], "the dispatcher stays") },
            { assertSame(name, stripped[CoroutineName], "and so does the rest") },
            { RealThreadTestScope(stripped).close() },
        )
    }

    private fun onAPool(body: (ExecutorCoroutineDispatcher) -> Unit) =
        Executors.newSingleThreadExecutor { r -> Thread(r, "real-thread-test-scope").apply { isDaemon = true } }
            .asCoroutineDispatcher()
            .use(body)

    /** What the next `runTest` threw before running anything, or null. */
    private fun nextRunTest(): Throwable? = thrownBy { runTest { } }

    /**
     * What [block] threw, or null. Each arm records its outcomes this way and reads [nextRunTest]
     * before it asserts anything, so a failed assertion cannot skip the read and leave a leak queued
     * for the arm that runs after it.
     */
    private fun thrownBy(block: () -> Unit): Throwable? = try {
        block()
        null
    } catch (failure: Throwable) {
        failure
    }
}
