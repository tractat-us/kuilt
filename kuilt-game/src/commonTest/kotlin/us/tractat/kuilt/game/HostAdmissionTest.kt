@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.game

import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.raft.LeadershipLostException
import us.tractat.kuilt.raft.NodeId
import us.tractat.kuilt.raft.NotLeaderException
import us.tractat.kuilt.raft.RaftRole
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** Past the host's pause before it tries again, and then a whole window. */
private val PAST_THE_RETRY = 1.seconds + PAST_THE_WINDOW

/**
 * A host that returned at a quorum ([ReturnPolicy.Quorum]) goes on seating latecomers in the
 * background. Each one it seats must be watched like the voters it returned with, and a leadership it
 * loses while seating one must not end its scope (#3114). The spectator gallery is filled by a loop of
 * the same shape.
 */
class HostAdmissionTest {

    /** Three seats, with the host and one live player in two of them, and the last one open. */
    private suspend fun TestScope.shortTable(): RiggedTable =
        riggedTable(seatCount = 3, seated = 2, ReturnPolicy.Quorum) { raw, seed -> livePeer(raw, seed) }

    private suspend fun RiggedTable.connect(name: String): Seam = loom.join(InMemoryTag(name))

    @Test
    fun `a latecomer that goes silent loses its seat`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val table = shortTable()
            val latecomer = silentPeer(table.connect("latecomer"), seed = 9L)
            advance(FRAME_TIME)
            assertTrue(latecomer in table.node.membership.value.voters, "rig: the latecomer was seated")

            advance(PAST_THE_WINDOW)

