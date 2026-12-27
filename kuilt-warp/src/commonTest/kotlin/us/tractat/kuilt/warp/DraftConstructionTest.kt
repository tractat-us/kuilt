package us.tractat.kuilt.warp

import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * What the public [Draft] constructor accepts (#3015).
 *
 * [Draft.combine] and the path builders number new nodes from `nodes.size`, which is unique only when
 * the ids already in the draft are `0, 1, 2, …`. Two one-node drafts with the ids 2 and 1 used to
 * combine into the ids `[2, 2]`.
 */
class DraftConstructionTest {

    private fun node(id: Int, vararg predecessors: Int): DraftNode =
        DraftNode(
            id = NodeId(id),
            stage = if (predecessors.isEmpty()) DraftStage.Source(OpId("source.$id")) else DraftStage.Map(OpId("map.$id")),
            predecessors = predecessors.map { NodeId(it) }.toSet(),
        )

    @Test
    fun refusesIdsThatAreNotThePositionInTheList() {
        assertAll(
            { assertFailsWith<IllegalArgumentException>("sparse") { Draft<Unit>(listOf(node(2))) } },
            { assertFailsWith<IllegalArgumentException>("a gap") { Draft<Unit>(listOf(node(0), node(2, 0))) } },
            { assertFailsWith<IllegalArgumentException>("a duplicate") { Draft<Unit>(listOf(node(0), node(0))) } },
        )
    }

    @Test
    fun refusesAPredecessorThatIsNotEarlierInTheList() {
        assertAll(
            { assertFailsWith<IllegalArgumentException>("a later node") { Draft<Unit>(listOf(node(0, 1), node(1))) } },
            { assertFailsWith<IllegalArgumentException>("itself") { Draft<Unit>(listOf(node(0, 0))) } },
            { assertFailsWith<IllegalArgumentException>("no such node") { Draft<Unit>(listOf(node(0), node(1, 7))) } },
            { assertFailsWith<IllegalArgumentException>("a negative id") { Draft<Unit>(listOf(node(0), node(1, -1))) } },
        )
    }

    @Test
    fun acceptsABranchingGraphInTopologicalOrder() {
        val diamond = listOf(node(0), node(1, 0), node(2, 0), node(3, 1, 2))
        assertEquals(diamond, Draft<Unit>(diamond).nodes)
    }

    @Test
    fun clearingTheCallersListLeavesTheDraftAlone() {
        val callers = mutableListOf(node(0), node(1, 0))
        val draft = Draft<Unit>(callers)
        callers.clear()
        assertEquals(listOf(node(0), node(1, 0)), draft.nodes)
    }

    @Test
    fun changingTheCallersPredecessorSetLeavesTheDraftAlone() {
        val callers = mutableSetOf(NodeId(0))
        val draft = Draft<Unit>(listOf(node(0), node(1, 0).copy(predecessors = callers)))
        callers.add(NodeId(9))
        assertEquals(setOf(NodeId(0)), draft.nodes[1].predecessors)
    }
}
