package us.tractat.kuilt.nw

import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: real Bonjour; Network.framework reports on its own queue in real time, so there is no virtual-time option here
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import us.tractat.kuilt.core.freshPeerId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/**
 * [appleNwDiscoverySource] over real Bonjour on one machine (#4355): a peer is found under its TXT id,
 * by a browser holding a key the peer does not share, and its goodbye is reported under the same id.
 *
 * It sends multicast, so it is left out of every normal run. Opt in with `-Pnw.realnet.tests=true`;
 * without the flag it is absent from the results, not skipped.
 */
class NwDiscoverySourceRealnetTest {

    @Test
    fun aRealPeerIsFoundAndDepartsUnderItsOwnId() = runBlocking(Dispatchers.Default) {
        val peerId = freshPeerId().value
        val peer = RealNwApi(NwPsk.derive("a key the browser never learns", SERVICE_TYPE))
        val source = appleNwDiscoverySource(SERVICE_TYPE)
        try {
            withTimeout(HARNESS_TIMEOUT) {
                // Collected alone from here on: nothing is watching discoveries() when the peer leaves.
                val departed = async { source.departures().first { it == peerId } }
                peer.startListening(peerId, SERVICE_TYPE)
                assertEquals(
                    NwPeerTag(peerKey = peerId, sessionName = peerId),
                    source.discoveries().first { it.peerKey == peerId },
                )
                delay(SETTLE) // the departures browser is a separate one, so let it see the peer too
                peer.stopListening()
                assertEquals(peerId, departed.await())
            }
        } finally {
            peer.stopListening()
        }
    }

    private companion object {
        const val SERVICE_TYPE = "_kuilt4355._tcp"
        val HARNESS_TIMEOUT = 30.seconds
        val SETTLE = 2.seconds
    }
}
