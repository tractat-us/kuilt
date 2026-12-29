package us.tractat.kuilt.websocket

import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.ContinuationInterceptor
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime
import us.tractat.kuilt.core.MuxServerLoom
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.RoomAuthorizer
import us.tractat.kuilt.core.fabric.LinkNotOpenedException
import us.tractat.kuilt.test.RealThreadTestScope
import us.tractat.kuilt.test.closingAll
import us.tractat.kuilt.test.withoutJobOrHandler
import kotlin.random.Random

/**
 * [KtorMeshClientLoom] is let in by a **real** [MuxServerLoom] hub, and sees it. A [KtorClientLoom] is not. A hub's
 * links need more than a session of two offers, so the hub refuses it and its weave throws at once. It used to hang.
 */
class KtorMeshClientLoomHubAdmitTest {

    private val hubId = PeerId("server")
    private val clientId = PeerId("client")
    private val advertisement = WebSocketAdvertisement(url = "/hub", serverPeerId = hubId, sessionName = "client")

    @Test
    fun meshClientLoomAdmitsAgainstMuxServerLoomHub() =
        testApplication {
            val dispatcher = currentCoroutineContext()[ContinuationInterceptor] as CoroutineDispatcher
            val hubScope = hub(dispatcher)
            val httpClient = createClient { install(ClientWebSockets) }
            val loom = KtorMeshClientLoom(
                httpClient = httpClient,
                dispatcher = dispatcher,
                selfPeerId = clientId,
                random = Random(42L),
            )

            closingAll(hubScope) {
                val seam = loom.weave(Rendezvous.Existing(advertisement))

                // The load-bearing assertion: admit completed against the MuxServerLoom hub.
                withTimeout(5_000) { seam.peers.first { hubId in it } }

                assertTrue(
                    hubId in seam.peers.value,
                    "mesh spoke should see the MuxServerLoom hub ($hubId) after the greeting",
                )
                assertTrue(
                    clientId in seam.peers.value,
                    "mesh spoke should always include its own id ($clientId)",
                )
            }
        }

    @Test
    fun aClientForASessionOfTwoIsRefusedByAHub() =
        testApplication {
            val dispatcher = currentCoroutineContext()[ContinuationInterceptor] as CoroutineDispatcher
            val loom = KtorClientLoom(createClient { install(ClientWebSockets) }, dispatcher, clientId)
            closingAll(hub(dispatcher)) {
                val took = measureTime { assertFailsWith<LinkNotOpenedException> { loom.join(advertisement) } }
                assertTrue(took < 5.seconds, "the hub said no, and nobody waited out the greeting's 10 s: $took")
            }
        }

    /** The hub's accept pump runs for ever, so it gets a scope that the test cancels. */
    private suspend fun ApplicationTestBuilder.hub(dispatcher: CoroutineDispatcher): RealThreadTestScope {
        val hubScope = RealThreadTestScope(currentCoroutineContext().withoutJobOrHandler())
        MuxServerLoom(
            source = KtorConnectionSource(application, "/hub"),
            scope = hubScope,
            selfId = hubId,
            authorizer = RoomAuthorizer.AllowAll,
            dispatcher = dispatcher,
            random = Random(1234L),
        )
        return hubScope
    }
}
