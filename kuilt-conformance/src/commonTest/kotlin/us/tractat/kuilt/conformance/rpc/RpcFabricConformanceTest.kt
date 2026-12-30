package us.tractat.kuilt.conformance.rpc

import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import us.tractat.kuilt.conformance.CancelledCallerFixture
import us.tractat.kuilt.conformance.CapabilityGaps
import us.tractat.kuilt.conformance.ConnectionSendConformanceSuite
import us.tractat.kuilt.conformance.FlushFixture
import us.tractat.kuilt.conformance.JoinerRosterOrigin
import us.tractat.kuilt.conformance.SeamConformanceSuite
import us.tractat.kuilt.conformance.StalledLinkFixture
import us.tractat.kuilt.core.CoreInternalApi
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Tag
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.core.fabric.Connection
import us.tractat.kuilt.core.fabric.LinkFeatures
import us.tractat.kuilt.core.fabric.LinkSettings
import us.tractat.kuilt.core.fabric.Paced

abstract class RpcFabricConformance(private val host: LinkSettings, private val joiner: LinkSettings) : SeamConformanceSuite() {
    private val server = RpcServer("office")

    override fun newLoomPair(): Pair<Loom, Loom> = error("this harness needs the test's clock")

    override fun newLoomPair(testScope: TestScope): Pair<Loom, Loom> {
        val dispatcher = StandardTestDispatcher(testScope.testScheduler)
        return RpcLoom(PeerId("host"), dispatcher, server, host).saying(host) to
            RpcLoom(PeerId("joiner"), dispatcher, settings = joiner).saying(joiner)
    }

    override fun joinTag(): Tag = RpcAddress(server)

    override fun joinerRosterOrigin(): JoinerRosterOrigin =
        JoinerRosterOrigin.TheJoinPath("the greeting: the joiner reads the host's id off the wire before its seam is made")

    override fun flushFixture(): FlushFixture =
        if (host === PACED && joiner === PACED) {
            FlushFixture.CannotHold("the RPC library has no hook that would stop a send halfway")
        } else {
            FlushFixture.Unsupported(CapabilityGaps.FLUSH)
        }

    override fun payloadBudgetGap(): String? = null
}

class RpcFabricConformanceTest : RpcFabricConformance(PACED, PACED)
class RpcFabricOnlyTheHostPacesConformanceTest : RpcFabricConformance(PACED, PLAIN)
class RpcFabricOnlyTheJoinerPacesConformanceTest : RpcFabricConformance(PLAIN, PACED)

private val PACED = LinkSettings()

@OptIn(CoreInternalApi::class)
private val PLAIN = LinkSettings().without(Paced)

/** An end whose feature is off must not promise it. */
private fun RpcLoom.saying(settings: LinkSettings): Loom = if (settings === PACED) this else PlainLoom(this)

private class PlainLoom(private val loom: Loom) : Loom by loom {
    override fun capability(): TransportCapability = loom.capability().copy(features = LinkFeatures.none("switched off"))
}

private suspend fun toAnEndThatNeverReads(): StalledLinkFixture = StalledLinkFixture.Waits(RpcConnection(RpcServer("office").connect()))

class RpcLocalCloseSendConformanceTest : ConnectionSendConformanceSuite() {
    override suspend fun deadLink(): Connection = RpcConnection(RpcServer("office").connect()).also { it.close() }

    override fun cancelledCaller(): CancelledCallerFixture = CancelledCallerFixture.Observes

    override suspend fun stalledLink(): StalledLinkFixture = toAnEndThatNeverReads()
}

class RpcRemoteCloseSendConformanceTest : ConnectionSendConformanceSuite() {
    override suspend fun deadLink(): Connection {
        val server = RpcServer("office")
        return RpcConnection(server.connect()).also { server.accept().close() }
    }

    override fun cancelledCaller(): CancelledCallerFixture = CancelledCallerFixture.Observes

    override suspend fun stalledLink(): StalledLinkFixture = toAnEndThatNeverReads()
}
