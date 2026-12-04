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
        // Demand is the edge's whole outstanding, every peer's grants included, so each peer funded asks for more.
        val scale = (i + 1).toLong()
        node.advertise(eTeam, Demand(targetOutstanding = 400L * scale, maximumUsefulGrant = 400L))
        node.schedule(root)
        node.advertise(eA, Demand(targetOutstanding = 200L * scale, maximumUsefulGrant = 200L))
        node.advertise(eB, Demand(targetOutstanding = 200L * scale, maximumUsefulGrant = 200L))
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

    @Test
    fun aCompleteBeneathTheCeilingFreesItsPermit() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val c = cluster(peers = 1, split = mapOf(0 to 1L))
        c.fund(0)
        val node = c.peers[0].node
        val held = assertIs<ReserveOutcome.Reserved>(node.reserve(a, 1L)).id
        val refused = node.reserve(b, 1L)
        node.complete(held, 1L)
        assertAll(
            { assertEquals(ReserveOutcome.AtCeiling(team, limit = 1L, held = 1L), refused, "the rig: the one permit was in use") },
            { assertIs<ReserveOutcome.Reserved>(node.reserve(b, 1L), "the complete at a freed the permit for b") },
        )
    }

    /** A reason the leaf cannot be reserved against comes first, then the ceiling, then holdings (design §11.2). */
    @Test
    fun atCeilingFollowsAnUnreservableLeafAndPrecedesNoHoldings() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        // A ceiling of 0 pauses `team`, and nothing is funded, so the lanes also hold nothing.
        val c = cluster(peers = 1, split = mapOf(0 to 0L))
        val node = c.peers[0].node
        assertAll(
            { assertEquals(ReserveOutcome.NoHoldings, node.reserve(team, 1L), "team has active children: not reservable at all") },
            { assertEquals(ReserveOutcome.AtCeiling(team, limit = 0L, held = 0L), node.reserve(a, 1L), "a ceiling of 0 says so over holdings") },
            { assertEquals(0L, node.ledger.value.holdings(a, node.self), "the rig: a holds nothing, so NoHoldings was also true") },
        )
    }

    /**
     * The wider wake: a waiter at `a` held at `team` is woken by a complete at `b`, a different leaf
     * beneath the same ceiling. Without it only `b`'s queue would hear the release.
     */
    @Test
    fun aCompleteAtOneLeafWakesAWaiterHeldAtTheCeilingAtAnother() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val c = cluster(peers = 1, split = mapOf(0 to 1L))
        c.fund(0)
        val node = c.peers[0].node
        val atB = assertIs<ReserveOutcome.Reserved>(node.reserve(b, 1L)).id
        val waiter = async { node.awaitReserve(a, 1L) }
        runCurrent()
        assertAll(
            { assertEquals(1, node.waitersForTest, "the rig: the waiter at a is held") },
            { assertFalse(waiter.isCompleted) },
        )
        node.complete(atB, 1L)
        runCurrent()
        assertAll(
            { assertTrue(waiter.isCompleted, "the complete at b woke the waiter at a") },
            { assertIs<ReserveOutcome.Reserved>(waiter.getCompleted()) },
            { assertEquals(0, node.waitersForTest) },
        )
    }

    /**
     * No-jump at the capped group: between a release and the woken waiter's turn, a plain reserve at
     * another leaf beneath the ceiling answers `AtCeiling` rather than take the freed permit.
     */
    @Test
    fun aReserveBeneathTheCeilingNeverJumpsAWaiterHeldThere() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val c = cluster(peers = 1, split = mapOf(0 to 1L))
        c.fund(0)
        val node = c.peers[0].node
        val atB = assertIs<ReserveOutcome.Reserved>(node.reserve(b, 1L)).id
        val waiter = async { node.awaitReserve(a, 1L) }
        runCurrent()
        node.complete(atB, 1L)
        // The waiter has been woken and has not run yet: the permit is free.
        val jumper = node.reserve(b, 1L)
        runCurrent()
        assertAll(
            { assertEquals(ReserveOutcome.AtCeiling(team, limit = 1L, held = 1L), jumper, "a reserve does not jump the waiter") },
            { assertIs<ReserveOutcome.Reserved>(waiter.getCompleted(), "the waiter took the freed permit") },
            { assertEquals(0L, node.earmarked(b), "nothing was reserved at b") },
        )
    }

    /**
     * Who takes a freed permit: the oldest waiter beneath the ceiling, whichever leaf completed. The
     * waiter at `b` is woken first, by its own leaf's release, and still yields to the older one at `a`.
     */
    @Test
    fun aFreedPermitGoesToTheOldestWaiterBeneathTheCeiling() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val c = cluster(peers = 1, split = mapOf(0 to 1L))
        c.fund(0)
        val node = c.peers[0].node
        val atB = assertIs<ReserveOutcome.Reserved>(node.reserve(b, 1L)).id
        val older = async { node.awaitReserve(a, 1L) }
        runCurrent()
        val younger = async { node.awaitReserve(b, 1L) }
        runCurrent()
        assertEquals(2, node.waitersForTest, "the rig: both wait")
        node.complete(atB, 1L)
        runCurrent()
        assertAll(
            { assertIs<ReserveOutcome.Reserved>(older.getCompleted(), "the older waiter, at a, took the permit") },
            { assertFalse(younger.isCompleted, "the younger waiter, at b, waits on") },
            { assertEquals(1L, node.earmarked(a)) },
            { assertEquals(0L, node.earmarked(b)) },
        )
        younger.cancel()
    }

    /**
     * Design §11.2 test 2, with no lending yet: three peers split a ceiling of 3 as 2/1/0, and a
     * partition changes nothing any of them may run. The cut-off peer's waiter stays held through the
     * cut and the heal, since no permit moves between peers until lending ships.
     */
    @Test
    fun aPartitionKeepsEachPeerToItsOwnPermits() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val c = cluster(peers = 3, split = mapOf(0 to 2L, 1 to 1L, 2 to 0L))
        (0..2).forEach { c.fund(it) }
        c.partition(1)
        c.pump()
        val (n0, n1, n2) = c.peers.map { it.node }
        val majority = listOf(n0.reserve(a, 1L), n0.reserve(b, 1L), n0.reserve(a, 1L), n2.reserve(a, 1L))
        val minority = listOf(n1.reserve(a, 1L), n1.reserve(b, 1L))
        val waiter = async { n1.awaitReserve(a, 1L) }
        runCurrent()
        c.heal(1)
        c.pump(1_000L)
        assertAll(
            { assertEquals(listOf(true, true, false, false), majority.map { it is ReserveOutcome.Reserved }, "peer 0 runs 2, peer 2 none") },
            { assertEquals(ReserveOutcome.AtCeiling(team, limit = 3L, held = 0L), majority[3]) },
            { assertEquals(listOf(true, false), minority.map { it is ReserveOutcome.Reserved }, "peer 1 runs 1") },
            { assertFalse(waiter.isCompleted, "no permit reaches peer 1's waiter: nothing is lent yet") },
            { assertEquals(1, c.peers.map { it.node.permitsForTest.value }.toSet().size, "every peer holds the same permits") },
            { assertEquals(0, c.peers.sumOf { it.node.permitFramesRefusedForTest }, "every peer was started with the same split") },
        )
        waiter.cancel()
    }
}
