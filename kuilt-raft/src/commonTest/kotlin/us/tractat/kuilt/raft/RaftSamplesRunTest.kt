package us.tractat.kuilt.raft

import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.raft.internal.RaftEngine
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Runs every `@sample` in `:kuilt-raft`. Mirrors `StoreSamplesRunTest`.
 *
 * A sample is *compiled* as part of `commonTest`, so a stale API breaks the build — but its
 * `check(…)` calls execute only if something calls the function. The citation gate answers
 * "does the quote in the docs match the source?"; running the sample is the only thing that
 * answers "is the source true?" (#2116).
 *
 * The test returns the [TestResult] rather than swallowing it: on wasm the result is a promise the
 * framework must receive to await, so discarding it would make the test pass without running the
 * sample to completion.
 *
 * **What this proves is bounded by the store the sample runs against.** [sampleDurableRaftStorage]
 * uses `InMemoryDurableStore`, which keeps nothing across a process exit — so the reopen it performs
 * is a real second pass through the adapter's encoder and decoder, and the *durability* half of the
 * claim is not exercised here at all. The conformance subclasses over the platform stores carry
 * that one.
 */
class RaftSamplesRunTest {

    @Test
    fun durableRaftStorageHolds(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) { sampleDurableRaftStorage() }

    @Test
    fun durableClientIdentityHolds(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) { sampleDurableClientIdentity() }

    @Test
    fun noPeerRaftTransportHolds(): TestResult = raftRunTest {
        sampleNoPeerRaftTransport(backgroundScope, fastRaftConfig())
    }

    @Test
    fun addAVoterHolds(): TestResult = raftRunTest {
        val (a, b, c) = listOf(NodeId("a"), NodeId("b"), NodeId("c"))
        val sim = RaftSimulation(listOf(a, b, c), this, backgroundScope) { id, transport, storage, scope ->
            scope.raftNode(ClusterConfig(setOf(a), setOf(b, c) - id), transport, storage, fastRaftConfig())
        }
        sim.crash(c)
        val leader = sim.awaitLeader(among = setOf(a))
        sampleAddAVoter(leader, joiner = b)
        sampleAddAVoter(leader, joiner = c)
        assertEquals(ClusterConfig(setOf(a, b), setOf(c)), leader.membership.value, "b is a voter, and c, which is away, is not")
    }

    @Test
    fun needsUpdateHolds(): TestResult = raftRunTest {
        val self = NodeId("a")
        val storage = InMemoryRaftStorage()
        storage.saveTermAndVotedFor(1, self)
        storage.appendEntries(listOf(LogEntry(index = 1, term = 1, command = byteArrayOf(1), needs = 1)))
        val node = backgroundScope.raftNode(ClusterConfig(setOf(self)), NoPeerRaftTransport(self), storage, fastRaftConfig())
        var asked = false
        assertFalse(node.needsUpdate.value, "not before it has read its storage")
        sampleNeedsUpdate(node) { asked = true }
        assertTrue(asked)
        assertEquals(0L, testScheduler.currentTime, "as soon as it has read its storage")
    }

    /** `a` is the only voter, and too old for its log. `b` is a learner that can read it. */
    @Test
    fun groupWaitsForUpdateHolds(): TestResult = raftRunTest {
        val (a, b) = listOf(NodeId("a"), NodeId("b"))
        val sim = RaftSimulation(listOf(a, b), this, backgroundScope, knows = { if (it == b) 1 else 0 }) { id, transport, storage, scope ->
            RaftEngine(ClusterConfig(setOf(a), setOf(b)), transport, storage, fastRaftConfig(), scope, onMetric = null, knows = if (id == b) 1 else 0)
        }
        sim.crash(a)
        sim.storages.getValue(a).saveTermAndVotedFor(1, a)
        sim.storages.getValue(a).appendEntries(listOf(LogEntry(index = 1, term = 1, command = byteArrayOf(1), needs = 1)))
        sim.restart(a)
        val shown = listOf(a, b).associateWith { mutableListOf<String?>() }
        shown.forEach { (id, said) -> backgroundScope.launch { sampleGroupWaitsForUpdate(sim.nodes.getValue(id)) { said += it } } }
        sim.awaitNode(b) { it.groupWaitsForUpdate.value }
        sim.settle()
        assertEquals("Update this app to go on.", shown.getValue(a).last())
        assertEquals("The game waits until the others have updated.", shown.getValue(b).last())
    }
}
