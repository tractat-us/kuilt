package us.tractat.kuilt.test

import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

/**
 * [runConcurrencyStress] reports a hang only when its OWN cap ran out (#4406).
 *
 * A body's own `withTimeout` throws a `TimeoutCancellationException` while the harness's job is still
 * active, so an `ensureActive()` in a by-type clause lets it through and the harness reported it as
 * "HUNG past cap" with a full dump. That timeout is the body's failure, and it propagates as itself.
 */
class ConcurrencyStressHarnessTest {

    @Test
    fun aTimeoutInsideTheBodyIsTheBodysOwnFailure() {
        assertFailsWith<TimeoutCancellationException> {
            runConcurrencyStress(cap = 1.minutes) { withTimeout(50.milliseconds) { awaitCancellation() } }
        }
    }

    @Test
    fun aBodyThatOutlivesTheCapIsReportedAsAHang() {
        val hang = assertFailsWith<AssertionError> {
            runConcurrencyStress(cap = 100.milliseconds) { awaitCancellation() }
        }
        assertContains(hang.message.orEmpty(), "concurrency stress HUNG")
    }
}
