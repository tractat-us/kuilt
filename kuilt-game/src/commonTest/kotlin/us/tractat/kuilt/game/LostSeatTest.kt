@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.game

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.raft.LeadershipLostException
import us.tractat.kuilt.raft.NodeId
import us.tractat.kuilt.raft.RaftRole
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** Past the host's pause before it tries again, and then a whole window. */
private val PAST_THE_RETRY = 1.seconds + PAST_THE_WINDOW

/**
 * A host can lose its leadership partway through replacing a player, and then it does not know
 * whether its last change landed. Once it leads again its own node can tell it, and every seat must
 * end either held by a player or open to a newcomer (#4636). A seat also must not wait for another
 * seat's replacement (#3097).
 */
class LostSeatTest {

    private suspend fun TestScope.liveTable(seatCount: Int): RiggedTable =
        riggedTable(seatCount, seated = seatCount, ReturnPolicy.FullMembership) { raw, seed -> livePeer(raw, seed) }

    private suspend fun RiggedTable.connect(name: String): Seam = loom.join(InMemoryTag(name))

    private val RiggedTable.voters: Set<NodeId> get() = node.membership.value.voters

    private val RiggedTable.admissionClosed: Set<NodeId>?
        get() = assertNotNull(session.lobbyPresence, "rig: the host has a lobby presence").admissionClosed.value

    @Test
    fun `a removal that stood opens the seat though the player came back`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val table = liveTable(seatCount = 3)
            val (returning, staying) = table.peers
            table.node.loseTheLeadOnNextChange(LeadershipLostException(), landing = true)
            // It is live, so it answers the host from here on, as a player whose link has healed does.
            table.session.lose(returning)
            advance(FRAME_TIME)
            assertEquals(setOf(table.hostId, staying), table.voters, "rig: the removal landed")

            table.node.setRole(RaftRole.Leader)
            advance(PAST_THE_RETRY)
            val closedWhileShort = table.admissionClosed
            val newcomer = livePeer(table.connect("newcomer"), seed = 9L)
            advance(PAST_THE_RETRY)

