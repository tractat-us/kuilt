package us.tractat.kuilt.cluster

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.raft.NodeId
import us.tractat.kuilt.raft.test.MULTI_NODE_SIM_BASE_CONFIG
import us.tractat.kuilt.session.Room
import us.tractat.kuilt.session.RoomHost
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertRealTimeCheckNames
import kotlin.random.Random
import kotlin.test.Test
import kotlin.time.Duration.Companion.seconds

/**
 * Both [serverCluster] overloads that build their own overlay throw, on their real-time defaults
 * under a `TestDispatcher`, naming `serverCluster` and its parameters (#3890). This is the call a
 * consumer met in 122 tests, told only to inject a `Quilter`'s clock through "the wrapper".
 */
class ServerClusterRealTimeEntryPointTest {

    /** A host that is never started: the check fires before any connection is accepted. */
    private object IdleRoomHost : RoomHost {
        override suspend fun start(onRoom: suspend (Room) -> Unit): Unit = awaitCancellation()
        override fun close(): Unit = Unit
    }

    private val raftConfig = MULTI_NODE_SIM_BASE_CONFIG.copy(random = Random(1))
    private val voters = listOf(NodeId("v1"))

    @Test
    fun serverClusterNamesItselfAndItsParameters() =
        runTest(UnconfinedTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            assertRealTimeCheckNames("serverCluster", "replicationClock", "replicationRandom") {
                backgroundScope.serverCluster(host = IdleRoomHost, voterIds = voters, raftConfig = raftConfig)
            }
        }

    @Test
    fun serverClusterWithLearnerGraceNamesItselfAndItsParameters() =
        runTest(UnconfinedTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            assertRealTimeCheckNames("serverCluster", "replicationClock", "replicationRandom") {
                backgroundScope.serverCluster(
                    host = IdleRoomHost,
                    voterIds = voters,
                    raftConfig = raftConfig,
                    learnerGrace = 30.seconds,
                )
            }
        }
}
