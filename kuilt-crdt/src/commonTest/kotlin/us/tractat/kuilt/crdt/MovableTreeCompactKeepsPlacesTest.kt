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
        val onPhone = members.piece(withY.tree.move(phone, ts = 3L, node = y, newParent = x).first)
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

    private fun randomTree(random: Random): MovableTree<String> {
        val copies = MutableList(3) { MovableTree.empty<String>() }
        repeat(14) {
            val at = random.nextInt(copies.size)
            val tree = copies[at]
            val ts = (tree.logForTest().maxOfOrNull { it.ts } ?: 0L) + 1
            val places = tree.effectiveParentsForTest().keys.sorted() + ROOT_ID
            copies[at] = if (places.size < 5) {
                tree.addNode(ReplicaId("r$at"), ts, places.random(random), "n").tree
            } else {
                tree.move(ReplicaId("r$at"), ts, places.dropLast(1).random(random), places.random(random)).first
            }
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
