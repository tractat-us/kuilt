package us.tractat.kuilt.heddle

import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.quilter.MonotonicMillis
import us.tractat.kuilt.raft.NodeId
import us.tractat.kuilt.raft.RaftRole
import us.tractat.kuilt.raft.test.FakeRaftNode
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import kotlin.random.Random
import kotlin.test.Test

/**
 * Runs the two `:kuilt-heddle` samples that take a fixture, `sampleHeddleNode` and
 * `sampleHeddleGoverned`, which the guide quotes as its setup.
 *
 * `HeddleSamplesRunTest` in `:kuilt-heddle-core` runs every zero-argument sample, and
 * `verifySamplesAreRun` exempts these two because they take a `Seam` and a `CoroutineScope`. A
 * quoted sample that nothing runs can assert something false and still compile, so this hands each
 * one a single-peer seam (and, for the governed one, a Raft node that is already leader) and lets
 * its own `check` calls run. The nodes live on `backgroundScope`, which the test cancels at its end.
 *
 * The static sample's checks are what its KDoc promises: the round delegates, the reserve lands,
 * and two completions at seven take seven off the leaf's holdings once and release the earmark.
 * Without them this test proved only that the sample does not throw, and a sample whose reserve
 * came back `NoHoldings` skipped its completions and still passed.
 */
class HeddleNodeSamplesRunTest {

    @Test
    fun staticNodeSampleRuns() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val seam = InMemoryLoom().host(Pattern("heddle-sample-static"))
        backgroundScope.sampleHeddleNode(seam, MonotonicMillis { testScheduler.currentTime }, Random(1))
    }

    @Test
    fun governedNodeSampleRuns() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val seam = InMemoryLoom().host(Pattern("heddle-sample-governed"))
        val raft = FakeRaftNode(selfId = NodeId(seam.selfId.value), initialRole = RaftRole.Leader)
        backgroundScope.sampleHeddleGoverned(seam, raft, MonotonicMillis { testScheduler.currentTime }, Random(1))
    }
}
