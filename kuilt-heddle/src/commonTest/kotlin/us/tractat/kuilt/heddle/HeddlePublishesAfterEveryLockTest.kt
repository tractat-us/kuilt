package us.tractat.kuilt.heddle

import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.liveness.HeartbeatConfig
import us.tractat.kuilt.liveness.PartitionEvent
import us.tractat.kuilt.quilter.MonotonicMillis
import us.tractat.kuilt.quilter.QuilterConfig
import us.tractat.kuilt.raft.NodeId
import us.tractat.kuilt.raft.RaftRole
import us.tractat.kuilt.raft.test.FakeRaftNode
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * #4165, #4128's follow-up: nothing a consumer wrote runs under any of heddle's locks, the control
 * lock and the node's included, not only the replicator's.
 *
 * Each arm runs the node on [StandardTestDispatcher] and the code under test on
 * [UnconfinedTestDispatcher], so a publication or a completion resumes that code inline on the
 * thread that made it, wherever that thread is. The node's own work then runs as a task off the
 * scheduler rather than inside an unconfined resume, which would queue a nested resume until it
 * returned and so hide the lock it was made under. Each arm also asserts the resume happened before
 * the call that caused it returned, the witness that it ran inline rather than later.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class HeddlePublishesAfterEveryLockTest {

    /** A control apply writes the ledger: its collector runs once the control lock is let go too. */
    @Test
    fun aLedgerCollectorResumedByAControlApplyRunsWithNoLockHeld() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val peer = boot()
            assertIs<ControlOutcome.Applied>(peer.node.enroll(peer.self))
            val seen = mutableListOf<String>()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                peer.node.ledger.collect { ledger ->
                    if (ledger.holdings(ROOT, peer.self) > 0L) seen += peer.node.locksHeldForTest
                }
            }
            runCurrent()
            assertIs<ControlOutcome.Applied>(peer.node.mint(peer.self, SUPPLY))
            val seenWhenTheMintReturned = seen.toList()
            assertAll(
                { assertEquals(SUPPLY, peer.node.ledger.value.holdings(ROOT, peer.self), "rig: the mint reached the ledger") },
                {
                    assertEquals(
                        listOf("control=false node=false replicator=false"),
                        seenWhenTheMintReturned,
                        "the collector ran before the mint returned, holding no lock",
                    )
                },
            )
        }

    /** The apply completes the call that proposed the act: it resumes once the control lock is let go. */
    @Test
    fun aControlCallResumedByItsApplyRunsWithNoLockHeld() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val peer = boot()
            assertIs<ControlOutcome.Applied>(peer.node.enroll(peer.self))
            val resumed = mutableListOf<String>()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                val outcome = peer.node.mint(peer.self, SUPPLY)
                resumed += "${outcome::class.simpleName} ${peer.node.locksHeldForTest}"
            }
            assertEquals(emptyList(), resumed, "rig: the call waits for its apply")
            runCurrent()
            assertEquals(listOf("Applied control=false node=false replicator=false"), resumed, "resumed holding no lock")
        }

    /**
     * An enroll's node-side effect, [ControlMembershipSink.enrolled], attaches a detector and moves
     * [HeddleNode.unreachable]. It runs once the control lock is let go, before the enroll's caller
     * resumes.
     */
    @Test
    fun anEnrollsMembershipEffectRunsOutsideTheControlLock() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val raft = FakeRaftNode(selfId = NodeId("solo"), initialRole = RaftRole.Leader)
            val self = ReplicaId("solo")
            val effects = mutableListOf<String>()
            lateinit var plane: HeddleControlPlane
            plane = HeddleControlPlane(
                raft = raft, self = self, scope = backgroundScope,
                sink = DiscardingControlSink,
                membership = ControlMembershipSink { replica -> effects += "enrolled ${replica.value} control=${plane.isLockHeldByThisThreadForTest()}" },
                gateMoved = {}, barrier = ControlBarrierSink { SlotFinals.ZERO },
                initial = EntitlementLedger.bootstrap(ROOT, emptyMap(), nonce = "publishes-after-every-lock"),
                incarnation = "membership",
            )
            assertIs<ControlOutcome.Applied>(plane.submit(ControlCommand.Enroll(self)))
            assertEquals(listOf("enrolled solo control=false"), effects, "the effect ran before the enroll returned, outside the control lock")
        }

    /** A detector's report moves [HeddleNode.unreachable]: its collector runs once the node's lock is let go. */
    @Test
    fun anUnreachableCollectorResumedByALivenessEventRunsWithNoLockHeld() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val h = staticCluster(ROOT, peers = 2, mint = mapOf(0 to SUPPLY, 1 to SUPPLY), topology = TOPOLOGY)
            h.pump()
            val node = h.peers[0].node
            val replica = h.peers[1].id
            val peer = PeerId(replica.value)
            val detector = assertNotNull(node.detectorForTest(peer), "rig: the peer is watched")
            val seen = mutableListOf<String>()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                node.unreachable.collect { if (replica in it) seen += node.locksHeldForTest }
            }
            runCurrent()
            assertEquals(emptyList(), seen, "rig: the peer starts reachable")
            node.handleDetectorEventForTest(
                PartitionEvent.PeerUnresponsive(peer, now(), PartitionEvent.Reason.Timeout),
                detector,
            )
            assertEquals(listOf("node=false replicator=false"), seen, "the collector ran inside the call, holding no lock")
        }

    /** Attaching a fresh detector clears its peer from [HeddleNode.unreachable]: the same, from the other site. */
    @Test
    fun anUnreachableCollectorResumedByAnAttachRunsWithNoLockHeld() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val h = staticCluster(ROOT, peers = 2, mint = mapOf(0 to SUPPLY, 1 to SUPPLY), topology = TOPOLOGY)
            h.pump()
            val node = h.peers[0].node
            val replica = h.peers[1].id
            h.partition(1)
            h.pump(90.seconds.inWholeMilliseconds)
            assertTrue(replica in node.unreachable.value, "rig: the silenced peer was given up")
            h.heal(1)
            val seen = mutableListOf<String>()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                node.unreachable.collect { if (replica !in it) seen += node.locksHeldForTest }
            }
            runCurrent()
            assertEquals(emptyList(), seen, "rig: the peer is still unreachable")
            node.remonitorOnEnrollment(replica)
            assertEquals(listOf("node=false replicator=false"), seen, "the collector ran inside the call, holding no lock")
        }

    private class Peer(val node: GovernedHeddleNode) {
        val self: ReplicaId get() = node.self
    }

    private suspend fun TestScope.boot(): Peer {
        val raft = FakeRaftNode(initialRole = RaftRole.Leader)
        val seam = InMemoryLoom().host(Pattern("heddle-publishes-after-every-lock"))
        val node = backgroundScope.heddleGoverned(
            seam = seam, self = ReplicaId(seam.selfId.value), raft = raft, root = ROOT,
            clock = { now() },
            replicationClock = MonotonicMillis { testScheduler.currentTime },
            config = CONFIG, incarnation = "publishes-after-every-lock", epoch = 0L,
        )
        return Peer(node)
    }

    private fun TestScope.now(): Instant = Instant.fromEpochMilliseconds(testScheduler.currentTime)

    private companion object {
        val ROOT = GroupId("root")
        val TOPOLOGY = listOf(
            AttachmentRecord(AttachmentId("e1"), ROOT, GroupId("g1"), Weight.ONE),
            AttachmentRecord(AttachmentId("e2"), ROOT, GroupId("g2"), Weight.ONE),
        )
        const val SUPPLY = 100L
        val CONFIG = HeddleConfig(
            policy = PolicyConfig(quantum = 10L),
            maxHoldingsPerPeer = 100_000L,
            demandTtl = 30.seconds,
            quilter = QuilterConfig(antiEntropyInterval = 100.milliseconds, fullStateRetryLimit = 0, expectVirtualTime = true),
            heartbeat = HeartbeatConfig(),
            random = Random(41),
        )
    }
}
