@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.quilter

import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.crdt.Fugue
import us.tractat.kuilt.crdt.MovableTree
import us.tractat.kuilt.crdt.Patch
import us.tractat.kuilt.crdt.Quilted
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.crdt.Rga
import us.tractat.kuilt.crdt.RgaId
import us.tractat.kuilt.crdt.VersionVector
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A compaction that is too large for one message goes in several, and drops the same (#3144). One where nothing fits leaves
 * the state as it is, and does not end the app's scope.
 */
class CompactionInPartsTest {
    private val author = ReplicaId("author")
    private val other = ReplicaId("other")
    private val vv = VersionVector.of(mapOf(author to 1_000L, other to 1_000L))
    private val covered = MutableStateFlow(CutFrontier(vv, vv))

    @Test
    fun rga(): TestResult {
        val typed = (1..REMOVED).fold(Rga.empty<String>()) { list, n -> list.insertAfter(author, RgaId.HEAD, "$n").first }
        return compacts(
            state = (1..REMOVED).fold(typed) { list, _ -> checkNotNull(list.removeAt(0)).first },
            whole = { it.compact(vv)?.first },
            sizeOf = { it.causalDots().size },
        ) { state, scope, apply -> RgaGcCoordinator(state, covered, apply, scope = scope) }
    }

    @Test
    fun fugue(): TestResult {
        val typed = (1..REMOVED).fold(Fugue.empty<String>()) { list, n -> list.insertAt(author, 0, "$n").first }
        return compacts(
            state = (1..REMOVED).fold(typed) { list, _ -> checkNotNull(list.removeAt(0)).first },
            whole = { it.compact(vv)?.first },
            sizeOf = { it.causalDots().size },
        ) { state, scope, apply -> FugueGcCoordinator(state, covered, apply, scope) }
    }

    /** A goes under B, then the other puts B under A, which is skipped, then A goes to the root, again and again. Without the first of the three, the second counts. */
    @Test
    fun movableTree(): TestResult {
        val (withA, a) = MovableTree.empty<String>().addNode(author, parent = MovableTree.ROOT_ID, value = "a")
        val (withBoth, b) = withA.addNode(author, parent = MovableTree.ROOT_ID, value = "b")
        val moves = listOf(Triple(author, a, b), Triple(other, b, a), Triple(author, a, MovableTree.ROOT_ID))
        return compacts(
            state = (0..REMOVED).fold(withBoth) { tree, n -> moves[n % 3].let { (by, node, to) -> tree.move(by, node = node, newParent = to).first } },
            whole = { it.compact(vv, vv, vv)?.first },
            sizeOf = { it.causalDots().size },
            read = { tree -> listOf(a, b).map(tree::parentOf) },
        ) { state, scope, apply -> MovableTreeGcCoordinator(state, covered, MutableStateFlow(vv), apply, scope = scope) }
    }

    private fun <S> compacts(
        state: S,
        whole: (S) -> S?,
        sizeOf: (S) -> Int,
        read: (S) -> Any = { },
        coordinator: (StateFlow<S>, CoroutineScope, (Patch<S>) -> Unit) -> AutoCloseable,
    ): TestResult where S : Quilted<S> = runTest {
        val uncaught = mutableListOf<Throwable>()
        val scope = CoroutineScope(backgroundScope.coroutineContext + CoroutineExceptionHandler { _, e -> uncaught += e })
        var refusals = 0
        suspend fun under(limit: Int): Pair<S, List<Int>> {
            val flow = MutableStateFlow(state)
            val sizes = mutableListOf<Int>()
            coordinator(flow, scope) { patch ->
                val size = sizeOf(patch.delta)
                if (size > limit) {
                    refusals++
                    throw WriteTooLarge(size, limit)
                }
                sizes += size
                flow.value = flow.value.piece(patch.delta)
                assertEquals(read(state), read(flow.value), "after each part")
            }.use { runCurrent() }
            return flow.value to sizes
        }
        val inOne = under(REMOVED + 2)
        val inParts = under(3)
        val refusalsInParts = refusals
        val notAtAll = under(0)
        assertAll(
            { assertEquals(1, inOne.second.size, "rig: one compaction with no limit, of ${inOne.second}") },
            { assertEquals(whole(state), inOne.first) },
            { assertEquals(inOne.first, inParts.first, "the same state") },
            { assertEquals(inOne.second.sum(), inParts.second.sum(), "each once: ${inParts.second}") },
            { assertTrue(refusalsInParts < inParts.second.size, "it halves once, not anew for each part: $refusalsInParts") },
            { assertEquals(state, notAtAll.first) },
            { assertEquals(emptyList(), uncaught) },
        )
    }

    private companion object {
        const val REMOVED = 10
    }
}
