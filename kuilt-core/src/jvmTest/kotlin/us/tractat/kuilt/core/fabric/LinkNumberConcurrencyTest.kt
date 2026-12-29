package us.tractat.kuilt.core.fabric

import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: a loss and the next dial race only on real threads
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.test.fabric.connectionPair
import us.tractat.kuilt.test.runConcurrencyStress
import kotlin.test.Test
import kotlin.test.assertEquals

/** The numbers of a mesh's links, with the peers coming and going on threads of their own. */
class LinkNumberConcurrencyTest {
    /**
     * Whoever sees that a peer has gone and dials it again is on the next link. The mesh says there the number of the one that was lost, so the
     * far end cannot keep a dead one.
     */
    @Test
    fun aLinkThatFollowsALossSaysThatLoss() = runConcurrencyStress { stage ->
        repeat(200) { iter ->
            stage.at("iter=$iter")
            val hub = hubMesh(LinkMemory(PeerId("me")), emptyList(), Dispatchers.Default)
            val said = coroutineScope {
                List(4) { n ->
                    val peer = PeerId("$n")
                    async(Dispatchers.Default) {
                        List(ROUNDS) {
                            val (mine, theirs) = connectionPair()
                            theirs.greetMesh(peer, meshNonce(0))
                            hub.addLink(mine)
                            hub.peers.first { peer in it }
                            val open = theirs.incoming.take(2).toList().last()
                            theirs.close()
                            hub.peers.first { peer !in it }
                            meshStandingIn(open)
                        }
                    }
                }.awaitAll()
            }
            hub.close()
            said.forEach { assertEquals(List(ROUNDS) { LinkStanding(it.toLong(), trustsNoLink = true) }, it, "iter=$iter") }
        }
    }

    private companion object {
        const val ROUNDS = 25
    }
}
