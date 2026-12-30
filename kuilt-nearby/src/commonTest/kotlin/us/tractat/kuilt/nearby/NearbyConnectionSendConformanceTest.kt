package us.tractat.kuilt.nearby

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import us.tractat.kuilt.conformance.CancelledCallerFixture
import us.tractat.kuilt.conformance.ConnectionSendConformanceSuite
import us.tractat.kuilt.conformance.StalledLinkFixture
import us.tractat.kuilt.core.fabric.Connection

/**
 * [ConnectionSendConformanceSuite] for a Nearby link: one binding for each way in which it can die.
 *
 * Only two phones have the real radio, so this one is a fake. It holds what [NearbyConnection] makes of what the radio says, and not what the
 * radio says.
 */
abstract class NearbyConnectionSendConformanceRig : ConnectionSendConformanceSuite() {
    internal val api = NearbyConnectionTest.OneEndpointApi()
    internal val link = NearbyConnection("ep-far", api)

    override fun cancelledCaller(): CancelledCallerFixture = CancelledCallerFixture.Observes

    /** A radio that has no room for the payload, and does not answer a disconnect either. */
    override suspend fun stalledLink(): StalledLinkFixture {
        api.onSend = { awaitCancellation() }
        return StalledLinkFixture.Waits(link)
    }
}

class NearbyLocalCloseSendConformanceTest : NearbyConnectionSendConformanceRig() {
    override suspend fun deadLink(): Connection = link.also { it.close() }
}

class NearbyEndpointGoneSendConformanceTest : NearbyConnectionSendConformanceRig() {
    override suspend fun deadLink(): Connection = link.also { it.gone() }
}

/** The radio reports the end of a link by cancelling what it was asked to do. */
class NearbyRadioCancelsSendConformanceTest : NearbyConnectionSendConformanceRig() {
    override suspend fun deadLink(): Connection {
        api.onSend = { throw CancellationException("the radio's own") }
        return link
    }
}
