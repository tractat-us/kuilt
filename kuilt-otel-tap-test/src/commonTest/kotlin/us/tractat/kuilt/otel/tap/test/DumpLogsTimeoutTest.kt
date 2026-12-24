package us.tractat.kuilt.otel.tap.test

import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import us.tractat.kuilt.otel.tap.LogTapClient
import us.tractat.kuilt.otel.tap.LogTapConfig
import us.tractat.kuilt.quilter.MonotonicMillis
import us.tractat.kuilt.quilter.QuilterConfig
import us.tractat.kuilt.test.FakeSeam
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** [dumpLogs] against a device that never connects, so its pull can only end by running out of time. */
class DumpLogsTimeoutTest {

    @Test
    fun aPullThatTimesOutIsReportedNotThrown() = runTest(StandardTestDispatcher()) {
        val lines = mutableListOf<String>()

        clientOfAnAbsentDevice(pullTimeout = 5.seconds).dumpLogs { lines += it }

        assertTrue(lines.single().startsWith("dumpLogs: could not pull device logs"), "reported: $lines")
    }

    @Test
    fun aCallersShorterTimeoutIsNotReportedAsAFailedPull() = runTest(StandardTestDispatcher()) {
        val lines = mutableListOf<String>()
        val client = clientOfAnAbsentDevice(pullTimeout = 5.seconds)

        assertFailsWith<TimeoutCancellationException> { withTimeout(1.seconds) { client.dumpLogs { lines += it } } }

        assertEquals(emptyList(), lines, "the pull did not fail, its caller left")
    }

    private fun TestScope.clientOfAnAbsentDevice(pullTimeout: Duration) = LogTapClient(
        FakeSeam(),
        backgroundScope,
        LogTapConfig(pullTimeout = pullTimeout, quilterConfig = QuilterConfig(expectVirtualTime = true)),
        clock = MonotonicMillis { testScheduler.currentTime },
        random = Random(1),
    )
}
