package us.tractat.kuilt.core.fabric

import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: two sessions that share one memory race only on real threads
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.yield
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.connectionPair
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

    /**
     * Two live seams of one id lose and regain the same peer at the same time. Each loss counts once, and a link that
     * opens after a loss says a count with that loss in it. Otherwise the far end could keep the dead link.
     */
    @Test
    fun twoSeamsThatShareOneMemoryLoseNoDrop() = runConcurrencyStress { stage ->
        repeat(200) { iter ->
            stage.at("iter=$iter")
            val memory = LinkMemory(PeerId("me"))
            val said = coroutineScope {
                List(2) {
                    async(Dispatchers.Default) {
                        val hub = hubMesh(memory, emptyList(), Dispatchers.Default)
                        List(ROUNDS) {
                            val (mine, theirs) = connectionPair()
                            theirs.greetMesh(PeerId("peer"), meshNonce(0))
                            hub.addLink(mine)
                            hub.peers.first { it.size == 2 }
                            val open = theirs.incoming.take(2).toList().last()
                            theirs.close()
                            hub.peers.first { it.size == 1 }
                            val both = LinkHello(PeerId("me"), setOf(Paced, Replaceable))
                            Replaceable.settings.read(AgreedFeatures(both, both).read(open).getValue(Replaceable)).drops
                        }.also { hub.close() }
                    }
                }.awaitAll()
            }
            assertAll(
                { assertEquals(2L * ROUNDS, memory.drops, "iter=$iter: each loss once, and a close with nobody none") },
                { said.forEach { assertEquals(it.distinct().sorted(), it, "iter=$iter: a link did not say the loss before it") } },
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

    private companion object {
        const val ROUNDS = 25
    }
}
