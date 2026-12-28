package us.tractat.kuilt.raft

import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlin.test.Test
import kotlin.test.assertIs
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

            val entry = leader.propose(byteArrayOf(1))
            assertIs<RaftRole.Leader>(leader.role.value, "$stopped held up the heartbeats to the other follower")

            sim.network.resume(from = leaderId, to = stopped)
            sim.heal()
            sim.awaitCommit(entry.index)
            sim.checkInvariants()
            sim.nodeIds.forEach { sim.crash(it) }
        }
    }

    /** A follower's own calls go through its loop too, and one of them answers a third peer. */
    @Test
    fun aFollowerStillVotesWhileAnotherPeerHasStopped() = raftRunTest {
        val sim = raftSim(this, backgroundScope)
        val leader = awaitLeader(sim)
        val leaderId = sim.nodeIds.first { sim.nodes[it] === leader }
        val others = sim.nodeIds.filter { it != leaderId }
        // Every answer to the leader now waits, so it hears from no one, and steps down.
        others.forEach { sim.network.stopReading(from = it, to = leaderId) }
        sim.crash(leaderId)

        val next = sim.awaitLeader(among = others.toSet())
        assertTrue(next !== leader)
    }

    /** `sendTo` must not throw. One that does ends the node, as it did when the engine's loop called it. */
    @Test
    fun aTransportThatThrowsStillEndsTheNode() = raftRunTest {
        val broken = IllegalStateException("a transport that breaks its contract")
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
        assertSame(broken, ended)
    }

    private companion object {
        val SEVERAL_ELECTION_TIMEOUTS = 100.milliseconds
    }
}
