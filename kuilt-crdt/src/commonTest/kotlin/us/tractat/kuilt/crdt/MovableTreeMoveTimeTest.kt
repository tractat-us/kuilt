package us.tractat.kuilt.crdt

import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import us.tractat.kuilt.crdt.MovableTree.Companion.ROOT_ID
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull

/** A move comes after every move that its writer has seen, whatever time the app gives it. */
class MovableTreeMoveTimeTest {

    private val alice = ReplicaId("alice")
    private val bob = ReplicaId("bob")
    private val trees = MovableTree.serializer(String.serializer())

    private val MovableTree<String>.latest: Long get() = logForTest().last().ts

    /** Bob has written nothing yet, so a clock that counts only his own moves is far behind Alice's. */
    @Test
    fun `a move with a low time wins over the one that its writer saw`() {
        val (withA, a) = MovableTree.empty<String>().addNode(alice, ts = 100L, parent = ROOT_ID, value = "A")
        val (withB, b) = withA.addNode(alice, ts = 101L, parent = ROOT_ID, value = "B")
        val seen = withB.move(alice, ts = 102L, node = a, newParent = b).first

        val (moved, patch) = seen.move(bob, ts = 1L, node = a, newParent = ROOT_ID)

        assertAll(
            { assertEquals(ROOT_ID, moved.parentOf(a)) },
            { assertEquals(ROOT_ID, seen.piece(patch).parentOf(a), "at a peer") },
            { assertEquals(103L, moved.latest) },
        )
    }

    @Test
    fun `a time that is late enough is used as it is`() {
        val (withA, a) = MovableTree.empty<String>().addNode(alice, ts = 5L, parent = ROOT_ID, value = "A")
        val moved = withA.move(alice, ts = 1_000L, node = a, newParent = ROOT_ID).first
        assertAll({ assertEquals("A:alice:5", a) }, { assertEquals(1_000L, moved.latest) })
    }

    @Test
    fun `without a time each op gets the next one`() {
        val (withA, a) = MovableTree.empty<String>().addNode(alice, parent = ROOT_ID, value = "A")
        val (withB, b) = withA.addNode(bob, parent = a, value = "B")
        val moved = withB.move(alice, node = b, newParent = ROOT_ID).first
        assertAll(
            { assertEquals(listOf("A:alice:1", "B:bob:2"), listOf(a, b)) },
            { assertEquals(listOf(1L, 2L, 3L), moved.logForTest().map { it.ts }) },
        )
    }

    @Test
    fun `the id of a new node holds the time that it got`() {
        val seen = MovableTree.empty<String>().addNode(alice, ts = 100L, parent = ROOT_ID, value = "A").tree
        val (tree, b) = seen.addNode(bob, ts = 1L, parent = ROOT_ID, value = "B")
        assertAll({ assertEquals("B:bob:101", b) }, { assertEquals(ROOT_ID, tree.parentOf(b)) })
    }

    /** The last move would make a cycle, so nothing in the tree shows it. */
    @Test
    fun `a move that was skipped counts also after a clean-up and in a stored copy`() {
        val (withA, a) = MovableTree.empty<String>().addNode(alice, parent = ROOT_ID, value = "A")
        val (withB, b) = withA.addNode(alice, parent = a, value = "B")
        val skipped = withB
            .move(alice, node = b, newParent = ROOT_ID).first
            .move(alice, node = b, newParent = a).first
            .move(alice, ts = 50L, node = a, newParent = b).first
        assertEquals(ROOT_ID, skipped.parentOf(a), "rig: the last move is skipped")

        val (cleaned, cleanUp) = assertNotNull(skipped.compactAll())
        val newcomer = MovableTree.empty<String>().piece(cleaned)
        val stored = Json.decodeFromString(trees, Json.encodeToString(trees, cleaned))

        assertAll(
            { assertEquals(setOf(Dot(alice, 3L)), cleanUp.droppedDots, "rig: something went") },
            { assertEquals(51L, cleaned.move(bob, node = b, newParent = ROOT_ID).first.latest, "after the clean-up") },
            { assertEquals(51L, newcomer.move(bob, node = b, newParent = ROOT_ID).first.latest, "at a newcomer") },
            { assertEquals(51L, stored.move(bob, node = b, newParent = ROOT_ID).first.latest, "in a stored copy") },
        )
    }

    /** A tree has no removal. An app moves what it deletes under a node that it does not show. */
    @Test
    fun `it counts in a tree whose nodes were all put away`() {
        val (withBin, bin) = MovableTree.empty<String>().addNode(alice, parent = ROOT_ID, value = "bin")
        val (withA, a) = withBin.addNode(alice, parent = ROOT_ID, value = "A")
        val (withB, b) = withA.addNode(alice, parent = a, value = "B")
        val emptied = withB.move(alice, node = b, newParent = a).first.move(alice, node = b, newParent = bin).first.move(alice, node = a, newParent = bin).first
        val (cleaned, _) = assertNotNull(emptied.compactAll())
        assertEquals(emptied.latest + 1, cleaned.move(bob, node = a, newParent = ROOT_ID).first.latest)
    }

    @Test
    fun `no clean-up takes the latest time in random histories`() {
        var cleaned = 0
        repeat(2_000) { seed ->
            val random = Random(seed)
            var tree = MovableTree.empty<String>()
            val nodes = List(4) { n -> tree.addNode(alice, parent = ROOT_ID, value = "$n").also { tree = it.tree }.nodeId }
            repeat(12) { tree = tree.move(if (random.nextBoolean()) alice else bob, node = nodes.random(random), newParent = (nodes + ROOT_ID).random(random)).first }
            val (after, _) = tree.compactAll() ?: return@repeat
            cleaned++
            assertEquals(tree.latest, after.latest, "seed $seed")
        }
        check(cleaned > 1_000) { "only $cleaned histories cleaned something up" }
    }

    /** One more would wrap to the lowest time of all, before every other move. */
    @Test
    fun `at the end of the range a move is refused and changes nothing`() {
        val (last, a) = MovableTree.empty<String>().addNode(alice, ts = Long.MAX_VALUE - 1, parent = ROOT_ID, value = "A")
        assertAll(
            { assertFailsWith<ArithmeticException> { last.move(bob, node = a, newParent = ROOT_ID) } },
            { assertFailsWith<ArithmeticException> { last.addNode(bob, parent = ROOT_ID, value = "B") } },
            { assertFailsWith<IllegalArgumentException> { last.move(bob, ts = Long.MAX_VALUE, node = a, newParent = ROOT_ID) } },
            { assertEquals(ROOT_ID, last.parentOf(a), "and it can still be read") },
        )
    }

    @Test
    fun `a state with a move at the highest number does not decode`() {
        val good = Json.encodeToString(trees, MovableTree.empty<String>().addNode(alice, ts = 7L, parent = ROOT_ID, value = "A").tree)
        val bad = good.replace("\"ts\":7", "\"ts\":${Long.MAX_VALUE}")
        assertEquals(1, Json.decodeFromString(trees, good).moveLogSize, "rig")
        check(bad != good) { "rig: $good" }
        val refusal = runCatching { Json.decodeFromString(trees, bad) }.exceptionOrNull()
        check(refusal is IllegalArgumentException || refusal is SerializationException) { "was $refusal" }
    }

    private fun MovableTree<String>.compactAll(): Pair<MovableTree<String>, MoveTreeCompact>? {
        val all = VersionVector.of(causalDots().groupBy { it.replica }.mapValues { (_, dots) -> dots.maxOf { it.seq } })
        return compact(stableCut = all, frontierMax = all, delivered = all)
    }
}
