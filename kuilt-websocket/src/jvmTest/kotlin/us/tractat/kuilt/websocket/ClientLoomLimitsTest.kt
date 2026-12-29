package us.tractat.kuilt.websocket

import io.ktor.client.HttpClient
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.fabric.MeshLimits
import us.tractat.kuilt.core.fabric.hubMesh
import us.tractat.kuilt.test.RealThreadTestScope
import us.tractat.kuilt.test.closingAll
import us.tractat.kuilt.test.fabric.HoldableConnection
import us.tractat.kuilt.test.withoutJobOrHandler
import kotlin.coroutines.ContinuationInterceptor
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets

/** The looms of a hub's clients hold to the [MeshLimits] that the app gave them (#4572). */
class ClientLoomLimitsTest {
    @Test
    fun aKtorMeshClientLoomLetsAHubThatHasStoppedGoAfterItsOwnBound() =
        aHubThatHasStoppedIsLetGo { http, dispatcher -> KtorMeshClientLoom(http, dispatcher, CLIENT, limits = SHORT) }

    @Test
    fun aKtorHubLinkLoomLetsAHubThatHasStoppedGoAfterItsOwnBound() =
        aHubThatHasStoppedIsLetGo { http, dispatcher -> KtorHubLinkLoom(http, dispatcher, { HubDialContext(WebSocketDialContext(), CLIENT) }, limits = SHORT) }

    private fun aHubThatHasStoppedIsLetGo(loomOver: (HttpClient, CoroutineDispatcher) -> Loom) = testApplication {
        val dispatcher = currentCoroutineContext()[ContinuationInterceptor] as CoroutineDispatcher
        val source = KtorConnectionSource(application, "/hub")
        val hub = hubMesh(HUB, emptyList(), dispatcher, Random(1))
        val pumpScope = RealThreadTestScope(currentCoroutineContext().withoutJobOrHandler())
        lateinit var hubEnd: HoldableConnection
        pumpScope.launch { hub.addLink(HoldableConnection(source.accept()).also { hubEnd = it }) }
        val loom = loomOver(createClient { install(ClientWebSockets) }, dispatcher)
        closingAll(pumpScope) {
            val spoke = loom.weave(Rendezvous.Existing(WebSocketAdvertisement(url = "/hub", serverPeerId = HUB, sessionName = "client")))
            withTimeout(5.seconds) { hub.peers.first { CLIENT in it } }
            // The hub's reports do not get out, so its client hears of nothing that it read.
            hubEnd.hold()
            spoke.broadcast(byteArrayOf(1))
            // The default is 10 s.
            assertIs<SeamState.Torn>(withTimeout(6.seconds) { spoke.state.first { it is SeamState.Torn } })
            hub.close()
        }
    }

    private companion object {
        val HUB = PeerId("hub")
        val CLIENT = PeerId("client")
        val SHORT = MeshLimits(stallBound = 1.seconds)
    }
}
