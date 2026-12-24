package us.tractat.kuilt.test

import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import us.tractat.kuilt.core.PeerId
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.seconds

/** [assertAbortsOnMidHandshakeCollapse] over an establishment that hangs, the case it exists to report. */
class MidHandshakeCollapseTest {

    @Test
    fun anEstablishmentThatHangsIsAnAssertionError() = runTest(StandardTestDispatcher()) {
        assertFailsWith<AssertionError> { assertHangAborts() }
    }

    @Test
    fun aCallersShorterTimeoutIsNotReportedAsAHang() = runTest(StandardTestDispatcher()) {
        assertFailsWith<TimeoutCancellationException> { withTimeout(1.seconds) { assertHangAborts() } }
    }

    /**
     * An establishment whose own `withTimeout` runs out has thrown, not hung (#4406). The driver used
     * to rethrow that `TimeoutCancellationException` as if it were its own cancellation, so the
     * outcome was never recorded and the helper waited out its bound and reported a hang.
     */
    @Test
    fun anEstablishmentThatLeaksItsOwnTimeoutIsReportedAsThrowingIt() = runTest(StandardTestDispatcher()) {
        val failure = assertFailsWith<AssertionError> {
            assertAborts { withTimeout(1.seconds) { awaitCancellation() } }
        }
        assertContains(failure.message.orEmpty(), "threw TimeoutCancellationException")
    }

    private suspend fun TestScope.assertHangAborts() = assertAborts { awaitCancellation() }

    private suspend fun TestScope.assertAborts(establish: suspend () -> Unit) {
        val other = PeerId("other")
        val seam = FakeSeam().apply { addPeer(other) }
        assertAbortsOnMidHandshakeCollapse<IllegalStateException>(seam, other, timeout = 5.seconds) { establish() }
    }
}
