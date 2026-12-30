package us.tractat.kuilt.nw

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import us.tractat.kuilt.conformance.CancelledCallerFixture
import us.tractat.kuilt.conformance.ConnectionSendConformanceSuite
import us.tractat.kuilt.conformance.StalledLinkFixture
import us.tractat.kuilt.core.fabric.Connection

/**
 * [ConnectionSendConformanceSuite] for an nw link over a binding that does what [NwApi] promises. It runs on every target. The bindings
 * themselves are held to it where they run: `RealNwConnectionSendConformanceRig` on Apple, and `BridgeNwConnectionSendConformanceRig` on a Mac's JVM.
 */
abstract class NwConnectionSendConformanceRig : ConnectionSendConformanceSuite() {
    internal val api = OneConnectionApi()
    internal val link = NwConnection(NwConnectionId("c1"), api, api.connectionStates)

    override suspend fun stalledLink(): StalledLinkFixture {
        val ended = CompletableDeferred<Unit>()
        api.onSend = { ended.await() }
        api.onDisconnect = { ended.completeExceptionally(NwSendFailedException("closed during a send")) }
        return StalledLinkFixture.Waits(link)
    }
}

/** What every binding does with a connection that it knows to be closed. */
class NwRefusedSendConformanceTest : NwConnectionSendConformanceRig() {
    override suspend fun deadLink(): Connection {
        api.onSend = { throw NwSendFailedException("no live connection") }
        return link
    }

    override fun cancelledCaller(): CancelledCallerFixture = REFUSED_AT_ONCE
}

/** A binding whose own scope has ended. */
class NwBindingCancelsSendConformanceTest : NwConnectionSendConformanceRig() {
    override suspend fun deadLink(): Connection {
        api.onSend = { throw CancellationException("the binding's own") }
        return link
    }

    override fun cancelledCaller(): CancelledCallerFixture = CancelledCallerFixture.Observes
}

internal val REFUSED_AT_ONCE: CancelledCallerFixture =
    CancelledCallerFixture.NeverChecks("the binding refuses a send on a closed connection at once, before anything could wait")
