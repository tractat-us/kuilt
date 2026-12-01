package us.tractat.kuilt.otel.tap

import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.multipeer.MultipeerPeerLinkFactory
import us.tractat.kuilt.otel.WarpLogRecordExporter
import us.tractat.kuilt.otel.WarpMetricExporter
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertRealTimeCheckNames
import kotlin.test.Test

/**
 * The two Multipeer installers name themselves, not the `installLogTap`/`installMetricTap` they
 * delegate to, when left on their real-time defaults under a `TestDispatcher` (#3890). The
 * check fires before the factory weaves anything, so no Multipeer session is opened.
 */
class MultipeerTapRealTimeEntryPointTest {

    private fun factory() = MultipeerPeerLinkFactory(displayName = "iphone", serviceType = "kuilt-tap")

    @Test
    fun installMultipeerLogTapNamesItselfAndItsParameters() =
        runTest(UnconfinedTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val exporter = WarpLogRecordExporter(replica = ReplicaId("device"), store = InMemoryDurableStore())
            assertRealTimeCheckNames("installMultipeerLogTap", "clock", "random") {
                installMultipeerLogTap(factory(), exporter, backgroundScope)
            }
        }

    @Test
    fun installMultipeerMetricTapNamesItselfAndItsParameters() =
        runTest(UnconfinedTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val exporter = WarpMetricExporter(replica = ReplicaId("device"), store = InMemoryDurableStore())
            assertRealTimeCheckNames("installMultipeerMetricTap", "clock", "random") {
                installMultipeerMetricTap(factory(), exporter, backgroundScope)
            }
        }
}
