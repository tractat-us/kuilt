@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.cluster

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.Spool
import us.tractat.kuilt.raft.ClusterConfig
import us.tractat.kuilt.raft.InMemoryRaftStorage
import us.tractat.kuilt.raft.NodeId
import us.tractat.kuilt.raft.RaftConfig
import us.tractat.kuilt.raft.RaftEnvelope
import us.tractat.kuilt.raft.RaftNode
import us.tractat.kuilt.raft.RaftRole
import us.tractat.kuilt.raft.RaftTraceEvent
import us.tractat.kuilt.raft.RaftTransport
import us.tractat.kuilt.raft.RefusalGate
import us.tractat.kuilt.raft.raftNode
import us.tractat.kuilt.test.FakeSeam
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Three servers b, c and d, and two players, p and k, behind c. What the relay hands to a player's Raft, and what Raft then
 * does with it (#4899). [RoutedRaftTransportTest] has the relay alone.
 */
class PlayerFollowsANewServerTest {

    private val b = NodeId("b")
    private val c = NodeId("c")
    private val d = NodeId("d")
    private val p = NodeId("p")
    private val k = NodeId("k")
    private val servers = setOf(b, c, d)
    private val players = setOf(p, k)

    /** Both kinds of link: what a neighbour gets directly, and the channel of the relay. */
    private inner class Cluster(test: TestScope) {
        var pIsAway = false

        /** Whether c passes on to p what d says. */
        var leaderIsHeard = true
        val sentByD = mutableListOf<ByteArray>()
        private val direct = (servers + players).associateWith { Direct(it, if (it == c) servers + players else if (it in servers) servers else emptySet()) }
        private val relays = (servers + players).associateWith { id ->
            val neighbours = if (id == c) servers + players else if (id in servers) servers else setOf(c)
            FakeSeam(PeerId(id.value), (neighbours + id).map { PeerId(it.value) }.toSet())
        }
        val nodes: Map<NodeId, RaftNode> = (servers + players).associateWith { id ->
            val relay = Relay(id)
            val transport =
                if (id in servers) serverRelayTransport(direct.getValue(id), relay, servers, test.backgroundScope, attachment = { c })
                else playerRelayTransport(direct.getValue(id), relay, test.backgroundScope)
            val config = RaftConfig(expectVirtualTime = true, random = Random(7L + id.value[0].code))
            test.backgroundScope.raftNode(ClusterConfig(setOf(b, c), players + d), transport, InMemoryRaftStorage(), config)
        }

        private fun passes(from: NodeId, to: NodeId) = !pIsAway || (from != p && to != p)

        private inner class Direct(override val selfId: NodeId, neighbours: Set<NodeId>) : RaftTransport {
            override val peers: StateFlow<Set<NodeId>> = MutableStateFlow(neighbours + selfId)
            private val spool = Spool<RaftEnvelope>(DeliveryPolicy.Reliable)
            override val incoming: Flow<RaftEnvelope> = spool.incoming
            override suspend fun sendTo(peer: NodeId, message: ByteArray) {
                if (selfId == d) sentByD += message
                if (passes(selfId, peer)) direct.getValue(peer).spool.deliver(RaftEnvelope(selfId, message))
            }
        }

        private inner class Relay(val id: NodeId) : Seam by relays.getValue(id) {
            override suspend fun sendTo(peer: PeerId, payload: ByteArray) {
                val to = NodeId(peer.value)
                if (!leaderIsHeard && to == p && RaftRelay.decode(payload).origin == d) return
                if (passes(id, to)) relays.getValue(to).deliver(PeerId(id.value), payload)
            }
        }

        suspend fun relayAs(origin: NodeId, dest: NodeId, bytes: ByteArray) =
            relays.getValue(c).deliver(PeerId(origin.value), RaftRelay.encode(RaftRelay(origin, dest, bytes)))
    }

    private fun TestScope.dIsMadeAVoterAndLeads(cluster: Cluster) {
        advanceTimeBy(2.seconds)
        cluster.pIsAway = true
        backgroundScope.launch {
            val leader = cluster.nodes.values.first { it.role.value is RaftRole.Leader }
            leader.changeMembership(ClusterConfig(servers, players))
            leader.transferLeadership(d)
        }
        advanceTimeBy(2.seconds)
        assertAll(
            { assertEquals(RaftRole.Leader, cluster.nodes.getValue(d).role.value, "the rig: d leads") },
            { assertFalse(d in cluster.nodes.getValue(p).membership.value.voters, "the rig: p has not heard of it") },
        )
    }

    @Test
    fun aPlayerThatWasAwayFollowsAServerThatIsNew() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val cluster = Cluster(this)
        dIsMadeAVoterAndLeads(cluster)
        cluster.pIsAway = false
        val at = cluster.nodes.getValue(d).propose(byteArrayOf(1)).index
        advanceTimeBy(5.seconds)
        val node = cluster.nodes.getValue(p)
        assertAll(
            { assertTrue(node.commitIndex.value >= at, "p is at ${node.commitIndex.value} of $at") },
            { assertEquals(servers, node.membership.value.voters) },
        )
    }

    /** k repeats what the leader says, under its own name. p hears no leader, so it asks b and c, and neither follows k. */
    @Test
    fun aPlayerDoesNotLetAnotherPlayerLead() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val cluster = Cluster(this)
        val node = cluster.nodes.getValue(p)
        val refused = mutableListOf<RaftTraceEvent.FrameRefused>()
        backgroundScope.launch { node.trace.collect { if (it is RaftTraceEvent.FrameRefused && it.from == k) refused += it } }
        dIsMadeAVoterAndLeads(cluster)
        val heartbeat = cluster.sentByD.last()
        val before = node.commitIndex.value
        cluster.leaderIsHeard = false
        cluster.pIsAway = false
        repeat(20) {
            cluster.relayAs(k, p, heartbeat)
            advanceTimeBy(100.milliseconds)
        }
        assertAll(
            { assertTrue(refused.isNotEmpty(), "the rig: k's messages reach p's Raft") },
            { assertEquals(setOf(RefusalGate.LeaderAuthority), refused.map { it.gate }.toSet()) },
            { assertEquals(null, node.leader.value) },
            { assertEquals(before, node.commitIndex.value) },
        )
    }
}
