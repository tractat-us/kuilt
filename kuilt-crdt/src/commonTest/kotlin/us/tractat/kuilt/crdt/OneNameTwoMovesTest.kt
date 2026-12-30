package us.tractat.kuilt.crdt

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ByteArraySerializer
import kotlinx.serialization.builtins.nullable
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

    /** For the move after a lost one: the same time as that, or a later one. */
    private val secondTimes = listOf(1L, 9L)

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

    /** The first op makes the node, and the second moves it to where it is. Only the first has a value. */
    @Test
    fun `a new node and a move of that node merge to one state`() {
        val lost = stored.addNode(ann, parent = ROOT_ID, value = "x")
        val next = stored.move(ann, node = lost.nodeId, newParent = ROOT_ID).first

        assertMergesAlike(listOf(lost.tree, next, stored))
        assertNotEquals(lost.tree, next, "so whoever has one is told of the other")
    }

    /** Both nodes get the id `null:ann:1`. */
    @Test
    fun `a node without a value and one with the text null merge to one state`() {
        val without = MovableTree.empty<String?>().addNode(ann, parent = ROOT_ID, value = null).tree
        val withText = MovableTree.empty<String?>().addNode(ann, parent = ROOT_ID, value = "null").tree
        val serializer = MovableTree.serializer(String.serializer().nullable)

        val merged = listOf(without.piece(withText), withText.piece(without)).map { Cbor.encodeToByteArray(serializer, it).toHexString() }

        assertEquals(merged[0], merged[1])
    }

    /** A [ByteArray] does not compare by content. */
    @Test
    fun `a tree of byte arrays equals its decoded copy`() {
        val serializer = MovableTree.serializer(ByteArraySerializer())
        val tree = MovableTree.empty<ByteArray>().addNode(ann, parent = ROOT_ID, value = byteArrayOf(1)).tree

        assertEquals(tree, Cbor.decodeFromByteArray(serializer, Cbor.encodeToByteArray(serializer, tree)))
    }

    /** The later move replaces the first, so a clean-up lets go of their number, and both go. The last move is there because a clean-up keeps that one. */
    @Test
    fun `a clean-up that takes both moves gives all one tree`() = assertAll(
        *secondTimes.map { ts ->
            {
                val lost = stored.move(ann, node = n, newParent = p).first
                val next = stored.move(ann, ts = ts, node = n, newParent = q).first
                val both = lost.piece(next).move(ann, node = q, newParent = p).first
                assertCleansUpAlike(both, lost, next, message = "second time from $ts", n to ROOT_ID)
            }
        }.toTypedArray(),
    )

    /** Bob's lost move would have made a cycle. The clean-up lets go of Ann's move, which was the reason, and so his counts. */
    @Test
    fun `a clean-up that brings a lost move into effect gives all one tree`() = assertAll(
        *secondTimes.map { ts ->
            {
                val qBelowN = stored.move(ann, node = q, newParent = n).first
                val lost = qBelowN.move(bob, node = n, newParent = q).first
                val next = qBelowN.move(bob, ts = ts, node = q, newParent = p).first
                assertCleansUpAlike(lost.piece(next), lost, next, message = "second time from $ts", n to q)
            }
        }.toTypedArray(),
    )

    /** Every law of a merge, over states with times and numbers used more than once and with some of them cleaned up. */
    @Test
    fun `three states merge to one state in every order and grouping`() {
        val doubled = (0 until SEEDS).count { seed ->
            val states = randomStates(Random(seed))
            assertMergesToOneState(states, "seed $seed")
            states.reduce { a, b -> a.piece(b) }.logForTest().groupBy { it.ts to it.replica }.any { it.value.size > 1 }
        }
        assertTrue(doubled > SEEDS / 3, "only $doubled histories have a name twice")
    }

    @Test
    fun `whatever is merged reads like its bytes`() = repeat(SEEDS) { seed ->
        merges(randomStates(Random(seed))).forEach { assertReadsLikeItsBytes(it, "seed $seed") }
    }

    @Test
    fun `whatever is cleaned up reads like its bytes and merges to one state`() {
        val cleanedUp = (0 until SEEDS).count { seed ->
            val random = Random(seed)
            val states = randomStates(random)
            val merged = states.reduce { a, b -> a.piece(b) }
            val cut = VersionVector.of(listOf(ann, bob).associateWith { 1L + random.nextInt(3) })
            val (after, cleanUp) = merged.compact(cut, cut, cut) ?: return@count false
            assertReadsLikeItsBytes(after, "seed $seed")
            assertEquals(merged.applyCompact(cleanUp).effectiveParentsForTest(), after.effectiveParentsForTest(), "seed $seed: a peer")
            assertMergesAlike(listOf(after, states[0], states[1]), "seed $seed")
            true
        }
        assertTrue(cleanedUp > SEEDS / 10, "only $cleanedUp histories have a clean-up")
    }

    /** In both tests number 4 of Ann is the one that goes. */
    private fun assertCleansUpAlike(
        both: MovableTree<String>,
        lost: MovableTree<String>,
        next: MovableTree<String>,
        message: String,
        place: Pair<String, String>,
    ) {
        val all = VersionVector.of(both.causalDots().groupBy { it.replica }.mapValues { (_, dots) -> dots.maxOf { it.seq } })

        val (after, cleanUp) = assertNotNull(both.compact(all, all, all), message)

        assertAll(
            { assertEquals(setOf(Dot(ann, 4L)), cleanUp.droppedDots, "rig, $message") },
            { assertReadsLikeItsBytes(after, message) },
            { assertEquals(place.second, after.parentOf(place.first), message) },
            { assertEquals(after.effectiveParentsForTest(), both.applyCompact(cleanUp).effectiveParentsForTest(), "a peer, $message") },
            { assertMergesAlike(listOf(after, lost, next), message) },
        )
    }

    private fun assertMergesAlike(states: List<MovableTree<String>>, message: String = "") {
        assertMergesToOneState(states, message)
        merges(states).forEach { assertReadsLikeItsBytes(it, message) }
    }

    /** Looks at the bytes alone. */
    private fun assertMergesToOneState(states: List<MovableTree<String>>, message: String) {
        val merged = merges(states)
        merged.forEach { tree ->
            assertEquals(bytes(merged[0]), bytes(tree), message)
            assertEquals(bytes(tree), bytes(tree.piece(states[0])), "$message: once more")
        }
    }

    private fun merges(states: List<MovableTree<String>>): List<MovableTree<String>> =
        states.permutations().flatMap { (a, b, c) -> listOf(a.piece(b).piece(c), a.piece(b.piece(c))) }

    private fun assertReadsLikeItsBytes(tree: MovableTree<String>, message: String = "") =
        assertEquals(Cbor.decodeFromByteArray(trees, Cbor.encodeToByteArray(trees, tree)).effectiveParentsForTest(), tree.effectiveParentsForTest(), message)

    private fun bytes(tree: MovableTree<String>): String = Cbor.encodeToByteArray(trees, tree).toHexString()

    private fun <T> List<T>.permutations(): List<List<T>> =
        if (size < 2) listOf(this) else flatMapIndexed { index, first -> (take(index) + drop(index + 1)).permutations().map { listOf(first) + it } }

    private fun move(ts: Long, seq: Long, node: String, parent: String, by: ReplicaId = ann, value: String? = null) =
        MoveOp(ts, by, node, parent, value, seq)

    private fun randomStates(random: Random) = List(3) { randomState(random) }

    /** Few times, numbers and nodes, so that names meet. */
    private fun randomState(random: Random): MovableTree<String> {
        val nodes = listOf("n", "p", "q")
        val ops = List(random.nextInt(4)) {
            move(
                ts = 1L + random.nextInt(3),
                seq = 1L + random.nextInt(3),
                node = nodes.random(random),
                parent = (nodes + ROOT_ID).random(random),
                by = listOf(ann, bob).random(random),
                value = if (random.nextBoolean()) "v" else null,
            )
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

    private companion object {
        const val SEEDS = 3_000
    }
}
