package us.tractat.kuilt.raft

import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.update
import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: which coroutines get a turn on it under load is the subject
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import us.tractat.kuilt.test.BusyWork
import us.tractat.kuilt.test.RealThreadTestScope
import us.tractat.kuilt.test.whileAppIsBusy
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * A member that hears no heartbeat stands for election. So the leader's go out while the app computes on every core (#4978).
 *
 * One voter leads at once, and its learner stands for everyone who listens. So this needs no simulated cluster.
 *
 * It takes the whole machine for some seconds, so it runs only under `-Papple.load.tests=true` (see this module's build). `apple-nightly.yml` runs it.
 */
class LeaderHeartbeatAppLoadTest {
    /** A follower acts on a gap and not on a count. So the longest one has to be shorter than any wait for an election. */
    @Test
    fun noFollowerWaitsLongEnoughToStandWhileTheAppComputes() = leading { sentAt ->
        var during = emptyList<Duration>()
        whileAppIsBusy(BusyWork.YIELDS) {
            val began = now()
            delay(LOAD)
            during = listOf(began) + sentAt().filter { it > began } + now()
        }
        val gaps = during.zipWithNext { one, next -> next - one }.sortedDescending()
        println("KEEPING-TIME heartbeats=${gaps.size - 1} of ${LOAD / INTERVAL} due, longest gaps ${gaps.take(4)}")
        assertTrue(gaps.first() < SHORTEST_ELECTION_WAIT, "the longest gaps were ${gaps.take(4)}, and a follower may stand after $SHORTEST_ELECTION_WAIT")
    }

    /** An engine that gets no turn sends nothing. Once it does, one heartbeat is due, and not all that it missed. */
    @Test
    fun whatWasMissedIsNotSentAllAtOnce() = leading { sentAt ->
        whileAppIsBusy(BusyWork.NEVER_YIELDS) { delay(LOAD) }
        val over = now()
        delay(INTERVAL)
        // This wait may itself end late, and more heartbeats are due by then. So the count has an end of its own.
        val atOnce = sentAt().count { it > over - INTERVAL && it < over + INTERVAL }
        println("KEEPING-TIME heartbeats at once=$atOnce after $LOAD without a turn")
        assertTrue(atOnce <= 4, "$atOnce heartbeats within ${INTERVAL * 2}, one due every $INTERVAL")
    }

    /** Runs [test] with a leader, and tells it when each heartbeat to its learner was sent. */
    private fun leading(test: suspend (sentAt: () -> List<Duration>) -> Unit) {
        val leader = NodeId("leader")
        val learner = NodeId("learner")
        val network = InMemoryRaftNetwork().also { it.transport(learner) }
        val sent = atomic(emptyList<Duration>())
        val transport = object : RaftTransport by network.transport(leader) {
            override suspend fun sendTo(peer: NodeId, message: ByteArray) {
                sent.update { it + now() }
            }
        }
        RealThreadTestScope(Dispatchers.Default).use { scope ->
            val cluster = ClusterConfig(voters = setOf(leader), learners = setOf(learner))
            val node = scope.raftNode(cluster, transport, InMemoryRaftStorage(), RaftConfig(heartbeatInterval = INTERVAL))
            runBlocking {
                withTimeout(5.seconds) { while (node.role.value != RaftRole.Leader) delay(10.milliseconds) }
                test { sent.value }
                node.close()
            }
        }
    }

    private val began = TimeSource.Monotonic.markNow()

    private fun now(): Duration = began.elapsedNow()

    private companion object {
        val INTERVAL = RaftConfig().heartbeatInterval
        val SHORTEST_ELECTION_WAIT = RaftConfig().electionTimeoutMin
        val LOAD = 2.seconds
    }
}
