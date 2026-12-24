package us.tractat.kuilt.test

import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import us.tractat.kuilt.core.PeerId
import kotlin.test.Test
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

    private suspend fun TestScope.assertHangAborts() {
        val other = PeerId("other")
        val seam = FakeSeam().apply { addPeer(other) }
        assertAbortsOnMidHandshakeCollapse<IllegalStateException>(seam, other, timeout = 5.seconds) { awaitCancellation() }
    }
}
