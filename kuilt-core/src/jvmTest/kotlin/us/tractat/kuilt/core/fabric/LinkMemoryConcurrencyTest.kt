package us.tractat.kuilt.core.fabric

import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: two sessions that share one memory race only on real threads
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.yield
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.runConcurrencyStress
import kotlin.test.Test
import kotlin.test.assertEquals

/** Several sessions of one peer id share its [LinkMemory], each on a thread of its own. */
class LinkMemoryConcurrencyTest {
    @Test
    fun noDropIsLostAndTheCountNeverGoesDown() = runConcurrencyStress { stage ->
        repeat(200) { iter ->
            stage.at("iter=$iter")
            val memory = LinkMemory(PeerId("me"))
            val seen = coroutineScope {
                val sessions = List(4) { session ->
                    async(Dispatchers.Default) {
                        repeat(500) { memory.dropped() }
                        // An echo of a count that this memory has passed already moves nothing.
                        memory.told(PeerId("$session"), ReplaceableSettings(ByteArray(16), drops = 1, heard = memory.drops))
                    }
                }
                val watching = async(Dispatchers.Default) {
                    buildList { while (sessions.any { it.isActive }) { add(memory.drops); yield() } }
                }
                sessions.awaitAll()
                watching.await()
            }
            assertAll(
                { assertEquals(seen.sorted(), seen, "iter=$iter: it went down") },
                { assertEquals(2_000, memory.drops, "iter=$iter: a drop was lost") },
                { assertEquals(List(4) { 1L }, List(4) { memory.heardFrom(PeerId("$it")) }, "iter=$iter") },
            )
        }
    }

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
