package us.tractat.kuilt.websocket

import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.gossip.hostedMesh
import us.tractat.kuilt.test.RealThreadTestScope
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.withoutJobOrHandler
import kotlin.coroutines.ContinuationInterceptor
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/**
 * The two hub-spoke looms present the id a rendezvous chooses (#3954): neither has a
 * `SeamConformanceSuite` harness, so this is where `chosenSelfIdIsHonouredAtBothEnds` is asked of
 * them. The far end is the witness, as in the suite: a real hub mesh over a [KtorConnectionSource]
 * must list the spoke under the chosen id and attribute its frame to it, since a spoke could present
 * the chosen id locally and still announce its own on the wire.
 *
 * Each loom's own id differs from the chosen one. The near end's id is checked first, so a loom
 * that ignored the rendezvous fails by name; one that presented the chosen id but announced its own
 * would put that on the hub's roster instead, and the bounded roster wait times out.
 */
class ChosenSelfIdHubSpokeTest {

    @Test
    fun aMeshClientSpokeIsOnTheHubAsTheIdItsRendezvousChose() = testApplication {
        val loom = KtorMeshClientLoom(client(), dispatcher(), selfPeerId = LOOM_OWN_ID, random = Random(42L))
        assertSpokeIsOnTheHubAsChosen(loom)
    }

    @Test
    fun aHubLinkSpokeIsOnTheHubAsTheIdItsRendezvousChoseNotItsDials() = testApplication {
        val loom = KtorHubLinkLoom(client(), dispatcher(), { HubDialContext(WebSocketDialContext(), LOOM_OWN_ID) }, Random(42L))
        assertSpokeIsOnTheHubAsChosen(loom)
    }

    private suspend fun ApplicationTestBuilder.assertSpokeIsOnTheHubAsChosen(loom: Loom) {
        val hubScope = RealThreadTestScope(currentCoroutineContext().withoutJobOrHandler())
        try {
            val hub = hubScope.hostedMesh(HUB_ID, KtorConnectionSource(application, HUB_PATH), dispatcher())
            val spoke = loom.weave(
                Rendezvous.Existing(
                    WebSocketAdvertisement(url = HUB_PATH, serverPeerId = HUB_ID, sessionName = "spoke"),
                    selfId = CHOSEN_ID,
                ),
            )
            assertEquals(CHOSEN_ID, spoke.selfId, "the spoke must present the id its rendezvous chose")
            withTimeout(TIMEOUT) { hub.peers.first { CHOSEN_ID in it } }
            val atHub = hubScope.async { withTimeout(TIMEOUT) { hub.incoming.first() } }
            spoke.broadcast(byteArrayOf(1))
            val frame = atHub.await()
            assertAll(
                { assertEquals(CHOSEN_ID, frame.sender, "the hub must see the spoke's frame as sent by the chosen id") },
                { assertEquals(setOf(HUB_ID, CHOSEN_ID), hub.peers.value, "the hub must not list the loom's own id") },
            )
            spoke.close()
            hubScope.assertNoneEscaped()
        } finally {
            hubScope.cancel()
        }
    }

    private fun ApplicationTestBuilder.client() = createClient { install(ClientWebSockets) }

    private suspend fun dispatcher(): CoroutineDispatcher =
        currentCoroutineContext()[ContinuationInterceptor] as CoroutineDispatcher

    private companion object {
        const val HUB_PATH = "/hub"
        val HUB_ID = PeerId("hub")
        val LOOM_OWN_ID = PeerId("loom-own")
        val CHOSEN_ID = PeerId("kp-chosen-spoke")
        val TIMEOUT = 5.seconds
    }
}
