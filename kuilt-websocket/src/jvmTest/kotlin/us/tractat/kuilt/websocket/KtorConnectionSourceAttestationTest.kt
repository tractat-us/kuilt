package us.tractat.kuilt.websocket

import io.ktor.client.plugins.defaultRequest
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets
import io.ktor.client.request.header
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Principal
import us.tractat.kuilt.core.PrincipalAttested
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.fabric.hubMesh
import us.tractat.kuilt.test.RealThreadTestScope
import us.tractat.kuilt.test.withoutJobOrHandler
import kotlin.coroutines.ContinuationInterceptor
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * The #839 acceptance criterion for the WebSocket front door: an auth artifact on the accepting
 * call (here a header) → [KtorConnectionSource.principalExtractor] → the principal rides the
 * emitted connection and lands on the hub mesh's per-peer roster at admission, keyed by the
 * [PeerId] the spoke claimed in its `MeshHello`.
 */
class KtorConnectionSourceAttestationTest {

    @Test
    fun extractedPrincipalLandsOnTheHubRoster() =
        testApplication {
            val dispatcher = currentCoroutineContext()[ContinuationInterceptor] as CoroutineDispatcher
            val source = KtorConnectionSource(application, "/hub") { call ->
                call.request.headers["X-Test-Principal"]?.let { Principal(it) }
            }

            val hubId = PeerId("hub")
            val clientId = PeerId("client")
            val hub = hubMesh(hubId, emptyList(), dispatcher, Random(1L))

            // Accept-pump for exactly one spoke, standing in for hostedOverlay's loop.
            val pumpScope = RealThreadTestScope(currentCoroutineContext().withoutJobOrHandler())
            pumpScope.launch { hub.addLink(source.accept()) }

            val httpClient = createClient {
                install(ClientWebSockets)
                defaultRequest { header("X-Test-Principal", "user-alice") }
            }
            val loom = KtorMeshClientLoom(
                httpClient = httpClient,
                dispatcher = dispatcher,
                selfPeerId = clientId,
                random = Random(42L),
            )

            try {
                loom.weave(
                    Rendezvous.Existing(
                        WebSocketAdvertisement(url = "/hub", serverPeerId = hubId, sessionName = "client"),
                    ),
                )
                val roster = withTimeout(5_000) { hub.attestedPrincipals.first { clientId in it } }
                assertEquals(Principal("user-alice"), roster[clientId])
                pumpScope.assertNoneEscaped()
            } finally {
                pumpScope.cancel()
            }
        }

    /**
     * An extractor that suspends before it answers (#3779), as one checking a signature does. The
     * extractor parks on [answer] until the test has seen it entered and seen that no connection was
     * accepted meanwhile; only then does it answer, and its answer must be what reaches the roster.
     *
     * A source that loses the answer — emits the link before the extractor answers, or without its
     * principal — fails on the accepted link's principal, before the roster is read. An extractor
     * that cannot suspend does not compile. The "nothing accepted yet" check is the rig's: it proves
     * the extractor was really parked when the answer was given.
     */
    @Test
    fun principalFromASuspendingExtractorLandsOnTheHubRoster() =
        testApplication {
            val dispatcher = currentCoroutineContext()[ContinuationInterceptor] as CoroutineDispatcher
            val entered = CompletableDeferred<Unit>()
            val answer = CompletableDeferred<Principal>()
            val source = KtorConnectionSource(application, "/hub") {
                entered.complete(Unit)
                answer.await()
            }

            val hubId = PeerId("hub")
            val clientId = PeerId("client")
            val hub = hubMesh(hubId, emptyList(), dispatcher, Random(1L))

            val pumpScope = RealThreadTestScope(currentCoroutineContext().withoutJobOrHandler())
            val accepted = pumpScope.async { source.accept().also { hub.addLink(it) } }

            val loom = KtorMeshClientLoom(
                httpClient = createClient { install(ClientWebSockets) },
                dispatcher = dispatcher,
                selfPeerId = clientId,
                random = Random(42L),
            )

            try {
                pumpScope.launch {
                    loom.weave(
                        Rendezvous.Existing(
                            WebSocketAdvertisement(url = "/hub", serverPeerId = hubId, sessionName = "client"),
                        ),
                    )
                }
                withTimeout(5_000) { entered.await() }
                assertFalse(accepted.isCompleted, "rig: no connection is accepted while the extractor is suspended")

                answer.complete(Principal("user-alice"))
                val link = withTimeout(5_000) { accepted.await() }
                assertEquals(
                    Principal("user-alice"),
                    (link as? PrincipalAttested)?.principal,
                    "the accepted link carries the suspending extractor's answer",
                )
                val roster = withTimeout(5_000) { hub.attestedPrincipals.first { clientId in it } }
                assertEquals(Principal("user-alice"), roster[clientId])
                pumpScope.assertNoneEscaped()
            } finally {
                pumpScope.cancel()
            }
        }
}
