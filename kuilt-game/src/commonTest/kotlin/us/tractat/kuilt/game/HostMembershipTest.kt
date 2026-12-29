@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.game

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.raft.ClusterConfig
import us.tractat.kuilt.raft.MembershipChangeInProgressException
import us.tractat.kuilt.raft.NodeId
import us.tractat.kuilt.raft.NotLeaderException
import us.tractat.kuilt.raft.RaftNode
import us.tractat.kuilt.raft.RaftRole
import us.tractat.kuilt.raft.VoterNotCaughtUpException
import us.tractat.kuilt.raft.test.FakeRaftNode
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Unit tests for [HostMembership], the host's single membership writer (#3135).
 *
 * The end-to-end tests in [GameSpectateTest] depend on one schedule to make two admissions
 * overlap. This one forces the overlap: the node's [RaftNode.changeMembership] holds every change
 * on a gate, so a second admission is started while the first is provably still in flight.
 */
class HostMembershipTest {

    /**
     * A spectator admission started while a voter admission is in flight waits for it, then builds
     * on its result.
     *
     * Without the lock the spectator's change would reach the node while the voter is still a
     * half-admitted learner, and a retry of that target after the promotion would demote the voter.
     */
    @Test
    fun spectatorAdmissionWaitsForAnInFlightVoterAdmission() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val host = NodeId("host")
        val j1 = NodeId("j1")
        val joiner = NodeId("joiner")
        val spectator = NodeId("spectator")
        val voters = setOf(host, j1)
        val node = GatedMembershipNode(ClusterConfig(voters = voters))
        val membership = HostMembership(node, host)

        val voterAdmission = launch { membership.admitVoter(joiner, seats = 3) }
        runCurrent()
        // Rig check: the voter's first change is parked on the gate, so the next admission overlaps it.
        val inFlight = node.requested.value

        val spectatorAdmission = launch { membership.admitSpectator(spectator) }
        runCurrent()
        val requestedWhileHeld = node.requested.value

        node.gate.complete(Unit)
        voterAdmission.join()
        spectatorAdmission.join()

