package us.tractat.kuilt.crdt

import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import us.tractat.kuilt.crdt.MovableTree.Companion.ROOT_ID
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A superseded move still decides which later moves would have made a cycle. So a clean-up must not
 * drop it while such a move stays, and a tree that applies a clean-up must work its parents out again.
 */
class MovableTreeCompactKeepsPlacesTest {

    private val alice = ReplicaId("alice")
    private val phone = ReplicaId("phone")

    /** C is under B, goes to the root for a moment, and B goes under C meanwhile. Then C goes under A. */
    private class Swapped(alice: ReplicaId) {
        private val withA = MovableTree.empty<String>().addNode(alice, ts = 1L, parent = ROOT_ID, value = "A")
        private val withB = withA.tree.addNode(alice, ts = 2L, parent = ROOT_ID, value = "B")
        private val withC = withB.tree.addNode(alice, ts = 3L, parent = withB.nodeId, value = "C")
        val a = withA.nodeId
        val b = withB.nodeId
        val c = withC.nodeId
        val tree = withC.tree
            .move(alice, ts = 4L, node = c, newParent = ROOT_ID).first
            .move(alice, ts = 5L, node = b, newParent = c).first
            .move(alice, ts = 6L, node = c, newParent = a).first
    }

    @Test
    fun `a clean-up keeps a superseded move that another move depends on`() {
        val swapped = Swapped(alice)

        assertNull(swapped.tree.compactAll(), "without the move of C to the root, B could not go under C")
    }

    @Test
    fun `the kept move goes once nothing depends on it`() {
        val swapped = Swapped(alice)
        val moved = swapped.tree.move(alice, ts = 7L, node = swapped.b, newParent = ROOT_ID).first

        val (cleaned, dropped) = assertNotNull(moved.compactAll())

        assertEquals(setOf(Dot(alice, 4L), Dot(alice, 5L)), dropped.droppedDots)
        assertEquals(moved.effectiveParentsForTest(), cleaned.reread().effectiveParentsForTest())
    }

    /**
     * Each move is kept for one that is itself kept for another, so every look finds one more. A log like this can be
     * built on purpose, and must not cost a replay for each move in it.
     */
    @Test
    fun `a long chain of dependent moves is kept whole and changes nothing`() {
        val (short, second) = chainOfDependentMoves(MovableTree.MAX_LOOKS / 2)
        val (long, _) = chainOfDependentMoves(MovableTree.MAX_LOOKS * 2)

        assertNull(short.compactAll(), "every superseded move is needed")
        assertNull(long.compactAll())
        // The first node takes another way, so the whole chain is free.
        val freed = short.move(alice, ts = 100_000L, node = short.onlyChildOf(second), newParent = ROOT_ID).first
        val (cleaned, _) = assertNotNull(freed.compactAll())
        assertEquals(freed.effectiveParentsForTest(), cleaned.reread().effectiveParentsForTest())
        assertNull(cleaned.compactAll())
    }

    /** The one node that is under [node]. */
    private fun MovableTree<String>.onlyChildOf(node: String): String = childrenOf(node).single()

    /**
     * Each node starts under the one before it. From the last to the first, each goes under the next, which then
     * moves away. So a move is allowed only because the one before it was. Returns the tree and its second node.
     */
    private fun chainOfDependentMoves(length: Int): Pair<MovableTree<String>, String> {
        var ts = 0L
        var tree = MovableTree.empty<String>()
        val nodes = mutableListOf<String>()
        repeat(length + 1) { i ->
            val added = tree.addNode(alice, ++ts, nodes.lastOrNull() ?: ROOT_ID, "n$i")
            tree = added.tree
            nodes += added.nodeId
        }
        fun move(node: Int, to: String) { tree = tree.move(alice, ++ts, nodes[node], to).first }
        move(length, ROOT_ID)
        for (i in length - 1 downTo 0) {
            move(i, nodes[i + 1])
            move(i + 1, ROOT_ID)
        }
        return tree to nodes[1]
    }

    @Test
    fun `applying a clean-up gives the same parents as merging it`() {
        val withX = MovableTree.empty<String>().addNode(alice, ts = 1L, parent = ROOT_ID, value = "X")
        val withY = withX.tree.addNode(alice, ts = 2L, parent = ROOT_ID, value = "Y")
        val (x, y) = withX.nodeId to withY.nodeId
        val members = withY.tree
            .move(alice, ts = 3L, node = x, newParent = y).first
            .move(alice, ts = 4L, node = x, newParent = ROOT_ID).first
        val (_, cleanUp) = assertNotNull(members.compactAll())
        // The members did not know of this move. It is skipped while X is under Y.
        val onPhone = members.move(phone, ts = 3L, node = y, newParent = x).first
        assertEquals(ROOT_ID, onPhone.parentOf(y), "the fixture: skipped before the clean-up")

        val applied = onPhone.applyCompact(cleanUp)
        val merged = onPhone.piece(MovableTree.empty<String>().applyCompact(cleanUp))

        assertEquals(merged, applied, "the same ops")
        assertEquals(merged.parentOf(y), applied.parentOf(y), "and the same parent")
        assertEquals(x, applied.reread().parentOf(y), "also after a restart")
    }

