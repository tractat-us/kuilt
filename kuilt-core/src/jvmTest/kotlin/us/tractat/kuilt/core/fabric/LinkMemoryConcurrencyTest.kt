package us.tractat.kuilt.core.fabric

import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: two callers of one LinkMemories race only on real threads
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.test.runConcurrencyStress
import kotlin.test.Test
import kotlin.test.assertEquals

/** Several sessions of one loom ask for the same id at once. */
class LinkMemoryConcurrencyTest {
    @Test
    fun oneIdNeverHasTwoMemories() = runConcurrencyStress { stage ->
        repeat(2_000) { iter ->
            stage.at("iter=$iter")
            val memories = LinkMemories()
            val got = coroutineScope { List(4) { async(Dispatchers.Default) { memories.of(PeerId("me")) } }.awaitAll() }
            assertEquals(1, got.toSet().size, "iter=$iter")
        }
    }
}