        assertAll(
            { assertEquals(listOf(ClusterConfig(voters, setOf(joiner))), inFlight, "voter's learner step must be in flight") },
            { assertEquals(inFlight, requestedWhileHeld, "spectator must not reach changeMembership while the voter's change is held") },
            {
                assertEquals(
                    ClusterConfig(voters + joiner, setOf(spectator)),
                    node.membership.value,
                    "both admissions must land, the joiner as a voter and the spectator as a learner",
                )
            },
            {
                assertEquals(
                    listOf(
                        ClusterConfig(voters, setOf(joiner)),
                        ClusterConfig(voters + joiner),
                        ClusterConfig(voters + joiner, setOf(spectator)),
                    ),
                    node.requested.value,
                    "changes must arrive one at a time, each built on the last",
                )
            },
        )
    }

    /**
     * Whoever still holds a seat is not added to the gallery as well (#3684). The node has him seated
     * and [HostMembership.voters] does not yet, so the refusal has to bring the snapshot up to date, or
     * a loop that reads it would pick him again at once.
     */
    @Test
    fun aSeatedVoterIsNotAdmittedAsASpectator() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val host = NodeId("host")
        val seated = NodeId("seated")
        val config = ClusterConfig(voters = setOf(host, seated))
        val leader = GatedMembershipNode(config, FakeRaftNode(host, initialRole = RaftRole.Leader))
        val leading = HostMembership(leader, host)
        leader.gate.complete(Unit)
        assertEquals(setOf(host), leading.voters.value, "rig: the snapshot is behind the node")

        leading.admitSpectator(seated)

        val follower = GatedMembershipNode(config, FakeRaftNode(host, initialRole = RaftRole.Follower))
        follower.gate.complete(Unit)
        val notLeading = HostMembership(follower, host)
        assertFailsWith<NotLeaderException>("its config may be undone") { notLeading.admitSpectator(seated) }

        assertAll(
            { assertEquals(emptyList(), leader.requested.value, "no change was asked for") },
            { assertEquals(emptySet(), leading.spectators.value, "he takes no place in the gallery") },
            { assertEquals(setOf(host, seated), leading.voters.value, "and the snapshot shows his seat") },
            { assertEquals(setOf(host), notLeading.voters.value, "but not while the host does not lead") },
        )
    }

    /**
     * A spectator who comes back to play has an empty log (#4837). He leaves the config before he is added again, so
     * that the node forgets how much of the old log he had and does not count it for a voter.
     */
    @Test
    fun aSpectatorLeavesTheConfigBeforeHeIsSeated() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val host = NodeId("host")
        val xavier = NodeId("xavier")
        val node = GatedMembershipNode(ClusterConfig(voters = setOf(host)), FakeRaftNode(host, initialRole = RaftRole.Leader))
        node.gate.complete(Unit)
        val membership = HostMembership(node, host)
        membership.admitSpectator(xavier)
        assertEquals(setOf(xavier), membership.spectators.value, "rig: he is in the gallery")

        membership.admitVoter(xavier, seats = 1)
        val withNoSeatFree = membership.spectators.value
        membership.admitVoter(xavier, seats = 2)

        assertAll(
            { assertEquals(setOf(xavier), withNoSeatFree, "he keeps his place while there is no seat") },
            { assertEquals(emptySet(), membership.spectators.value) },
            { assertEquals(setOf(host, xavier), membership.voters.value) },
            {
                assertEquals(
                    listOf(
                        ClusterConfig(setOf(host), setOf(xavier)),
                        ClusterConfig(setOf(host)),
                        ClusterConfig(setOf(host), setOf(xavier)),
                        ClusterConfig(setOf(host, xavier)),
                    ),
                    node.requested.value,
                )
            },
        )
    }

    /** Another change has not settled, or the joiner is behind. Either way it is asked again, and the admission loop goes on. */
    @Test
    fun aPromotionThatIsRefusedForNowIsNoFailure() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val host = NodeId("host")
        val joiner = NodeId("joiner")
        for (refusal in listOf(MembershipChangeInProgressException(), VoterNotCaughtUpException(setOf(joiner)))) {
            val node = RiggedNode(FakeRaftNode(host, initialRole = RaftRole.Leader, initialMembership = ClusterConfig.ofVoters(setOf(host))))
            node.onChange = { if (joiner in it.voters) throw refusal }
            val membership = HostMembership(node, host)
            val first = membership.admitVoter(joiner, seats = 2)
            val waiting = node.membership.value
            node.onChange = {}
            val second = membership.admitVoter(joiner, seats = 2)
            assertAll(
                { assertFalse(first, "$refusal") },
                { assertEquals(ClusterConfig(setOf(host), setOf(joiner)), waiting) },
                { assertTrue(second) },
                { assertEquals(setOf(host, joiner), membership.voters.value) },
            )
        }
    }
}

/**
 * A [RaftNode] whose [changeMembership] adopts the target on arrival, as the engine adopts a config
 * on append, and then suspends on [gate] until the test lets it commit. Every target it receives is
 * recorded in [requested], in arrival order.
 */
private class GatedMembershipNode(
    initial: ClusterConfig,
    delegate: RaftNode = FakeRaftNode(),
) : RaftNode by delegate {
    private val _membership = MutableStateFlow(initial)
    override val membership: StateFlow<ClusterConfig> = _membership.asStateFlow()

    val gate = CompletableDeferred<Unit>()

    private val _requested = MutableStateFlow(emptyList<ClusterConfig>())
    val requested: StateFlow<List<ClusterConfig>> = _requested.asStateFlow()

    override suspend fun changeMembership(target: ClusterConfig): ClusterConfig {
        _requested.update { it + target }
        _membership.value = target
        gate.await()
        return target
    }
}