    @Test
    fun `no clean-up moves a node in random histories`() {
        var cleaned = 0
        repeat(3_000) { seed ->
            val random = Random(seed)
            val tree = randomTree(random)
            val dots = tree.causalDots().groupBy { it.replica }.mapValues { (_, d) -> d.maxOf { it.seq } }
            // In half of the histories the last writes are not stable yet.
            val cut = if (seed % 2 == 0) dots else dots.mapValues { (_, seq) -> maxOf(0L, seq - random.nextLong(3)) }
            val all = VersionVector.of(dots)
            val (after, cleanUp) = tree.compact(VersionVector.of(cut), all, all) ?: return@repeat
            cleaned++
            val merged = tree.piece(MovableTree.empty<String>().applyCompact(cleanUp))
            assertEquals(tree.effectiveParentsForTest(), replayLog(after.logForTest()), "seed $seed")
            assertEquals(after.effectiveParentsForTest(), replayLog(after.logForTest()), "seed $seed: the cached parents")
            assertEquals(after, merged, "seed $seed: a peer that merges it")
            assertEquals(after.effectiveParentsForTest(), merged.effectiveParentsForTest(), "seed $seed: a peer's parents")
        }
        assertTrue(cleaned > 1_000, "only $cleaned histories cleaned something up")
    }

    /** A move that arrives after the clean-up may end elsewhere than without it, and nothing worse (#4829). */
    @Test
    fun `the last moves of a phone that left end at one place for everybody`() {
        var cleaned = 0
        repeat(2_000) { seed ->
            val random = Random(seed)
            val shared = randomTree(random)
            var phone = shared
            repeat(1 + random.nextInt(3)) { phone = phone.change(phoneInRandomTree, random) }
            var member = shared
            repeat(3) { member = member.change(ReplicaId("r0"), random) }
            val (after, cleanUp) = member.compactAll() ?: return@repeat
            cleaned++

            // One copy hears the phone first, one the clean-up, and the phone itself is told last.
            val heardLate = member.piece(phone).applyCompact(cleanUp)
            val copies = listOf(after.piece(phone), heardLate, phone.piece(after), after.piece(phone).reread())
            copies.forEach { copy ->
                assertEquals(copies[0], copy, "seed $seed")
                assertEquals(copies[0].effectiveParentsForTest(), copy.effectiveParentsForTest(), "seed $seed: places")
            }
            val nodes = member.piece(phone).effectiveParentsForTest().keys
            assertEquals(nodes, copies[0].effectiveParentsForTest().keys, "seed $seed: no node is lost")
            assertTrue(nodes.all { copies[0].hasPathToRoot(it) }, "seed $seed: a node hangs from nothing")
        }
        assertTrue(cleaned > 1_000, "only $cleaned histories cleaned something up")
    }

    private val phoneInRandomTree = ReplicaId("r2")

    private fun MovableTree<String>.change(by: ReplicaId, random: Random): MovableTree<String> {
        val ts = (logForTest().maxOfOrNull { it.ts } ?: 0L) + 1
        val places = effectiveParentsForTest().keys.sorted() + ROOT_ID
        return if (places.size < 5) addNode(by, ts, places.random(random), "n").tree
        else move(by, ts, places.dropLast(1).random(random), places.random(random)).first
    }

    private fun randomTree(random: Random): MovableTree<String> {
        val copies = MutableList(3) { MovableTree.empty<String>() }
        repeat(14) {
            val at = random.nextInt(copies.size)
            copies[at] = copies[at].change(ReplicaId("r$at"), random)
            if (random.nextBoolean()) {
                val other = random.nextInt(copies.size)
                copies[at] = copies[at].piece(copies[other])
                copies[other] = copies[at]
            }
        }
        return copies.reduce { a, b -> a.piece(b) }
    }

    private fun MovableTree<String>.compactAll(): Pair<MovableTree<String>, MoveTreeCompact>? {
        val all = VersionVector.of(causalDots().groupBy { it.replica }.mapValues { (_, d) -> d.maxOf { it.seq } })
        return compact(stableCut = all, frontierMax = all, delivered = all)
    }

    /** The tree as a restarted copy reads it: from its ops alone, without what it had worked out. */
    private fun MovableTree<String>.reread(): MovableTree<String> {
        val serializer = MovableTree.serializer(String.serializer())
        return Json.decodeFromString(serializer, Json.encodeToString(serializer, this))
    }
}
