package us.tractat.kuilt.cluster

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.quilter.MonotonicMillis
import us.tractat.kuilt.quilter.QuilterConfig
import us.tractat.kuilt.raft.InMemoryRaftStorage
import us.tractat.kuilt.raft.NodeId
import us.tractat.kuilt.raft.test.MULTI_NODE_SIM_BASE_CONFIG
import us.tractat.kuilt.session.Room
import us.tractat.kuilt.session.RoomHost
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The two [serverCluster] overloads that build their own local overlay hand it the monotonic
 * clock they were given (#3623). That overlay's directory replicator rides a peerless seam, so it
 * never gossips, but it still runs its anti-entropy tick, and every tick reads the clock to look
 * for stale peers. So two ticks of virtual time is enough to see whether the clock arrived.
 *
 * The random is not asserted here, and cannot be: the replicator draws from it only to pick a
 * known peer, and a peerless seam has none.
 *
 * Every call here passes `storageFactory` as a trailing lambda. That only compiles while
 * `storageFactory` stays the last parameter, so a new parameter added after it would break every
 * caller who writes `serverCluster(host, voterIds, raftConfig) { storage }`; this file stops it.
 */
class ServerClusterReplicationClockTest {
    private class CountingClock(private val scheduler: TestCoroutineScheduler) : MonotonicMillis {
        var reads = 0
            private set

        override fun now(): Long {
            reads++
            return scheduler.currentTime
        }
    }

    /** A host that is never started here: the overlay's clock is read without any connection. */
    private object IdleRoomHost : RoomHost {
        override suspend fun start(onRoom: suspend (Room) -> Unit): Unit = awaitCancellation()
        override fun close(): Unit = Unit
    }

    private val raftConfig = MULTI_NODE_SIM_BASE_CONFIG.copy(random = Random(1))
    private val voters = listOf(NodeId("v1"))
    private val twoTicks = QuilterConfig().antiEntropyInterval * 2

    @Test
    fun localOverloadUsesTheClockItIsGiven() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val clock = CountingClock(testScheduler)
        val cluster = backgroundScope.serverCluster(
            host = IdleRoomHost, voterIds = voters, raftConfig = raftConfig,
            replicationClock = clock, replicationRandom = Random(2),
        ) { InMemoryRaftStorage() }

        delay(twoTicks)

        assertTrue(clock.reads > 0, "the local overlay's directory replicator never read the clock it was given")
        cluster.close()
    }

    @Test
    fun localLearnerGraceOverloadUsesTheClockItIsGiven() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val clock = CountingClock(testScheduler)
        val cluster = backgroundScope.serverCluster(
            host = IdleRoomHost, voterIds = voters, raftConfig = raftConfig, learnerGrace = 30.seconds,
            replicationClock = clock, replicationRandom = Random(2),
        ) { InMemoryRaftStorage() }

        delay(twoTicks)

        assertTrue(clock.reads > 0, "the local overlay's directory replicator never read the clock it was given")
        cluster.close()
    }

    /**
     * The pre-0.7.9 call shapes, positional with a trailing `storageFactory`, still compile.
     *
     * Compiled, never called: a call in this shape cannot pass a clock, so running it under a
     * test dispatcher would build the overlay on the wall clock, which is what #3623 removes from
     * the tests. Compiling is the whole check, so nothing is lost by not running it.
     */
    @Suppress("unused")
    private suspend fun CoroutineScope.theOlderTrailingLambdaCallShapesStillCompile() {
        val plain = serverCluster(IdleRoomHost, voters, raftConfig) { InMemoryRaftStorage() }
        val withGrace = serverCluster(IdleRoomHost, voters, raftConfig, 30.seconds) { InMemoryRaftStorage() }
        plain.close()
        withGrace.close()
    }
}
