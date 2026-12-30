package us.tractat.kuilt.nw

import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: a real Network.framework link through the dylib, which no virtual clock can drive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import us.tractat.kuilt.conformance.CancelledCallerFixture
import us.tractat.kuilt.conformance.ConnectionSendConformanceSuite
import us.tractat.kuilt.conformance.StalledLinkFixture
import us.tractat.kuilt.core.fabric.Connection
import kotlin.test.AfterTest
import kotlin.time.Duration.Companion.seconds

/** [ConnectionSendConformanceSuite] over [BridgeNwApi] and the real dylib. Skipped off macOS, like the module's other tests of it. */
abstract class BridgeNwConnectionSendConformanceRig : ConnectionSendConformanceSuite() {
    internal val bridged = BridgeToAPeerThatReadsNothing()

    @AfterTest
    fun tearDown() = bridged.close()

    internal suspend fun link(): NwConnection = bridged.link().let { (api, id) -> NwConnection(id, api, api.connectionStates) }

    override suspend fun stalledLink(): StalledLinkFixture = StalledLinkFixture.Waits(link())

    override fun cancelledCaller(): CancelledCallerFixture = CancelledCallerFixture.Observes
}

class BridgeNwLocalCloseSendConformanceTest : BridgeNwConnectionSendConformanceRig() {
    override suspend fun deadLink(): Connection = link().also { it.close() }
}

class BridgeNwRemoteCloseSendConformanceTest : BridgeNwConnectionSendConformanceRig() {
    override suspend fun deadLink(): Connection {
        val (api, id) = bridged.link()
        bridged.endThePeer()
        withContext(Dispatchers.Default) { withTimeout(10.seconds) { api.connectionStates.first { it[id] is NwConnState.Closed } } }
        return NwConnection(id, api, api.connectionStates)
    }
}
