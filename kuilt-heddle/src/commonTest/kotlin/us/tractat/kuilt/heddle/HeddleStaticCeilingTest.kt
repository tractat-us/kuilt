package us.tractat.kuilt.heddle

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * A ceiling across peers on a static [HeddleNode] (#3813, design §11.2, slice 2): the permits a
 * `heddleStatic` bootstrap splits per peer, the check in `attempt`, [ReserveOutcome.AtCeiling], the
 * wake a released permit raises beneath its capped group, and the no-jump rule at that group. No
 * permit moves between peers yet: lending is the next slice.
 *
 * The tree is `root → team → {a, b}`, with the ceiling on `team`, so every reservation here is
 * *beneath* the capped group rather than at it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class HeddleStaticCeilingTest {

    private val root = GroupId("root")
    private val team = GroupId("team")
    private val a = GroupId("a")
    private val b = GroupId("b")
    private val eTeam = AttachmentId("e-team")
    private val eA = AttachmentId("e-a")
    private val eB = AttachmentId("e-b")
    private val topology: List<AttachmentRecord> = listOf(
        AttachmentRecord(eTeam, root, team, Weight.ONE),
        AttachmentRecord(eA, team, a, Weight.ONE),
        AttachmentRecord(eB, team, b, Weight.ONE),
    )

    /** [peers] peers, each minted 1 000 at the root, with `team` capped at [split] (peer index → permits). */
    private suspend fun TestScope.cluster(peers: Int, split: Map<Int, Long>): StaticCluster =
        staticCluster(
            root,
            peers = peers,
            mint = (0 until peers).associateWith { 1_000L },
            topology = topology,
            permits = mapOf(team to split),
        ).also { it.pump() }

    /** Delegate holdings down to both lanes on peer [i], through its own `schedule`, so holdings never bind. */
    private fun StaticCluster.fund(i: Int) {
        val node = peers[i].node
        node.advertise(eTeam, Demand(targetOutstanding = 400L, maximumUsefulGrant = 400L))
        node.schedule(root)
        node.advertise(eA, Demand(targetOutstanding = 200L, maximumUsefulGrant = 200L))
        node.advertise(eB, Demand(targetOutstanding = 200L, maximumUsefulGrant = 200L))
        node.schedule(team)
        pump()
        check(node.ledger.value.holdings(a, node.self) >= 10L && node.ledger.value.holdings(b, node.self) >= 10L) {
            "rig: the lanes were not funded: a=${node.ledger.value.holdings(a, node.self)} b=${node.ledger.value.holdings(b, node.self)}"
        }
    }

    @Test
    fun aReserveBeneathACappedGroupAtItsAllowanceAnswersAtCeiling() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val c = cluster(peers = 1, split = mapOf(0 to 2L))
        c.fund(0)
        val node = c.peers[0].node
        val first = node.reserve(a, 1L)
        val second = node.reserve(b, 1L)
        val third = node.reserve(a, 1L)
        assertAll(
            { assertIs<ReserveOutcome.Reserved>(first) },
            { assertIs<ReserveOutcome.Reserved>(second) },
            { assertEquals(ReserveOutcome.AtCeiling(team, limit = 2L, held = 2L), third) },
            { assertEquals(1L, node.earmarked(a), "the refused reserve earmarked nothing") },
        )
    }
}
