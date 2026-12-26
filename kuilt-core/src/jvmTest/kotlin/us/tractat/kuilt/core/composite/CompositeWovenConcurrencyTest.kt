package us.tractat.kuilt.core.composite

import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: real OS-thread stress of the order in which peers and state are published.
import kotlinx.coroutines.flow.first
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PlyId
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.test.runConcurrencyStress
import kotlin.test.Test
import kotlin.test.assertEquals

/** What a joiner may do the moment its composite says [SeamState.Woven], on real threads (#4518). */
class CompositeWovenConcurrencyTest {
    @Test
    fun whoeverSeesWovenFindsTheHostAndIsHeard() = runConcurrencyStress { stage ->
        repeat(5_000) { iter ->
            stage.at("iter=$iter")
            val fabrics = List(2) { PlyId("ply-$it") to (InMemoryLoom() as Loom) }
            val host = CompositeLoom(fabrics, Dispatchers.Default).host(Pattern("host"))
            val joiner = CompositeLoom(fabrics, Dispatchers.Default).join(InMemoryTag("joiner"))
            joiner.state.first { it is SeamState.Woven }
            assertEquals(setOf(host.selfId, joiner.selfId), joiner.peers.value, "iter=$iter")
            joiner.broadcast(frame(7))
            assertEquals(7, host.incoming.first().toByteArray().single().toInt(), "iter=$iter")
            joiner.close()
            host.close()
        }
    }
}
