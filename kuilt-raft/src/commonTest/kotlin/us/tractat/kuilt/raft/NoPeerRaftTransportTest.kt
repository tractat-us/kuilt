package us.tractat.kuilt.raft

import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.withTimeout
import us.tractat.kuilt.store.DurableStore
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A group of one over [NoPeerRaftTransport] (#2973): the node must lead and commit with nobody to
 * talk to, and must come back under the id it was given, because the leader it recorded on disk is
 * named by that id.
 */
class NoPeerRaftTransportTest {
    private val self = NodeId("server")

    @Test
    fun aSoleVoterElectsItselfAndCommits() = raftRunTest {
        val node = startNode(InMemoryDurableStore())

        withTimeout(AWAIT) { node.awaitLeadership() }
        val entry = withTimeout(AWAIT) { node.propose(byteArrayOf(1, 2, 3)) }

        assertAll(
            { assertEquals(self, node.leader.value, "the only voter leads") },
            { assertTrue(node.commitIndex.value >= entry.index, "propose returned, so the entry is committed") },
            { assertContentEquals(byteArrayOf(1, 2, 3), entry.command) },
        )
    }

    /**
     * The pin is read back from the store twice: before the second node starts, which is what that
     * node restores, and after it leads, when it has pinned its own newer term.
     */
    @Test
    fun aRestartOverTheSameStoreAndIdKeepsTheLeaderForTermPin() = raftRunTest {
        val store = InMemoryDurableStore()
        val first = startNode(store)
        withTimeout(AWAIT) { first.awaitLeadership() }
        val before = withTimeout(AWAIT) { first.propose(byteArrayOf(1)) }
        first.close()

        val restored = DurableStoreRaftStorage.open(store)
        val restoredPin = restored.leaderForTerm()
        val restoredTerm = restored.term()

        val second = startNode(store)
        withTimeout(AWAIT) { second.awaitLeadership() }
        val after = withTimeout(AWAIT) { second.propose(byteArrayOf(2)) }
        val pinNow = DurableStoreRaftStorage.open(store).leaderForTerm()

        assertAll(
            { assertEquals(LeaderForTerm(restoredTerm, self), restoredPin, "the restored pin names this node") },
            { assertEquals(LeaderForTerm(after.term, self), pinNow, "and so does the one it wrote on leading again") },
            { assertTrue(after.term > before.term, "the rig: the second node won an election of its own") },
            { assertTrue(after.index > before.index, "the second node carried on from the first one's log") },
        )
    }

    private suspend fun TestScope.startNode(store: DurableStore): RaftNode {
        val transport = NoPeerRaftTransport(self)
        return backgroundScope.raftNode(
            clusterConfig = ClusterConfig.ofVoters(listOf(self)),
            transport = transport,
            storage = DurableStoreRaftStorage.open(store),
            raftConfig = fastRaftConfig(),
        )
    }

    private companion object {
        /** Virtual time, so it bounds the trajectory and not the host. */
        val AWAIT = 2.seconds
    }
}
