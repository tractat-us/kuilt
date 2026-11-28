package us.tractat.kuilt.heddle

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.liveness.HeartbeatConfig
import us.tractat.kuilt.quilter.QuilterConfig
import us.tractat.kuilt.raft.RaftRole
import us.tractat.kuilt.raft.test.FakeRaftNode
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * [GovernedHeddleNode.awaitReserve] and [GovernedHeddleNode.withReservation] wait on the write gate
 * as well as on holdings (#3807): a gate awaiting this run's enroll is one more thing to wait for,
 * and a gate shut by a `depart` or an unreadable control entry answers [GateClosed] at once and to
 * every waiter, so no waiter is granted after the departure that promised none.
 *
 * One governed peer on a [FakeRaftNode] leader, as the other write-gate tests use, because the
 * unreadable-entry arm has to put bytes heddle cannot read into the committed log. Every arm reaches
 * a waiter that is really queued ([HeddleNode.waitersForTest]) before the gate moves.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class HeddleGovernedAwaitReserveTest {

    @Test
    fun aWaiterQueuedBeforeEnrollmentIsServedOnceTheEnrollApplies() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val peer = boot()
            assertIs<ControlOutcome.Applied>(peer.node.mint(peer.self, SUPPLY))
            assertIs<ControlOutcome.Applied>(peer.node.prepare(LANE))
            assertIs<ControlOutcome.Applied>(peer.node.activate(LANE.id))
            assertEquals(GateClosed(peer.self, GateClosed.Reason.AwaitingEnrollment), peer.node.reserve(LEAF, COST), "rig: not enrolled")

            val waiting = async(start = CoroutineStart.UNDISPATCHED) { peer.node.awaitReserve(LEAF, COST) }
            runCurrent()
            assertAll(
                { assertFalse(waiting.isCompleted, "a waiter before enrollment waits rather than answering GateClosed") },
                { assertEquals(1, peer.waiters, "rig: it is queued") },
            )
            assertIs<ControlOutcome.Applied>(peer.node.enroll(peer.self))
            fund(peer)
            assertIs<ReserveOutcome.Reserved>(waiting.await(), "the enroll applied and the leaf filled, so it reserves")
        }

    @Test
    fun aTimedWaiterBeforeEnrollmentTimesOutWhenTheEnrollNeverComes() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val peer = boot()
            val waiting = async(start = CoroutineStart.UNDISPATCHED) { peer.node.awaitReserve(LEAF, COST, 1.seconds) }
            runCurrent()
            assertEquals(1, peer.waiters, "rig: queued, not answered")
            advanceTimeBy(1.seconds + 1.milliseconds)
            runCurrent()
            assertEquals(TimedReserveOutcome.TimedOut, waiting.await())
        }

    @Test
    fun aDepartAnswersEveryQueuedWaiterAndALaterCallAtOnce() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val peer = enrolledWithAnEmptyLeaf()
            val first = async(start = CoroutineStart.UNDISPATCHED) { peer.node.awaitReserve(LEAF, COST) }
            val second = async(start = CoroutineStart.UNDISPATCHED) { peer.node.awaitReserve(LEAF, COST) }
            runCurrent()
            assertEquals(2, peer.waiters, "rig: both wait on the empty leaf")

            assertIs<ControlOutcome.Applied>(peer.node.depart())
            runCurrent()
            val closed = GateClosed(peer.self, GateClosed.Reason.Departed)
            val later = async(start = CoroutineStart.UNDISPATCHED) { peer.node.awaitReserve(LEAF, COST) }
            assertAll(
                { assertTrue(first.isCompleted && second.isCompleted, "the gate's move answers the queue, with no ledger change") },
                { assertEquals(closed, first.getCompleted()) },
                { assertEquals(closed, second.getCompleted()) },
                { assertEquals(closed, later.getCompleted(), "a call after the depart answers at once") },
                { assertEquals(0, peer.waiters) },
            )
        }

    @Test
    fun anUnreadableControlEntryAnswersEveryQueuedWaiterAndALaterCallAtOnce() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val peer = enrolledWithAnEmptyLeaf()
            val first = async(start = CoroutineStart.UNDISPATCHED) { peer.node.awaitReserve(LEAF, COST) }
            val second = async(start = CoroutineStart.UNDISPATCHED) { peer.node.awaitReserve(LEAF, COST, 1.seconds) }
            runCurrent()
            assertEquals(2, peer.waiters, "rig: both wait on the empty leaf")

            val bytes = ControlLogVectors.taggedAtVersion(99)
            assertIs<ControlEntry.Unreadable>(ControlLogCodec.decode(bytes), "rig: the codec cannot read it")
            val entry = peer.raft.pushCommitted(bytes)
            runCurrent()
            val closed = GateClosed(peer.self, GateClosed.Reason.UnreadableControlEntry(entry.index, 99))
            val later = async(start = CoroutineStart.UNDISPATCHED) { peer.node.awaitReserve(LEAF, COST, 1.seconds) }
            assertAll(
                { assertEquals(closed, first.getCompleted()) },
                { assertEquals(closed, second.getCompleted()) },
                { assertEquals(closed, later.getCompleted(), "a later call answers at once") },
            )
        }

    /**
     * The safety property: a waiter queued while the gate was open, whose holdings free up only after
     * the depart, is refused rather than granted. The earmark freed by the cancel wakes it through the
     * ledger's own retry, so this holds on the try's read of the gate even with no gate wake at all.
     */
    @Test
    fun aWaiterIsNeverGrantedAfterTheDepart() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val peer = enrolledWithAnEmptyLeaf()
            fund(peer)
            val held = assertIs<ReserveOutcome.Reserved>(peer.node.reserve(LEAF, peer.available()), "rig: the leaf is earmarked whole")
            val waiting = async(start = CoroutineStart.UNDISPATCHED) { peer.node.awaitReserve(LEAF, COST) }
            runCurrent()
            assertEquals(1, peer.waiters, "rig: it waits behind the earmark")

            assertIs<ControlOutcome.Applied>(peer.node.depart())
            peer.node.cancel(held.id)
            runCurrent()
            assertAll(
                { assertEquals(GateClosed(peer.self, GateClosed.Reason.Departed), waiting.getCompleted()) },
                { assertEquals(0L, peer.node.earmarked(LEAF), "nothing was reserved after the departure") },
            )
        }

    @Test
    fun withReservationChargesAsTheStaticNodeDoes() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val peer = enrolledWithAnEmptyLeaf()
            fund(peer)
            val before = peer.held()
            val unsettled = peer.node.withReservation(LEAF, COST) { "ran" }
            val afterUnsettled = peer.held()
            val settled = peer.node.withReservation(LEAF, COST) { id -> peer.node.complete(id, 3L) }
            assertAll(
                { assertEquals(ReservationResult.Ran("ran"), unsettled) },
                { assertEquals(COST, before - afterUnsettled, "a block that left its id unsettled is charged maximumCost") },
                { assertIs<ReservationResult.Ran<Unit>>(settled) },
                { assertEquals(3L, afterUnsettled - peer.held(), "a block that settled its id is charged what it said") },
                { assertEquals(0L, peer.node.earmarked(LEAF), "nothing stays earmarked") },
            )
        }

    @Test
    fun theSampleRunsOnAFundedLeafAndAnswersGateClosedAfterADepart() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val peer = enrolledWithAnEmptyLeaf()
            fund(peer)
            val ran = peer.node.sampleGovernedWithReservation(LEAF, patience = 1.seconds)
            assertIs<ControlOutcome.Applied>(peer.node.depart())
            runCurrent()
            val refused = peer.node.sampleGovernedWithReservation(LEAF, patience = 1.seconds)
            assertAll(
                { assertEquals("ran", ran) },
                { assertEquals("gate closed: Departed", refused) },
            )
        }

    private class Peer(val node: GovernedHeddleNode, val raft: FakeRaftNode) {
        val self: ReplicaId get() = node.self
        val waiters: Int get() = node.waitersForTest

        fun held(): Long = node.ledger.value.holdings(LEAF, self)

        fun available(): Long = held() - node.earmarked(LEAF)
    }

    /** Schedule at the root until [peer]'s leaf holds at least half the supply, asserting the rig got there. */
    private fun TestScope.fund(peer: Peer) {
        peer.node.advertise(LANE.id, Demand(SUPPLY, SUPPLY))
        repeat(20) {
            if (peer.held() >= SUPPLY / 2) return
            peer.node.schedule(ROOT)
            runCurrent()
        }
        error("rig: the leaf never filled, holding ${peer.held()}")
    }

    private suspend fun TestScope.enrolledWithAnEmptyLeaf(): Peer {
        val peer = boot()
        assertIs<ControlOutcome.Applied>(peer.node.enroll(peer.self))
        assertIs<ControlOutcome.Applied>(peer.node.mint(peer.self, SUPPLY))
        assertIs<ControlOutcome.Applied>(peer.node.prepare(LANE))
        assertIs<ControlOutcome.Applied>(peer.node.activate(LANE.id))
        runCurrent()
        assertEquals(0L, peer.held(), "rig: the leaf starts empty")
        return peer
    }

    private suspend fun TestScope.boot(): Peer {
        val raft = FakeRaftNode(initialRole = RaftRole.Leader)
        val seam = InMemoryLoom().host(Pattern("heddle-governed-await"))
        val node = backgroundScope.heddleGoverned(
            seam = seam, self = ReplicaId(seam.selfId.value), raft = raft, root = ROOT,
            clock = { Instant.fromEpochMilliseconds(testScheduler.currentTime) },
            config = CONFIG, incarnation = "governed-await", epoch = 0L,
        )
        return Peer(node, raft)
    }

    private companion object {
        val ROOT = GroupId("root")
        val LANE: AttachmentRecord = draft("root") { lane("leaf") }.lower().single()
        val LEAF: GroupId = LANE.child
        const val SUPPLY = 100L
        const val COST = 10L
        val CONFIG = HeddleConfig(
            policy = PolicyConfig(quantum = 10L),
            maxHoldingsPerPeer = 100_000L,
            demandTtl = 30.seconds,
            quilter = QuilterConfig(antiEntropyInterval = 100.milliseconds, fullStateRetryLimit = 0, expectVirtualTime = true),
            heartbeat = HeartbeatConfig(),
            random = Random(29),
        )
    }
}
