package us.tractat.kuilt.raft

import kotlinx.atomicfu.atomic
import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: which coroutines get a turn on it under load is the subject
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import us.tractat.kuilt.test.BusyWork
import us.tractat.kuilt.test.RealThreadTestScope
import us.tractat.kuilt.test.whileAppIsBusy
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A member that hears no heartbeat stands for election. So the leader's go out while the app computes on every core (#4978).
 *
 * One voter leads at once, and its learner stands for everyone who listens. So this needs no simulated cluster.
 *
 * It takes the whole machine for some seconds, so it runs only under `-Papple.load.tests=true` (see this module's build). `apple-nightly.yml` runs it.
 */
class LeaderHeartbeatAppLoadTest {
    @Test
    fun heartbeatsGoOutWhileTheAppComputes() {
        val leader = NodeId("leader")
        val learner = NodeId("learner")
        val network = InMemoryRaftNetwork().also { it.transport(learner) }
        val heartbeats = atomic(0)
        val raw = network.transport(leader)
        val transport = object : RaftTransport by raw {
            override suspend fun sendTo(peer: NodeId, message: ByteArray) {
                heartbeats.incrementAndGet()
            }
        }
        RealThreadTestScope(Dispatchers.Default).use { scope ->
            val cluster = ClusterConfig(voters = setOf(leader), learners = setOf(learner))
            val node = scope.raftNode(cluster, transport, InMemoryRaftStorage(), RaftConfig(heartbeatInterval = INTERVAL))
            runBlocking {
                withTimeout(5.seconds) { while (node.role.value != RaftRole.Leader) delay(10.milliseconds) }
            }
            var sent = 0
            whileAppIsBusy(BusyWork.YIELDS) {
                val before = heartbeats.value
                delay(LOAD)
                sent = heartbeats.value - before
            }
            runBlocking { node.close() }
            println("KEEPING-TIME heartbeats=$sent of ${LOAD / INTERVAL} due")
            assertTrue(sent >= 10, "$sent heartbeats in $LOAD, one due every $INTERVAL")
        }
    }

    private companion object {
        val INTERVAL = 50.milliseconds
        val LOAD = 2.seconds
    }
}
