package us.tractat.kuilt.heddle

import us.tractat.kuilt.heddle.TopologyDocument.Group
import us.tractat.kuilt.heddle.TopologyDocument.Lane
import us.tractat.kuilt.heddle.TopologyDocument.ChildTemplate as Template
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull

/**
 * [laneToGroup] and [groupToLane], the two edits that change a node's kind (#4322), one property
 * per test. The other edits are in [TopologyDocumentEditsTest].
 */
class TopologyDocumentKindEditsTest {

    /** Every carried field away from its default, so a field dropped on the way reads back as the default and differs. */
    private val settings = mapOf("match" to "branch:main")
    private val lane = Lane("batch", "3/2", 4L, settings)
    private val emptyGroup = Group("batch", "3/2", emptyList(), template = null, maxConcurrent = 4L, appSettings = settings)

    private fun docWith(node: TopologyDocument.Node) = TopologyDocument(
        "pool",
        listOf(
            Group("acme", "3", listOf(Lane("interactive"), node)),
            Group("hobby", children = listOf(Lane("batch"))),
        ),
    )

    private fun TopologyDocument.at(vararg path: Int): TopologyDocument.Node =
        path.drop(1).fold(children[path.first()]) { node, index -> (node as Group).children[index] }

    @Test
    fun aLaneBecomesAGroupWithEveryFieldItHad() {
        val fallback = Lane("x")
        val edited = assertIs<TopologyEdit.Edited>(docWith(lane).laneToGroup(listOf(0, 1)))
        val group = assertIs<Group>(edited.document.at(0, 1))
        assertAll(
            // The rig: every carried field differs from a new node's, so losing one shows.
            { assertNotEquals(fallback.weight, lane.weight) },
            { assertNotEquals(fallback.maxConcurrent, lane.maxConcurrent) },
            { assertNotEquals(fallback.appSettings, lane.appSettings) },
            { assertEquals("batch", group.name) },
            { assertEquals("3/2", group.weight) },
            { assertEquals(4L, group.maxConcurrent) },
            { assertEquals(settings, group.appSettings) },
            { assertEquals(emptyList(), group.children) },
            { assertEquals(null, group.template) },
            { assertEquals(listOf(0, 1), edited.path) },
            { assertEquals(docWith(emptyGroup), edited.document, "nothing else in the document changed") },
        )
    }

    @Test
    fun anEmptyGroupBecomesALaneWithEveryFieldItHad() {
        val fallback = Group("x")
        val edited = assertIs<TopologyEdit.Edited>(docWith(emptyGroup).groupToLane(listOf(0, 1)))
        val becameLane = assertIs<Lane>(edited.document.at(0, 1))
        assertAll(
            { assertNotEquals(fallback.weight, emptyGroup.weight) },
            { assertNotEquals(fallback.maxConcurrent, emptyGroup.maxConcurrent) },
            { assertNotEquals(fallback.appSettings, emptyGroup.appSettings) },
            { assertEquals("batch", becameLane.name) },
            { assertEquals("3/2", becameLane.weight) },
            { assertEquals(4L, becameLane.maxConcurrent) },
            { assertEquals(settings, becameLane.appSettings) },
            { assertEquals(listOf(0, 1), edited.path) },
            { assertEquals(docWith(lane), edited.document, "nothing else in the document changed") },
        )
    }

    @Test
    fun eachEditUndoesTheOther() {
        val there = assertIs<TopologyEdit.Edited>(docWith(lane).laneToGroup(listOf(0, 1)))
        val back = assertIs<TopologyEdit.Edited>(there.document.groupToLane(listOf(0, 1)))
        assertEquals(docWith(lane), back.document)
    }

    @Test
    fun aChangeOfKindKeepsHistoryEitherWay() {
        assertAll(
            { assertEquals(TopologyEdit.History.KEPT, assertIs<TopologyEdit.Edited>(docWith(lane).laneToGroup(listOf(0, 1))).history) },
            { assertEquals(TopologyEdit.History.KEPT, assertIs<TopologyEdit.Edited>(docWith(emptyGroup).groupToLane(listOf(0, 1))).history) },
        )
    }

    /**
     * The new group has no children and no template until another edit gives it one, which
     * [Topology.from] reports as an empty group at its path. Given a template, the tree is valid
     * again, and [Topology.changesTo] lists only changes that keep history.
     */
    @Test
    fun theNewGroupIsEmptyUntilATemplateOrAChildIsAdded() {
        val start = docWith(lane)
        val grown = assertIs<TopologyEdit.Edited>(start.laneToGroup(listOf(0, 1))).document
        val problem = assertIs<TopologyParse.Invalid>(Topology.from(grown)).problems.single()
        val templated = assertIs<TopologyEdit.Edited>(grown.setTemplate(listOf(0, 1), Template("2"))).document
        val before = assertIs<TopologyParse.Valid>(Topology.from(start)).topology
        val after = assertIs<TopologyParse.Valid>(Topology.from(templated)).topology
        val changes = before.changesTo(after)
        assertAll(
            { assertEquals(TopologyProblem.Kind.EMPTY_GROUP, problem.kind) },
            { assertEquals(listOf(0, 1), problem.path) },
            { assertEquals(listOf("lane to group", "template added"), changes.map { it.label }) },
            { assertEquals(listOf(TopologyChange.SaveEffect.KEPT), changes.map { it.saveEffect }.distinct()) },
        )
    }

