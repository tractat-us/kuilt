package us.tractat.kuilt.webrtc

import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import us.tractat.kuilt.core.ChosenHostId
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.webrtc.internal.HandshakeRunner
import us.tractat.kuilt.webrtc.internal.RtcPeerConnectionFacade
import us.tractat.kuilt.webrtc.internal.RtcPeerConnectionFacadeFactory

// not wire vectors: frames for a far end, whose bytes are vectors in LinkWireVectorsTest

internal val HOST_AS_ANN: Rendezvous =
    Rendezvous.New(Pattern("ann"), ChosenHostId(PeerId("ann"), ChosenHostId.OldClients.TellNothing))

/** Bob's `Hello`, which offers PACED, and then his `Open`, with a window of 65,536 and frames of up to 16 MiB. As hex written by hand. */
internal val BOBS_HELLO: ByteArray = "6b75696c0100010003626f62".hexToByteArray()
internal val BOBS_OPEN: ByteArray = "110001000001000000".hexToByteArray()

/** The `Hello` of a Bob who offers nothing. No `Open` follows it. */
internal val PLAIN_BOBS_HELLO: ByteArray = "6b75696c0100000003626f62".hexToByteArray()

/** Bob's `Report` that he has taken one piece. */
internal val BOBS_FIRST_REPORT: ByteArray = "130000000000000001".hexToByteArray()

/** Ann hosts through a [WebRTCPeerLinkFactory]. The far end is a bare data channel, and the test says what comes down it. */
internal class RawFarEnd(val weaving: Deferred<Result<Seam>>, val far: RtcPeerConnectionFacade, val ann: PairedFacadeFactory) {
    /** Go through the greeting as Bob. */
    suspend fun greetAsBob(): Seam {
        far.sendBytes(BOBS_HELLO)
        far.sendBytes(BOBS_OPEN)
        return weaving.await().getOrThrow()
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal suspend fun TestScope.rawFarEnd(wrap: (RtcPeerConnectionFacade) -> RtcPeerConnectionFacade = { it }): RawFarEnd {
    val (annsFacades, farFacades) = PairedFacadeFactory.pair()
    val (annsSignals, farSignals) = PairedSignalingChannels.pair()
    val facades = object : RtcPeerConnectionFacadeFactory {
        override fun create(iceConfig: IceConfig, hostInitiated: Boolean) = wrap(annsFacades.create(iceConfig, hostInitiated))
    }
    val factory = WebRTCPeerLinkFactory(annsSignals, "room", IceConfig.NoServers, facades)
    val weaving = backgroundScope.async {
        runCatchingCancellable { factory.weave(HOST_AS_ANN) }
    }
    val far = farFacades.create(IceConfig.NoServers, hostInitiated = false)
    HandshakeRunner.runJoiner(far, farSignals.open("room"))
    runCurrent()
    return RawFarEnd(weaving, far, annsFacades)
}
