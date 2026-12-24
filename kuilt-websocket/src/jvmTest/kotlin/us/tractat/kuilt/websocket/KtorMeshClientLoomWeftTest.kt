package us.tractat.kuilt.websocket

import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import us.tractat.kuilt.core.CloseReason
import us.tractat.kuilt.core.MuxServerLoom
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.RoomAuthorizer
import us.tractat.kuilt.test.RealThreadTestScope
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.withoutJobOrHandler
import kotlin.coroutines.ContinuationInterceptor
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * [KtorMeshClientLoom]'s `weft` (#3778), against a real [MuxServerLoom] hub: invoked fresh on every
 * dial, its query params and headers reach the upgrade, and a `peer` key in it never overrides the
 * fabric identity. The mirror of [KtorClientLoomWeftTest] for the mesh spoke.
 */
class KtorMeshClientLoomWeftTest {
    @Test
    fun weftIsInvokedFreshOnEveryDialAndReachesTheUpgrade() =
        testApplication {
            val dispatcher = currentCoroutineContext()[ContinuationInterceptor] as CoroutineDispatcher
            val seen = mutableListOf<Triple<String?, String?, String?>>()
            val source = KtorConnectionSource(application, "/hub", principalExtractor = { call ->
                val query = call.request.queryParameters
                seen += Triple(query["ticket"], call.request.headers["X-Trace"], query["peer"])
                null
            })
            val hubId = PeerId("server")
            val hubScope = RealThreadTestScope(currentCoroutineContext().withoutJobOrHandler())
            MuxServerLoom(
                source = source,
                scope = hubScope,
                selfId = hubId,
                authorizer = RoomAuthorizer.AllowAll,
                dispatcher = dispatcher,
                random = Random(1234L),
            )
            var dials = 0
            val loom = KtorMeshClientLoom(
                httpClient = createClient { install(ClientWebSockets) },
                dispatcher = dispatcher,
                selfPeerId = PeerId("client"),
                random = Random(42L),
                weft = {
                    dials++
                    WebSocketDialContext(
                        queryParams = mapOf("ticket" to "ticket $dials&", "peer" to "attacker"),
                        headers = mapOf("X-Trace" to "trace-$dials"),
                    )
                },
            )
            val advertisement = WebSocketAdvertisement(url = "/hub", serverPeerId = hubId, sessionName = "client")

            try {
                repeat(2) {
                    val seam = loom.weave(Rendezvous.Existing(advertisement))
                    withTimeout(5_000) { seam.peers.first { hubId in it } }
                    seam.close(CloseReason.Normal)
                }

                assertAll(
                    { assertEquals(2, dials, "the weft runs once per dial, the redial included") },
                    {
                        assertEquals(
                            listOf<Triple<String?, String?, String?>>(
                                Triple("ticket 1&", "trace-1", "client"),
                                Triple("ticket 2&", "trace-2", "client"),
                            ),
                            seen,
                            "each upgrade carries its own dial's query and header, and the fabric identity",
                        )
                    },
                )
                hubScope.assertNoneEscaped()
            } finally {
                hubScope.cancel()
            }
        }
}