    private val TopologyChange.label: String
        get() = when (this) {
            is TopologyChange.LaneBecameGroup -> "lane to group"
            is TopologyChange.TemplateAdded -> "template added"
            else -> toString()
        }

    @Test
    fun laneToGroupIsRefusedAtTheRootWhereNothingIsAndOnAGroup() {
        val doc = docWith(lane)
        assertAll(
            { assertEquals(TopologyEdit.AtRoot, doc.laneToGroup(emptyList())) },
            { assertEquals(TopologyEdit.NoSuchNode(listOf(0, 2)), doc.laneToGroup(listOf(0, 2))) },
            { assertEquals(TopologyEdit.NoSuchNode(listOf(0, 1, 0)), doc.laneToGroup(listOf(0, 1, 0))) },
            { assertEquals(TopologyEdit.NoSuchNode(listOf(-1)), doc.laneToGroup(listOf(-1))) },
            { assertEquals(TopologyEdit.NotALane(listOf(0)), doc.laneToGroup(listOf(0))) },
            // An empty group is a group all the same.
            { assertEquals(TopologyEdit.NotALane(listOf(0, 1)), docWith(emptyGroup).laneToGroup(listOf(0, 1))) },
        )
    }

    @Test
    fun groupToLaneIsRefusedAtTheRootWhereNothingIsAndOnALane() {
        val doc = docWith(emptyGroup)
        assertAll(
            { assertEquals(TopologyEdit.AtRoot, doc.groupToLane(emptyList())) },
            { assertEquals(TopologyEdit.NoSuchNode(listOf(0, 2)), doc.groupToLane(listOf(0, 2))) },
            { assertEquals(TopologyEdit.NoSuchNode(listOf(0, 1, 0)), doc.groupToLane(listOf(0, 1, 0))) },
            { assertEquals(TopologyEdit.NotAGroup(listOf(0, 0)), doc.groupToLane(listOf(0, 0))) },
        )
    }

    @Test
    fun groupToLaneIsRefusedForAGroupWithChildrenOrATemplate() {
        val withChild = docWith(emptyGroup.copy(children = listOf(Lane("x"))))
        val withTemplate = docWith(emptyGroup.copy(template = Template()))
        assertAll(
            { assertEquals(TopologyEdit.NotEmpty(listOf(0, 1)), withChild.groupToLane(listOf(0, 1))) },
            { assertEquals(TopologyEdit.NotEmpty(listOf(0, 1)), withTemplate.groupToLane(listOf(0, 1))) },
            { assertEquals(TopologyEdit.NotEmpty(listOf(0)), withChild.groupToLane(listOf(0))) },
        )
    }

    /**
     * [TopologyEdit.History.KEPT] is what [LocalHeddle.apply] does: a node whose kind changes keeps
     * its inbound edge, and the virtual service it has had on it, both ways. A rename, by
     * contrast, gives the node a new edge (see [TopologyEdit.History.REPLACED]).
     */
    @Test
    fun applyKeepsTheNodesEdgeAndItsServiceThroughAChangeOfKind() {
        fun tree(batchIsGroup: Boolean) = Topology(
            "pool",
            listOf(
                if (batchIsGroup) Topology.Group("batch", Weight.of(2), emptyList(), Topology.ChildTemplate(Weight.ONE)) else Topology.Lane("batch", Weight.of(2)),
                Topology.Lane("other"),
            ),
        )
        val lanes = tree(batchIsGroup = false)
        val batch = lanes.groupId("batch")
        val other = lanes.groupId("other")
        val h = LocalHeddle.bootWhole(lanes, LocalPolicy(defaultReservation = 2L), epoch = 0L).also { it.reconcileCapacity(4L) }
        repeat(6) {
            val lease = h.lease(setOf(batch, other), reservation = 2L, startedAt = it.toLong())
            h.complete(lease.id, 2L, waiting = emptySet())
        }
        fun edge() = assertNotNull(h.snapshot().ledger.lineageOf(batch)).single()
        val edgeAsLane = edge()
        val servedAsLane = assertNotNull(h.snapshot().ledger.virtualService(edgeAsLane))
        val grown = h.apply(tree(batchIsGroup = true), generation = 1L)
        val edgeAsGroup = edge()
        val servedAsGroup = h.snapshot().ledger.virtualService(edgeAsGroup)
        val shrunk = h.apply(lanes, generation = 2L)
        assertAll(
            { assertNotEquals(Rational.ZERO, servedAsLane, "the rig: batch has had service to keep") },
            { assertEquals(emptyList(), grown.refusals) },
            { assertEquals(edgeAsLane, edgeAsGroup, "the lane's edge is the group's") },
            { assertEquals(servedAsLane, servedAsGroup) },
            { assertEquals(emptyList(), shrunk.refusals) },
            { assertEquals(edgeAsLane, edge(), "and the lane's again") },
            { assertEquals(servedAsLane, h.snapshot().ledger.virtualService(edge())) },
        )
    }
}