            assertAll(
                {
                    assertEquals(
                        setOf(table.hostId) + table.peers,
                        table.node.membership.value.voters,
                        "only the silent latecomer lost its seat",
                    )
                },
                { table.hostScope.assertSurvived() },
            )
        }

    /** The host stops leading as it seats a latecomer, and seats it once it leads again. */
    private fun seatsTheLatecomerLater(failure: Exception) =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val table = shortTable()
            val presence = assertNotNull(table.session.lobbyPresence, "rig: the host has a lobby presence")
            table.node.loseTheLeadOnNextChange(failure)
            val latecomer = livePeer(table.connect("latecomer"), seed = 9L)
            advance(PAST_THE_WINDOW)
            assertEquals(1, table.node.attempts.size, "rig: seating it was tried once, and failed")
            table.hostScope.assertSurvived()

            table.node.setRole(RaftRole.Leader)
            advance(PAST_THE_RETRY)

            val voters = table.node.membership.value.voters
            assertAll(
                { assertTrue(latecomer in voters, "the latecomer is seated: $voters") },
                { assertEquals(voters, presence.admissionClosed.value, "and the full table is closed") },
                { table.hostScope.assertSurvived() },
            )
        }

    @Test
    fun `the host survives losing its leadership while it seats a latecomer`() =
        seatsTheLatecomerLater(LeadershipLostException())

    @Test
    fun `the host survives a latecomer that arrives while it is not leading`() =
        seatsTheLatecomerLater(NotLeaderException())

    /**
     * The promotion landed and was reported as failed, and the latecomer was gone before the host led
     * again. Nobody will pick it to be seated any more, so only the node's own config says it is a voter.
     */
    @Test
    fun `a latecomer whose promotion landed and still failed is watched`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val table = shortTable()
            // A promotion is two changes, learner then voter. The second lands, and fails.
            table.node.onChange = { table.node.loseTheLeadOnNextChange(LeadershipLostException(), landing = true) }
            val raw = table.connect("latecomer")
            val latecomer = silentPeer(raw, seed = 9L)
            advance(FRAME_TIME)
            assertTrue(latecomer in table.node.membership.value.voters, "rig: the promotion landed")
            raw.close()
            advance(FRAME_TIME)

            table.node.setRole(RaftRole.Leader)
            advance(PAST_THE_RETRY)

            assertAll(
                { assertTrue(latecomer !in table.node.membership.value.voters, "its seat came free") },
                { table.hostScope.assertSurvived() },
            )
        }

    @Test
    fun `the host survives losing its leadership while it admits a spectator`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val table = riggedTable(seatCount = 2, seated = 2, ReturnPolicy.FullMembership, maxSpectators = 1) { raw, seed ->
                livePeer(raw, seed)
            }
            table.node.loseTheLeadOnNextChange(LeadershipLostException())
            val spectator = spectatingPeer(table.connect("spectator"), seed = 9L)
            advance(PAST_THE_WINDOW)
            assertEquals(1, table.node.attempts.size, "rig: admitting it was tried once, and failed")
            table.hostScope.assertSurvived()

            table.node.setRole(RaftRole.Leader)
            advance(PAST_THE_RETRY)

            assertAll(
                { assertEquals(setOf(spectator), table.node.membership.value.learners, "the spectator is in the gallery") },
                { table.hostScope.assertSurvived() },
            )
        }

    /**
     * A peer is connected before anything it says can arrive, so a spectator is briefly a peer who has
     * said nothing. The host must not seat it on that (#3693). It waits for the peer to say it is a
     * player, so the seat is still there for the player who comes next.
     */
    @Test
    fun `a spectator that has not said so yet is not given an open seat`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val table = riggedTable(seatCount = 3, seated = 2, ReturnPolicy.Quorum, maxSpectators = 1) { raw, seed ->
                livePeer(raw, seed)
            }
            val raw = table.connect("spectator")
            advance(FRAME_TIME)
            val changesWhileUndeclared = table.node.attempts.toList()

            val spectator = spectatingPeer(raw, seed = 9L)
            advance(FRAME_TIME)
            val player = livePeer(table.connect("player"), seed = 10L)
            advance(FRAME_TIME)

            val membership = table.node.membership.value
            assertAll(
                { assertEquals(emptyList(), changesWhileUndeclared, "nobody is admitted on being connected alone") },
                { assertEquals(setOf(spectator), membership.learners, "the spectator is in the gallery") },
                { assertEquals(setOf(table.hostId, player) + table.peers, membership.voters, "and the player has the seat") },
                { table.hostScope.assertSurvived() },
            )
        }

    /** The control on how much is caught: a failure that says nothing about leadership is not hidden. */
    @Test
    fun `any other admission failure still fails the scope`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val table = shortTable()
            table.node.failNextChange(IllegalStateException("a stuck cluster"))

            livePeer(table.connect("latecomer"), seed = 9L)
            advance(FRAME_TIME)

            assertEquals(listOf<String?>("a stuck cluster"), table.hostScope.crashes.map { it.message })
        }

    /**
     * A closed node keeps the role it had, so one closed while leading refuses every change and still
     * says it leads. The host must not spin on that.
     */
    @Test
    fun `a node that refuses while it says it leads is asked slowly`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val table = shortTable()
            // Bounded, so that a host that spins fails this test instead of hanging it.
            table.node.onChange = { if (table.node.attempts.size < 1_000) throw NotLeaderException() }

            livePeer(table.connect("latecomer"), seed = 9L)
            advance(2.seconds)

            assertAll(
                { assertTrue(table.node.attempts.size in 2..20, "in two seconds: ${table.node.attempts.size} tries") },
                { table.hostScope.assertSurvived() },
            )
        }

    /** The session's scope is the caller's, and closing does not end it, so nothing else would stop these. */
    @Test
    fun `closing the host ends its admission before its node`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val table = shortTable()
            var admitting: Job? = null
            table.node.onChange = {
                admitting = currentCoroutineContext().job
                awaitCancellation()
            }
            livePeer(table.connect("latecomer"), seed = 9L)
            advance(FRAME_TIME)
            assertEquals(true, admitting?.isActive, "rig: a latecomer is being seated as the host closes")
            var endedAtNodeClose: Boolean? = null
            table.node.onClose = { endedAtNodeClose = admitting?.isCancelled }

            table.session.close()
            advance(FRAME_TIME)

            assertAll(
                { assertEquals(true, endedAtNodeClose, "the loop was ended before the node closed") },
                { table.hostScope.assertSurvived() },
            )
        }
}
