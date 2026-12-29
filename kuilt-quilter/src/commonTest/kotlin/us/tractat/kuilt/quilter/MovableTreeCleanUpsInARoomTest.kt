package us.tractat.kuilt.quilter

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.serializer
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.Swatch
import us.tractat.kuilt.crdt.MovableTree
import us.tractat.kuilt.crdt.MovableTree.Companion.ROOT_ID
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.crdt.VersionVector
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

/** Every member of a room runs a [MovableTreeGcCoordinator], each with what it knows of the others at that moment (#4829). */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class MovableTreeCleanUpsInARoomTest {

    /**
     * A goes under B, which is skipped for two reasons: B is under A by r2, and also by r1, by way of C. Member 1 knows
     * that member 2 lacks only the move of r3. Member 2 knows that member 1 may lack that of r2 too.
     */
    @Test
    fun `two coordinators that know different things move no node`() = runTest {
        val (r1, r2, r3) = List(3) { ReplicaId("r${it + 1}") }
        val (withA, a) = MovableTree.empty<String>().addNode(r1, parent = ROOT_ID, value = "A")
        val (withB, b) = withA.addNode(r1, parent = ROOT_ID, value = "B")
        val (start, c) = withB.addNode(r1, parent = ROOT_ID, value = "C")
        val byR2 = start.move(r2, ts = 4L, node = b, newParent = a).first
        val byR1 = start.move(r1, ts = 5L, node = c, newParent = a).first.move(r1, ts = 6L, node = b, newParent = c).first
        val skipped = byR1.piece(byR2).move(r3, ts = 7L, node = a, newParent = b).first
        val tree = byR1.piece(byR2).move(r1, ts = 8L, node = c, newParent = ROOT_ID).first.move(r1, ts = 9L, node = b, newParent = ROOT_ID).first.piece(skipped)
        val all = VersionVector.of(mapOf(r1 to 7L, r2 to 1L, r3 to 1L))
        val cuts = listOf(VersionVector.of(mapOf(r1 to 7L, r2 to 1L)), VersionVector.of(mapOf(r1 to 7L)))

        val states = cuts.map { cut ->
            val state = MutableStateFlow(tree)
            MovableTreeGcCoordinator(state, MutableStateFlow(CutFrontier(cut, all)), MutableStateFlow(all), { state.value = state.value.piece(it.delta) }, backgroundScope)
            state
        }
        runCurrent()

        val places = listOf(a, b, c).associateWith { ROOT_ID }
        fun MovableTree<String>.places() = places.mapValues { (node, _) -> parentOf(node) }
        assertAll(
            { assertEquals(places, tree.places(), "rig: before") },
            { assertTrue(states[0].value.moveLogSize < tree.moveLogSize, "rig: member 1 cleaned up") },
            { assertEquals(places, states[0].value.places(), "member 1 alone") },
            { assertEquals(places, states[1].value.places(), "member 2 alone") },
            { assertEquals(places, states[0].value.piece(states[1].value).places(), "both") },
        )
    }

    /** Whole [Quilter]s. Each hears the others late, and each differently late, so each cleans up at its own cut. */
    @Test
    fun `no node moves in a room whose members all clean up`() {
        var together = 0
        repeat(ROOMS) { seed -> runTest { if (room(Random(seed), "seed $seed")) together++ } }
        assertTrue(together > ROOMS / 2, "only $together rooms where more than one member cleaned up")
    }

    /** Returns whether more than one member cleaned up. */
    private suspend fun TestScope.room(random: Random, name: String): Boolean {
        val loom = InMemoryLoom()
        val cleanUps = IntArray(MEMBERS)
        val members = List(MEMBERS) { n ->
            val seam = if (n == 0) loom.host(Pattern("room")) else loom.join(InMemoryTag("m$n"))
            Quilter(
                seam = LateLink(seam, Random(random.nextInt())),
                initial = MovableTree.empty(),
                valueSerializer = MovableTree.serializer(String.serializer()),
                scope = backgroundScope,
                replica = ReplicaId("m$n"),
                config = QuilterConfig(expectVirtualTime = true),
                clock = MonotonicMillis { testScheduler.currentTime },
                random = Random(random.nextInt()),
            ).also { q ->
                MovableTreeGcCoordinator(q.state, q.cutFrontier, q.deliveredLocal, { cleanUps[n]++; q.apply(it) }, backgroundScope)
            }
        }
        var never = MovableTree.empty<String>() // hears every write and no clean-up
        val nodes = mutableListOf<String>()
        repeat(NODES) { n ->
            members[0].mutate { tree -> tree.addNode(members[0].replica, parent = (nodes + ROOT_ID).random(random), value = "$n").also { nodes += it.nodeId; never = never.piece(it.patch.delta) }.patch }
        }
        testScheduler.advanceTimeBy(1.minutes)
        repeat(MOVES) {
            val member = members.random(random)
            member.mutate { tree -> tree.move(member.replica, node = nodes.random(random), newParent = (nodes + ROOT_ID).random(random)).second.also { never = never.piece(it.delta) } }
            testScheduler.advanceTimeBy(random.nextInt(400).milliseconds)
        }
        testScheduler.advanceTimeBy(2.minutes)

        val expected = nodes.associateWith(never::parentOf)
        for (member in members) assertEquals(expected, nodes.associateWith(member.state.value::parentOf), "$name, ${member.replica}")
        assertEquals(1, members.map { it.state.value }.toSet().size, "$name: one state")
        return cleanUps.count { it > 0 } > 1
    }

    /** Each frame arrives up to 300 ms after the one before it. */
    private class LateLink(private val delegate: Seam, private val random: Random) : Seam by delegate {
        override val incoming: Flow<Swatch> = delegate.incoming.onEach { delay(random.nextInt(300).milliseconds) }
    }

    private companion object {
        const val ROOMS = 100
        const val MEMBERS = 3
        const val NODES = 4
        const val MOVES = 40
    }
}