            assertAll(
                { assertNull(closedWhileShort, "admission opens for the empty seat") },
                { assertEquals(setOf(table.hostId, staying, newcomer), table.voters, "a newcomer takes it") },
                { assertEquals(table.voters, table.admissionClosed, "and the full table is closed") },
                { table.hostScope.assertSurvived() },
            )
        }

    /** The other outcome: a later leader undid the removal, so the player still holds the seat. */
    @Test
    fun `a removal that was undone keeps the player who came back`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val table = liveTable(seatCount = 3)
            val before = table.node.membership.value
            val returning = table.peers.first()
            table.node.loseTheLeadOnNextChange(LeadershipLostException(), landing = true)
            table.session.lose(returning)
            advance(FRAME_TIME)
            assertTrue(returning !in table.voters, "rig: the removal landed")
            table.node.setMembership(before)
            advance(FRAME_TIME)

            table.node.setRole(RaftRole.Leader)
            advance(PAST_THE_RETRY)

            assertAll(
                { assertEquals(before.voters, table.voters, "every player keeps its seat") },
                { assertEquals(before.voters, table.admissionClosed, "and the full table stays closed") },
                {
                    assertEquals(
                        true,
                        table.session.livenessMonitor?.detectorJobForTest(returning)?.isActive,
                        "and the player who came back is watched",
                    )
                },
                { table.hostScope.assertSurvived() },
            )
        }

    /**
     * The host leads long enough to open the seat, then loses the lead again, and the leader in between
     * undoes the removal. The table is full again though nobody was seated.
     */
    @Test
    fun `a removal undone after the seat was opened closes it again`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val table = liveTable(seatCount = 3)
            val before = table.node.membership.value
            table.node.loseTheLeadOnNextChange(LeadershipLostException(), landing = true)
            table.session.lose(table.peers.first())
            advance(FRAME_TIME)
            table.node.setRole(RaftRole.Leader)
            advance(FRAME_TIME)
            assertNull(table.admissionClosed, "rig: the host opened the seat")

            table.node.setRole(RaftRole.Follower)
            table.node.setMembership(before)
            advance(FRAME_TIME)
            table.node.setRole(RaftRole.Leader)
            advance(FRAME_TIME)
            val closedWithNobodyNew = table.admissionClosed
            livePeer(table.connect("newcomer"), seed = 9L)
            advance(PAST_THE_RETRY)

            assertAll(
                { assertEquals(before.voters, closedWithNobodyNew, "the full table is closed at once") },
                { assertEquals(before.voters, table.voters, "the newcomer is not seated") },
                { assertEquals(before.voters, table.admissionClosed, "and admission is closed") },
                { table.hostScope.assertSurvived() },
            )
        }

    @Test
    fun `a replacement whose seating failed is seated once the host leads again`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val table = liveTable(seatCount = 3)
            table.session.lose(table.peers.first())
            advance(FRAME_TIME)
            assertEquals(2, table.voters.size, "rig: one seat is empty")
            table.node.loseTheLeadOnNextChange(LeadershipLostException())
            val replacement = livePeer(table.connect("replacement"), seed = 9L)
            advance(FRAME_TIME)
            assertEquals(2, table.voters.size, "rig: seating the replacement failed")

            table.node.setRole(RaftRole.Leader)
            advance(PAST_THE_RETRY)

            assertAll(
                { assertEquals(setOf(table.hostId, table.peers.last(), replacement), table.voters, "it holds the seat") },
                { assertEquals(table.voters, table.admissionClosed, "and the full table is closed") },
                { table.hostScope.assertSurvived() },
            )
        }

    /** The replacement left before the host led again, so its seat is still empty when another falls empty. */
    @Test
    fun `two empty seats are both refilled`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val table = liveTable(seatCount = 3)
            table.session.lose(table.peers.first())
            advance(FRAME_TIME)
            table.node.loseTheLeadOnNextChange(LeadershipLostException())
            val gone = table.connect("gone")
            livePeer(gone, seed = 9L)
            advance(FRAME_TIME)
            gone.close()
            table.node.setRole(RaftRole.Leader)
            advance(PAST_THE_RETRY)
            table.session.lose(table.peers.last())
            advance(FRAME_TIME)
            assertEquals(setOf(table.hostId), table.voters, "rig: two seats are empty")

            val newcomers = (1..2).map { i -> livePeer(table.connect("newcomer-$i"), seed = 9L + i) }
            advance(FRAME_TIME)

            assertAll(
                { assertEquals(setOf(table.hostId) + newcomers, table.voters, "both seats are taken") },
                { assertEquals(table.voters, table.admissionClosed, "and the full table is closed") },
                { table.hostScope.assertSurvived() },
            )
        }

    @Test
    fun `a promotion that landed and still failed closes the full table`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val table = liveTable(seatCount = 2)
            table.session.lose(table.peers.single())
            advance(FRAME_TIME)
            // A promotion is two changes, learner then voter. The second lands, and fails.
            table.node.onChange = { table.node.loseTheLeadOnNextChange(LeadershipLostException(), landing = true) }
            val replacement = livePeer(table.connect("replacement"), seed = 9L)
            advance(FRAME_TIME)
            assertEquals(setOf(table.hostId, replacement), table.voters, "rig: the promotion landed")

            table.node.setRole(RaftRole.Leader)
            advance(PAST_THE_RETRY)

            assertAll(
                { assertEquals(setOf(table.hostId, replacement), table.voters, "the replacement keeps the seat") },
                { assertEquals(table.voters, table.admissionClosed, "and the full table is closed") },
                { table.hostScope.assertSurvived() },
            )
        }

    /** Nobody joins, so an eviction that waited for a replacement would hold up the ones behind it (#3097). */
    @Test
    fun `every lost voter's seat comes free with nobody to replace them`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val table = riggedTable(seatCount = 4)

            advance(PAST_THE_WINDOW)

            assertAll(
                { assertEquals(setOf(table.hostId), table.voters, "all three seats came free") },
                { assertNull(table.admissionClosed, "and admission is open") },
                { table.hostScope.assertSurvived() },
            )
        }

    /** More peers than seats arrive at once, and the seats run out before the peers do. */
    @Test
    fun `no more newcomers are seated than there are seats`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val table = riggedTable(seatCount = 4, seated = 3, ReturnPolicy.Quorum) { raw, seed -> livePeer(raw, seed) }
            table.session.lose(table.peers.first())
            advance(FRAME_TIME)

            repeat(4) { i -> livePeer(table.connect("newcomer-$i"), seed = 9L + i) }
            advance(PAST_THE_RETRY)

            assertAll(
                { assertEquals(4, table.voters.size, "the table is full, and no fuller: ${table.voters}") },
                { assertEquals(table.voters, table.admissionClosed, "and closed") },
                { table.hostScope.assertSurvived() },
            )
        }

    /**
     * The same undone removal, with a newcomer who connects just as the host leads again. The refill can
     * then pick the newcomer before the voters have been read again from the node, so the seats are
     * counted on the node. How far each side has got is a matter of scheduling, hence the sweep.
     */
    @Test
    fun `a newcomer cannot take a seat the node says is held`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val overfilled = (0..12).filter { yields -> endingWhatItStarts { undoneRemovalWithANewcomer(yields) }.voters.size != 3 }
            assertEquals(emptyList(), overfilled, "yields before the host leads again that give four voters at three seats")
        }

    /**
     * Run [round], then end everything it left on the background scope. A table goes on beating and
     * gossiping for as long as the test does, so in a sweep each round would also run every table before it.
     */
    private suspend fun <T> TestScope.endingWhatItStarts(round: suspend TestScope.() -> T): T {
        val running = backgroundScope.coroutineContext.job.children.toSet()
        return round().also {
            (backgroundScope.coroutineContext.job.children.toSet() - running).forEach { it.cancelAndJoin() }
        }
    }

    private suspend fun TestScope.undoneRemovalWithANewcomer(yields: Int): RiggedTable {
        val table = liveTable(seatCount = 3)
        val before = table.node.membership.value
        table.node.loseTheLeadOnNextChange(LeadershipLostException(), landing = true)
        table.session.lose(table.peers.first())
        advance(FRAME_TIME)
        table.node.setRole(RaftRole.Leader)
        advance(FRAME_TIME)
        assertNull(table.admissionClosed, "rig: the host opened the seat")
        table.node.setRole(RaftRole.Follower)
        table.node.setMembership(before)
        advance(FRAME_TIME)

        livePeer(table.connect("newcomer"), seed = 9L)
        repeat(yields) { yield() }
        table.node.setRole(RaftRole.Leader)
        advance(PAST_THE_RETRY)
        table.hostScope.assertSurvived()
        return table
    }

    /**
     * Under [ReturnPolicy.Quorum] the latecomer loop closes admission when it seats the last player. A
     * removal that was waiting for it can commit before the refill starts, which then finds a short
     * table marked as closed.
     */
    @Test
    fun `a seat emptied as the table fills is still open`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val table = riggedTable(seatCount = 3, seated = 2, ReturnPolicy.Quorum) { raw, seed -> livePeer(raw, seed) }
            val commits = CompletableDeferred<Unit>()
            table.node.onChange = { commits.await() }
            val latecomer = livePeer(table.connect("latecomer"), seed = 9L)
            advance(FRAME_TIME)
            table.session.lose(table.peers.single())
            advance(FRAME_TIME)
            commits.complete(Unit)
            advance(PAST_THE_RETRY)

            assertAll(
                { assertEquals(setOf(table.hostId, latecomer), table.voters, "rig: one seat is empty") },
                { assertNull(table.admissionClosed, "admission is open for it") },
                { table.hostScope.assertSurvived() },
            )
        }
}
