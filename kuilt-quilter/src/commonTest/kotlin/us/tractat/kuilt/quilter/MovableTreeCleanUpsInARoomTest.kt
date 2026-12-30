package us.tractat.kuilt.quilter

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.job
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
import us.tractat.kuilt.test.fabric.MeshShape
import us.tractat.kuilt.test.fabric.inMemoryGossipMeshOf
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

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
    fun `no node moves in a room whose members all clean up`() = runTest { allCleanUp(seeds = 0 until ROOMS) }

    /** As before. All hundred rooms in one test take longer than a test may on a slow machine. */
    @Test
    fun `no node moves in fifty more rooms whose members all clean up`() = runTest { allCleanUp(seeds = ROOMS until 2 * ROOMS) }

    private suspend fun TestScope.allCleanUp(seeds: IntRange) {
        val rooms = rooms(seeds) { scope, seed -> room(scope, Random(seed), "seed $seed") }
        val together = rooms.count { cleanUps -> cleanUps.count { it > 0 } > 1 }
        assertTrue(together > ROOMS / 2, "only $together rooms where more than one member cleaned up")
    }

    /**
     * The links carry little, so each clean-up goes in parts (#3144). The members begin one after the other, when some of
     * the parts of the others are there and some are not.
     */
    @Test
    fun `no node moves in a room where a clean-up goes in parts`() = runTest { cleanUpGoesInParts(seeds = 0 until ROOMS) }

    @Test
    fun `no node moves in fifty more rooms where a clean-up goes in parts`() = runTest { cleanUpGoesInParts(seeds = ROOMS until 2 * ROOMS) }

    private suspend fun TestScope.cleanUpGoesInParts(seeds: IntRange) {
        val rooms = rooms(seeds) { scope, seed -> room(scope, Random(seed), "seed $seed", limit = 500, cleanUpLate = true) }
        val inParts = rooms.count { it.max() > 2 }
        assertTrue(inParts > ROOMS / 2, "only $inParts rooms where a clean-up went in parts")
    }

    /** Each room has a scope of its own, which ends with it. */
    private suspend fun TestScope.rooms(seeds: IntRange, room: suspend (CoroutineScope, Int) -> List<Int>): List<List<Int>> = seeds.map { seed ->
        val scope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext.job))
        room(scope, seed).also { scope.cancel() }
    }

    /** Returns how many clean-ups each member sent, or parts of one. */
    private suspend fun TestScope.room(scope: CoroutineScope, random: Random, name: String, limit: Int? = null, cleanUpLate: Boolean = false): List<Int> {
        val loom = InMemoryLoom()
        val cleanUps = IntArray(MEMBERS)
        val members = List(MEMBERS) { n ->
            val seam = if (n == 0) loom.host(Pattern("room")) else loom.join(InMemoryTag("m$n"))
            quilter(LateLink(LimitedSeam(seam, limit), Random(random.nextInt())), n, Random(random.nextInt()), scope)
        }
        fun cleanUp(n: Int) {
            val q = members[n]
            MovableTreeGcCoordinator(q.state, q.cutFrontier, q.deliveredLocal, { q.apply(it); cleanUps[n]++ }, scope)
        }
        if (!cleanUpLate) members.indices.forEach(::cleanUp)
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
        if (cleanUpLate) {
            for (n in members.indices) {
                testScheduler.advanceTimeBy(random.nextInt(1_000).milliseconds)
                cleanUp(n)
            }
        }
        testScheduler.advanceTimeBy(2.minutes)

        val expected = nodes.associateWith(never::parentOf)
        for (member in members) assertEquals(expected, nodes.associateWith(member.state.value::parentOf), "$name, ${member.replica}")
        assertEquals(1, members.map { it.state.value }.toSet().size, "$name: one state")
        return cleanUps.toList()
    }

    /**
     * Ann, Bo and Cy in a line, so Bo is linked to both and they are not linked to each other. Ann moves X under Y and back.
     * Cy is slow, has seen neither, and moves Y under X at the same time as the first of the two. So his move is skipped.
     * Bo waits for Cy. Ann does not, and drops the move that his was skipped for, so Y goes under X. That one is #4871.
     */
    @Test
    fun `only a member that is linked to all others can clean up without moving a node`() = runTest {
        val (byAnn, byBo) = List(2) { placeOfYInALine(cleaner = it) }
        assertAll(
            { assertEquals(ROOT_ID, byBo, "Bo cleans up") },
            { assertEquals("X", byAnn, "Ann cleans up. If this is the root now, #4871 is fixed, and the KDoc can go") },
        )
    }

    private suspend fun TestScope.placeOfYInALine(cleaner: Int): String {
        val seams = backgroundScope.inMemoryGossipMeshOf(MeshShape.line(3), Random(1)).seams
        var cyIsSlow = false
        var cleanUps = 0
        val (ann, bo, cy) = seams.mapIndexed { n, seam ->
            val link = object : Seam by seam {
                override val incoming: Flow<Swatch> = seam.incoming.onEach { if (n == 2 && cyIsSlow) delay(10.seconds) }
            }
            quilter(link, n, Random(n)).also { q ->
                if (n == cleaner) MovableTreeGcCoordinator(q.state, q.cutFrontier, q.deliveredLocal, { cleanUps++; q.apply(it) }, backgroundScope)
            }
        }
        lateinit var x: String
        lateinit var y: String
        ann.mutate { tree -> tree.addNode(ann.replica, parent = ROOT_ID, value = "X").also { x = it.nodeId }.patch }
        ann.mutate { tree -> tree.addNode(ann.replica, parent = ROOT_ID, value = "Y").also { y = it.nodeId }.patch }
        testScheduler.advanceTimeBy(1.minutes)

        cyIsSlow = true
        for (to in listOf(y, ROOT_ID, ROOT_ID)) ann.mutate { it.move(ann.replica, node = x, newParent = to).second }
        testScheduler.advanceTimeBy(1.seconds)
        assertEquals(cleaner == 0, cleanUps > 0, "rig: Ann cleans up before Cy has it all, and Bo does not")
        cy.mutate { it.move(cy.replica, node = y, newParent = x).second }
        cyIsSlow = false
        testScheduler.advanceTimeBy(5.minutes)

        assertTrue(cleanUps > 0, "rig: somebody cleaned up")
        assertEquals(1, listOf(ann, bo, cy).map { it.state.value }.toSet().size, "one state")
        return if (ann.state.value.parentOf(y) == x) "X" else checkNotNull(ann.state.value.parentOf(y))
    }

    private fun TestScope.quilter(seam: Seam, n: Int, random: Random, scope: CoroutineScope = backgroundScope) = Quilter(
        seam = seam,
        initial = MovableTree.empty(),
        valueSerializer = MovableTree.serializer(String.serializer()),
        scope = scope,
        replica = ReplicaId("m$n"),
        config = QuilterConfig(expectVirtualTime = true),
        clock = MonotonicMillis { testScheduler.currentTime },
        random = random,
    )

    /** Each frame arrives up to 300 ms after the one before it. */
    private class LateLink(private val delegate: Seam, private val random: Random) : Seam by delegate {
        override val incoming: Flow<Swatch> = delegate.incoming.onEach { delay(random.nextInt(300).milliseconds) }
    }

    private companion object {
        const val ROOMS = 50
        const val MEMBERS = 3
        const val NODES = 4
        const val MOVES = 40
    }
}
