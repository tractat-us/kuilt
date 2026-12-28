@file:OptIn(
    kotlinx.coroutines.ExperimentalCoroutinesApi::class,
    kotlinx.serialization.ExperimentalSerializationApi::class,
)

package us.tractat.kuilt.raft

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.decodeFromByteArray
import us.tractat.kuilt.raft.internal.RaftMessage
import us.tractat.kuilt.raft.internal.raftCbor
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/**
 * A peer that has stopped reading keeps the transport's `sendTo` waiting, and must hold up nobody else (#4572).
 *
 * The engine used to wait inside its one loop. It then sent no heartbeat to anyone, read no message and answered no
 * caller, for as long as the link waited.
 */
class StoppedPeerTest {

    @Test
    fun aLeaderGoesOnWithTheOthersWhileOneFollowerHasStopped() = raftRunTest {
        // Each follower in its turn, since what came before the stopped one in the sending order was never held up.
        for (which in 0..1) {
            val sim = raftSim(this, backgroundScope)
            val leader = awaitLeader(sim)
            val leaderId = sim.nodeIds.first { sim.nodes[it] === leader }
            val stopped = sim.nodeIds.filter { it != leaderId }[which]
            sim.network.stopReading(from = leaderId, to = stopped)
            // The stopped one cannot hear the leader. It must not start an election meanwhile, or it would unseat it.
            sim.dropLink(stopped, leaderId)
            delay(SEVERAL_ELECTION_TIMEOUTS)

            assertIs<RaftRole.Leader>(leader.role.value, "$stopped held up the heartbeats to the other follower")
            val entry = sim.proposeOnLeader(byteArrayOf(1), among = setOf(leaderId))

            sim.network.resume(from = leaderId, to = stopped)
            sim.heal()
            sim.awaitCommit(entry.index)
            sim.checkInvariants()
            sim.nodeIds.forEach { sim.crash(it) }
        }
    }

    /** Each of the two asks the dead leader for its vote as well as the other, and that request waits for good. */
    @Test
    fun twoFollowersElectALeaderWhileTheDeadOneTakesNothing() = raftRunTest {
        val sim = raftSim(this, backgroundScope)
        val leader = awaitLeader(sim)
        val leaderId = sim.nodeIds.first { sim.nodes[it] === leader }
        val others = sim.nodeIds.filter { it != leaderId }
        others.forEach { sim.network.stopReading(from = it, to = leaderId) }
        sim.crash(leaderId)

        sim.awaitLeader(among = others.toSet())
    }

    /** The caller was told that this node stays leader. A `TimeoutNow` that leaves afterwards would unseat it. */
    @Test
    fun aTransferThatTimedOutDoesNotHappenLater() = raftRunTest {
        val sim = raftSim(this, backgroundScope)
        val leader = awaitLeader(sim)
        val leaderId = sim.nodeIds.first { sim.nodes[it] === leader }
        val target = sim.nodeIds.first { it != leaderId }
        val entry = sim.proposeOnLeader(byteArrayOf(1), among = setOf(leaderId))
        sim.awaitCommit(entry.index)
        delay(SEVERAL_ELECTION_TIMEOUTS)
        sim.network.recording = true
        sim.network.stopReading(from = leaderId, to = target)
        sim.dropLink(target, leaderId)
        // A heartbeat is on its way and waits, so all that comes after it is still here.
        sim.awaitTrue("a heartbeat to the target") { sim.network.sent.any { it.from == leaderId && it.to == target } }

        assertFailsWith<LeadershipTransferException> { leader.transferLeadership(target) }
        sim.network.resume(from = leaderId, to = target)
        sim.heal()
        delay(SEVERAL_ELECTION_TIMEOUTS)

        assertAll(
            { assertIs<RaftRole.Leader>(leader.role.value) },
            { assertTrue(sim.network.sent.none { it.message is RaftMessage.TimeoutNow }) },
        )
    }

    /** It is one caller's answer, and the leader has all its other work to do. */
    @Test
    fun aTransportThatRefusesTheAnswerToAForwardLosesOnlyThat() = raftRunTest {
        val config = fastRaftConfig()
        val sim = RaftSimulation(
            nodeIds = NODES,
            scope = this,
            nodeScope = backgroundScope,
            nodeFactory = { _, transport, storage, scope ->
                val refusing = object : RaftTransport by transport {
                    override suspend fun sendTo(peer: NodeId, message: ByteArray) {
                        val sent = raftCbor.decodeFromByteArray<RaftMessage>(message)
                        check(sent !is RaftMessage.ForwardResponse) { "refused" }
                        transport.sendTo(peer, message)
                    }
                }
                scope.raftNode(ClusterConfig(voters = NODES.toSet()), refusing, storage, config)
            },
        )
        val leader = awaitLeader(sim)
        val follower = sim.followers().first()
        assertNull(withTimeoutOrNull(SEVERAL_ELECTION_TIMEOUTS) { follower.propose(byteArrayOf(1)) }, "rig: no answer")

        sim.proposeOnLeader(byteArrayOf(2), among = setOf(sim.nodeIds.first { sim.nodes[it] === leader }))
    }

    /** `sendTo` must not throw. One that does ends the node, as it did when the engine's loop called it. */
    @Test
    fun aTransportThatThrowsStillEndsTheNode() = raftRunTest {
        val broken = IllegalStateException("a transport that breaks its contract")
        assertSame(broken, endOfNodeWhoseTransportThrows(broken))
    }

    /** A dead link can make one up. Thrown on as it is, it would end the node and tell nobody. */
    @Test
    fun aCancellationTheTransportMadeUpEndsTheNodeAsAFailure() = raftRunTest {
        val madeUp = CancellationException("the link's own")
        val ended = endOfNodeWhoseTransportThrows(madeUp)
        assertAll(
            { assertIs<IllegalStateException>(ended) },
            { assertFalse(ended is CancellationException) },
            { assertEquals(madeUp.message, ended?.cause?.message) },
        )
    }

    private suspend fun TestScope.endOfNodeWhoseTransportThrows(broken: Exception): Throwable? {
        var ended: Throwable? = null
        val scope = CoroutineScope(
            backgroundScope.coroutineContext + Job() + CoroutineExceptionHandler { _, failure -> ended = failure },
        )
        val network = InMemoryRaftNetwork()
        val self = NodeId("self")
        val transport = object : RaftTransport by network.transport(self) {
            override suspend fun sendTo(peer: NodeId, message: ByteArray): Unit = throw broken
        }
        scope.raftNode(
            ClusterConfig(voters = setOf(self, NodeId("other"))),
            transport,
            InMemoryRaftStorage(),
            fastRaftConfig(),
        )
        delay(SEVERAL_ELECTION_TIMEOUTS)
        return ended
    }

    private companion object {
        val NODES = listOf(NodeId("v1"), NodeId("v2"), NodeId("v3"))
        val SEVERAL_ELECTION_TIMEOUTS = 100.milliseconds
    }
}
