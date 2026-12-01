package us.tractat.kuilt.otel.tap

import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.otel.WarpLogRecordExporter
import us.tractat.kuilt.otel.WarpMetricExporter
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertRealTimeCheckNames
import kotlin.test.Test

/**
 * Under a `TestDispatcher`, every tap entry point left on its real-time defaults throws naming
 * itself and its own parameters rather than the `Quilter` it builds (#3890). The parameters share
 * the Quilter's names here, so these pin the entry point, not the words.
 *
 * The two Multipeer installers are covered the same way in `appleTest`.
 */
class TapRealTimeEntryPointTest {

    private fun logExporter(): WarpLogRecordExporter =
        WarpLogRecordExporter(replica = ReplicaId("device"), store = InMemoryDurableStore())

    private fun metricExporter(): WarpMetricExporter =
        WarpMetricExporter(replica = ReplicaId("device"), store = InMemoryDurableStore())

    @Test
    fun installLogTapNamesItselfAndItsParameters() =
        runTest(UnconfinedTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            assertRealTimeCheckNames("installLogTap", "clock", "random") {
                installLogTap(InMemoryLoom(), logExporter(), backgroundScope)
            }
        }

    @Test
    fun installLogTapJoiningNamesItselfAndItsParameters() =
        runTest(UnconfinedTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            assertRealTimeCheckNames("installLogTapJoining", "clock", "random") {
                installLogTapJoining(InMemoryLoom(), logExporter(), backgroundScope, InMemoryTag("puller"))
            }
        }

    @Test
    fun installMetricTapNamesItselfAndItsParameters() =
        runTest(UnconfinedTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            assertRealTimeCheckNames("installMetricTap", "clock", "random") {
                installMetricTap(InMemoryLoom(), metricExporter(), backgroundScope)
            }
        }

    @Test
    fun installMetricTapJoiningNamesItselfAndItsParameters() =
        runTest(UnconfinedTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            assertRealTimeCheckNames("installMetricTapJoining", "clock", "random") {
                installMetricTapJoining(InMemoryLoom(), metricExporter(), backgroundScope, InMemoryTag("puller"))
            }
        }

    @Test
    fun logTapClientNamesItselfAndItsParameters() =
        runTest(UnconfinedTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val seam = InMemoryLoom().join(InMemoryTag("device"))
            assertRealTimeCheckNames("LogTapClient", "clock", "random") {
                LogTapClient(seam, backgroundScope)
            }
        }

    @Test
    fun metricTapClientNamesItselfAndItsParameters() =
        runTest(UnconfinedTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val seam = InMemoryLoom().join(InMemoryTag("device"))
            assertRealTimeCheckNames("MetricTapClient", "clock", "random") {
                MetricTapClient(seam, backgroundScope)
            }
        }
}

