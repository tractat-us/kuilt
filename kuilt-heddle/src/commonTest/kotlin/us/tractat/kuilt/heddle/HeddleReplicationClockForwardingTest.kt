/**
 * The replicated ledger's [Quilter] reads the monotonic `replicationClock` its front door was given,
 * and never the node's wall clock (#3623).
 *
 * A lone [Quilter], with no peers and no writes, reads its clock some fixed number of times per
 * anti-entropy round. Each test first measures that number, `r` over [ROUNDS] rounds, on a bare
 * [Quilter] built on the same config. A lone node whose one Quilter holds the injected clock then
 * reads it exactly `r` times. Counting against a measured `r` keeps the expectation out of
 * `:kuilt-quilter`'s internals. An exact count, rather than "read at least once", also catches a
 * node that builds a second Quilter on the same clock.
 *
 * The node's wall clock is a `() -> Instant`, a different type, so its reads by the demand board and
 * the liveness detectors never reach the counter: a node that went on feeding its wall clock to its
 * Quilter reads the counter zero times.
 */
@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.heddle

import kotlinx.atomicfu.atomic
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.serializer
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.crdt.GSet
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.quilter.MonotonicMillis
import us.tractat.kuilt.quilter.Quilter
import us.tractat.kuilt.quilter.QuilterConfig
import us.tractat.kuilt.raft.NodeId
import us.tractat.kuilt.raft.RaftRole
import us.tractat.kuilt.raft.test.FakeRaftNode
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

private val CLOCK_QUILTER_CONFIG = QuilterConfig(
    antiEntropyInterval = 100.milliseconds,
    fullStateRetryInterval = 150.milliseconds,
    expectVirtualTime = true,
)

private const val ROUNDS = 5

/** A virtual-time [MonotonicMillis] that counts its reads. */
private class CountingClock(private val scope: TestScope) : MonotonicMillis {
    private val count = atomic(0)
    val reads: Int get() = count.value

    override fun now(): Long {
        count.incrementAndGet()
        return scope.testScheduler.currentTime
    }
}

/**
 * Runs [ROUNDS] anti-entropy rounds and returns how many times [clock] was read during them.
 * The reads made while starting up are excluded, so only the per-round reads are counted.
 */
private fun TestScope.readsOverRounds(clock: CountingClock): Int {
    testScheduler.runCurrent()
    val before = clock.reads
    testScheduler.advanceTimeBy(CLOCK_QUILTER_CONFIG.antiEntropyInterval * ROUNDS + 1.milliseconds)
    return clock.reads - before
}

/**
 * Reads of the clock by one bare, lone [Quilter] over [ROUNDS] rounds on [CLOCK_QUILTER_CONFIG]: the
 * unit the node's count is compared with. Asserted positive, since with no reads to count every arm
 * below would pass on zero.
 */
private suspend fun TestScope.loneQuilterReads(): Int {
    val clock = CountingClock(this)
    Quilter(
        seam = InMemoryLoom().host(Pattern("lone-quilter-calibration")),
        initial = GSet.empty<String>(),
        valueSerializer = GSet.serializer(String.serializer()),
        scope = backgroundScope,
        config = CLOCK_QUILTER_CONFIG,
        clock = clock,
        random = Random(1),
    )
    val reads = readsOverRounds(clock)
    assertTrue(
        reads > 0,
        "a lone Quilter read its clock 0 times over $ROUNDS anti-entropy rounds; this rig counts " +
            "per-round reads, so it now needs traffic (a peer or a write) to make the clock read",
    )
    return reads
}

class HeddleReplicationClockForwardingTest {

    private val root = GroupId("root")

    private fun config() = HeddleConfig(
        policy = PolicyConfig(quantum = 10L),
        maxHoldingsPerPeer = 1_000L,
        quilter = CLOCK_QUILTER_CONFIG,
        random = Random(3623),
    )

    private fun TestScope.wallClock(): () -> Instant = { Instant.fromEpochMilliseconds(testScheduler.currentTime) }

    @Test
    fun aStaticNodesLedgerReadsTheInjectedClock() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val perQuilter = loneQuilterReads()
        val clock = CountingClock(this)
        val seam = InMemoryLoom().host(Pattern("heddle-replication-clock-static"))
        val self = ReplicaId(seam.selfId.value)
        backgroundScope.heddleStatic(
            seam = seam,
            self = self,
            root = root,
            mint = mapOf(self to 100L),
            clock = wallClock(),
            config = config(),
            epoch = 0L,
            replicationClock = clock,
        )

        assertEquals(perQuilter, readsOverRounds(clock))
    }

    @Test
    fun aGovernedNodesLedgerReadsTheInjectedClock() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val perQuilter = loneQuilterReads()
        val clock = CountingClock(this)
        val seam = InMemoryLoom().host(Pattern("heddle-replication-clock-governed"))
        val self = ReplicaId(seam.selfId.value)
        backgroundScope.heddleGoverned(
            seam = seam,
            self = self,
            raft = FakeRaftNode(selfId = NodeId(self.value), initialRole = RaftRole.Leader),
            root = root,
            clock = wallClock(),
            config = config(),
            incarnation = "replication-clock",
            epoch = 0L,
            replicationClock = clock,
        )

        assertEquals(perQuilter, readsOverRounds(clock))
    }
}
