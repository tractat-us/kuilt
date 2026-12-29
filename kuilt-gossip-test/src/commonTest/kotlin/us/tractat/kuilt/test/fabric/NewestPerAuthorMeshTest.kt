package us.tractat.kuilt.test.fabric

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.gossip.RelayAuthor
import us.tractat.kuilt.gossip.RelayEntry
import us.tractat.kuilt.gossip.RelayPolicy
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * [RelayPolicy.NewestPerAuthor] between several honest devices (#4390): how far an entry travels, how
 * often it is checked, and that it stops. Lies are `NewestPerAuthorRelayTest`'s, in `:kuilt-gossip`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NewestPerAuthorMeshTest {
    /** Twenty devices that all link to each other hear 19 copies of each entry, and check one. */
    @Test
    fun aFullMeshOfTwentyChecksEachEntryOncePerDevice() =
        meshTest {
            val lobby = lobby(MeshShape.full(20))
            repeat(ROUNDS) { round ->
                lobby.mesh.seams.indices.forEach { lobby.publish(it, round + 1) }
                advanceTimeBy(5.seconds)
            }
            val everyone = lobby.mesh.seams.indices
            assertAll(
                { assertEquals(everyone.map { ROUNDS * 19 }, everyone.map { lobby.checks[it].size }, "one check an entry") },
                { assertEquals(everyone.map { ROUNDS * 19 }, everyone.map { lobby.delivered[it].toSet().size }, "all heard") },
                { assertEquals(everyone.map { ROUNDS * 19 }, everyone.map { lobby.delivered[it].size }, "once each") },
                // One copy from the author, and one from each of the 18 others that heard it.
                { assertEquals(everyone.map { ROUNDS * 19 * 19 }, everyone.map { lobby.reads[it] }, "rig: 19 copies each") },
            )
        }

    /** The far side of this ring is 20 hops away, past the 16 that a header allows. */
    @Test
    fun aRingEndsTheFloodAndTheFarSideHears() =
        meshTest {
            val ring = MeshShape(40, MeshShape.line(40).edges + (0 to 39))
            val lobby = lobby(ring)
            lobby.publish(0, 1)
            advanceTimeBy(10.seconds)
            val readsWhenQuiet = lobby.reads.sum()
            advanceTimeBy(60.seconds)
            assertAll(
                { assertEquals(List(39) { listOf("0:1") }, lobby.delivered.drop(1), "each hears it once") },
                { assertEquals(emptyList(), lobby.delivered[0], "and the author not at all") },
                { assertEquals(readsWhenQuiet, lobby.reads.sum(), "nothing is still going round") },
            )
        }

    @Test
    fun aNewcomerHearsTheNextEntryAtOnceAndNoneOfTheOldOnes() =
        meshTest {
            val lobby = lobby(MeshShape.line(4).without(2, 3), checkTakes = 0)
            (1..5).forEach { lobby.publish(0, it) }
            runCurrent()
            lobby.mesh.link(2, 3)
            advanceTimeBy(10.seconds)
            val onArrival = lobby.delivered[3].toList()
            lobby.publish(0, 6)
            runCurrent()
            assertAll(
                { assertEquals(emptyList(), onArrival, "nobody keeps a list to hand over") },
                { assertEquals(listOf("0:6"), lobby.delivered[3], "with no wait for the five it missed") },
            )
        }

    private class Lobby(
        val mesh: GossipMesh,
        val reads: List<Int>,
        val checks: List<List<String>>,
        val delivered: List<List<String>>,
    ) {
        suspend fun publish(
            device: Int,
            counter: Int,
        ) = mesh.seams[device].broadcast("$device:$counter".encodeToByteArray())
    }

    private suspend fun TestScope.lobby(
        shape: MeshShape,
        checkTakes: Int = 5,
    ): Lobby {
        val reads = MutableList(shape.size) { 0 }
        val checks = List(shape.size) { mutableListOf<String>() }
        val delivered = List(shape.size) { mutableListOf<String>() }
        val mesh = backgroundScope.inMemoryGossipMeshOf(shape) { device ->
            RelayPolicy.NewestPerAuthor(
                read = { payload ->
                    val (author, counter) = payload.decodeToString().split(":")
                    if (author.toInt() != device) reads[device]++
                    RelayEntry(RelayAuthor(author.encodeToByteArray()), counter.toLong())
                },
                verify = { payload ->
                    checks[device] += payload.decodeToString()
                    if (checkTakes > 0) delay(checkTakes.milliseconds)
                    true
                },
            )
        }
        mesh.seams.forEachIndexed { i, seam ->
            backgroundScope.launch { seam.incoming.collect { delivered[i] += it.decodeToString() } }
        }
        runCurrent()
        return Lobby(mesh, reads, checks, delivered)
    }

    private fun meshTest(body: suspend TestScope.() -> Unit) =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) { body() }

    private companion object {
        /** An entry, and a newer one by the same author. A third shows nothing more, and is slow on Apple targets (#4703). */
        const val ROUNDS = 2
    }
}
