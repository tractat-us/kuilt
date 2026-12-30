package us.tractat.kuilt.crdt

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.cbor.Cbor
import us.tractat.kuilt.crdt.MovableTree.Companion.ROOT_ID
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

// not wire vectors: states with one name for two moves

/**
 * Two moves under one name end the same for everybody, whatever order they arrive in (#4968).
 *
 * An app that sends a move, dies before it stores it and goes on under the same id gives the next move the same
 * time and number. [ReplicaId] forbids that, and nothing can stop it.
 */
@OptIn(ExperimentalSerializationApi::class)
class OneNameTwoMovesTest {
    private val ann = ReplicaId("ann")
    private val bob = ReplicaId("bob")
    private val trees = MovableTree.serializer(String.serializer())

    private val withP = MovableTree.empty<String>().addNode(ann, parent = ROOT_ID, value = "p")
    private val withQ = withP.tree.addNode(ann, parent = ROOT_ID, value = "q")
    private val withN = withQ.tree.addNode(ann, parent = ROOT_ID, value = "n")
    private val stored = withN.tree
    private val p = withP.nodeId
    private val q = withQ.nodeId
    private val n = withN.nodeId

    @Test
    fun `two moves of one name end at one place`() {
        val lost = stored.move(ann, node = n, newParent = p).first
        val next = stored.move(ann, node = n, newParent = q).first

        assertAll(
            { assertEquals(bytes(lost.piece(next)), bytes(next.piece(lost))) },
            { assertEquals(lost.piece(next).parentOf(n), next.piece(lost).parentOf(n)) },
            { assertNotEquals(lost, next, "they are two states, so whoever has one is told of the other") },
        )
    }

    @Test
    fun `a new node and a move of one name both count`() {
        val lost = stored.addNode(ann, parent = p, value = "x")
        val next = stored.move(ann, node = n, newParent = q).first

        val merged = listOf(lost.tree.piece(next), next.piece(lost.tree))

        assertEquals(listOf(p to q, p to q), merged.map { it.parentOf(lost.nodeId) to it.parentOf(n) })
    }

    /** Ann lost two moves. Bob holds what she wrote after that, at the time of the second, and now the second arrives by itself. */
    @Test
    fun `a tree reads like its own bytes when a move arrives at a time that it has`() {
        val late = stored.move(ann, node = q, newParent = p).first.move(ann, node = n, newParent = p).second
        val held = stored.piece(stored.move(bob, node = q, newParent = p).second).move(ann, node = n, newParent = q).first

        assertReadsLikeItsBytes(held.piece(late))
    }

    /** Ann's two moves have one time and the numbers 4 and 5. Whoever has cleaned up has let go of number 5 alone. */
    @Test
    fun `whoever has cleaned up one of them does not decide by when they are heard`() {
        val five = tree(listOf(move(4, 5, "n", "p")))
        val four = tree(listOf(move(4, 4, "n", "q")))
        val cleanedUp = tree(emptyList(), setOf(Dot(ann, 5L)))

        assertMergesAlike(listOf(five, four, cleanedUp))
    }

    /** Both moves have the number 4 too, and the later one replaces the first. So a clean-up lets go of that number. */
    @Test
    fun `a clean-up past two moves of one name reads like its bytes and gives all one tree`() {
        val lost = stored.move(ann, node = n, newParent = p).first
        val next = stored.move(ann, node = n, newParent = q).first
        val both = lost.piece(next).move(ann, node = q, newParent = p).first
        val all = VersionVector.of(mapOf(ann to 5L))

        val (after, cleanUp) = assertNotNull(both.compact(all, all, all))

        assertAll(
            { assertEquals(setOf(Dot(ann, 4L)), cleanUp.droppedDots, "rig") },
            { assertReadsLikeItsBytes(after) },
            { assertReadsLikeItsBytes(next.applyCompact(cleanUp)) },
            { assertMergesAlike(listOf(after, lost, next)) },
        )
    }

    /** Every law of a merge, over states with times and numbers used more than once and with some of them cleaned up. */
    @Test
    fun `three states merge alike in every order and grouping`() {
        var doubled = 0
        repeat(3_000) { seed ->
            val random = Random(seed)
            val states = List(3) { randomState(random) }
            assertMergesAlike(states, "seed $seed")
            val merged = states.reduce { a, b -> a.piece(b) }
            if (merged.logForTest().groupBy { it.ts to it.replica }.any { it.value.size > 1 }) doubled++
        }
        assertTrue(doubled > 1_000, "only $doubled histories have a name twice")
    }

    private fun assertMergesAlike(states: List<MovableTree<String>>, message: String = "") {
        val merged = states.permutations().flatMap { (a, b, c) -> listOf(a.piece(b).piece(c), a.piece(b.piece(c))) }
        merged.forEach { tree ->
            assertEquals(bytes(merged[0]), bytes(tree), message)
            assertEquals(merged[0].effectiveParentsForTest(), tree.effectiveParentsForTest(), "$message: places")
            assertReadsLikeItsBytes(tree, message)
            assertEquals(bytes(tree), bytes(tree.piece(states[0])), "$message: once more")
        }
    }

    private fun assertReadsLikeItsBytes(tree: MovableTree<String>, message: String = "") =
        assertEquals(Cbor.decodeFromByteArray(trees, Cbor.encodeToByteArray(trees, tree)).effectiveParentsForTest(), tree.effectiveParentsForTest(), message)

    private fun bytes(tree: MovableTree<String>): String = Cbor.encodeToByteArray(trees, tree).toHexString()

    private fun <T> List<T>.permutations(): List<List<T>> =
        if (size < 2) listOf(this) else flatMapIndexed { index, first -> (take(index) + drop(index + 1)).permutations().map { listOf(first) + it } }

    private fun move(ts: Long, seq: Long, node: String, parent: String, by: ReplicaId = ann) = MoveOp<String>(ts, by, node, parent, value = null, seq)

    /** Few times, numbers and nodes, so that names meet. */
    private fun randomState(random: Random): MovableTree<String> {
        val nodes = listOf("n", "p", "q")
        val ops = List(random.nextInt(4)) {
            move(1L + random.nextInt(3), 1L + random.nextInt(3), nodes.random(random), (nodes + ROOT_ID).random(random), listOf(ann, bob).random(random))
        }
        val gone = List(random.nextInt(2)) { Dot(listOf(ann, bob).random(random), 1L + random.nextInt(3)) }.toSet()
        return tree(ops, gone)
    }

    /** What a device holds after it has heard of [ops] one by one, and of the clean-up of [gone]. */
    private fun tree(ops: List<MoveOp<String>>, gone: Set<Dot> = emptySet()): MovableTree<String> =
        ops.map { state(Fields(listOf(it), mapOf(it.replica to it.seq), emptySet())) }
            .fold(state(Fields(emptyList(), emptyMap(), gone))) { tree, op -> tree.piece(op) }

    private fun state(fields: Fields): MovableTree<String> = Cbor.decodeFromByteArray(trees, Cbor.encodeToByteArray(Fields.serializer(), fields))

    /** The fields of a [MovableTree], which no app can write by hand. */
    @Serializable
    private class Fields(val log: List<MoveOp<String>>, val seqByReplica: Map<ReplicaId, Long>, val compactedDots: Set<Dot>)
}
