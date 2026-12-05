package us.tractat.kuilt.heddle

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.CloseReason
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.crdt.piece
import us.tractat.kuilt.quilter.MonotonicMillis
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/**
 * [HeddleNode.awaitReserve] (#3559): it wakes on a ledger change and on a local release, serves one
 * leaf's waiters first come first served, passes the turn on however a head leaves, holds nothing
 * after a timeout, and answers instead of waiting when the leaf cannot be reserved against.
 *
 * Every waiter's state is read without suspending (`isCompleted`, `getCompleted`, the node's
 * counters), so a regression reds here instead of hanging on a wait nobody serves. Bounded `pump`s
 * only, never `advanceUntilIdle`: the replicator and liveness timers re-arm forever.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class HeddleNodeAwaitReserveTest {

    private val root = GroupId("root")
    private val g1 = GroupId("g1")
    private val g2 = GroupId("g2")
    private val e1 = AttachmentId("e1")
    private val e2 = AttachmentId("e2")
    private fun flatTopology(): List<AttachmentRecord> = listOf(
        AttachmentRecord(e1, root, g1, Weight.ONE),
        AttachmentRecord(e2, root, g2, Weight.ONE),
    )

    /** One static peer minted 100 at the root, over root → {g1, g2}, on [nodeScope]. */
    private suspend fun TestScope.onePeer(nodeScope: CoroutineScope = backgroundScope): StaticCluster =
        staticCluster(root, peers = 1, mint = mapOf(0 to 100L), topology = flatTopology(), nodeScope = nodeScope)
            .also { it.pump() }

    private val StaticCluster.node: HeddleNode get() = peers[0].node

    /** Delegate down e1 until g1's edge carries [outstanding], through the node's own [HeddleNode.schedule]. */
    private fun StaticCluster.fundG1(outstanding: Long) {
        node.advertise(e1, Demand(targetOutstanding = outstanding, maximumUsefulGrant = outstanding))
        node.schedule(root)
        pump()
    }

    private fun StaticCluster.heldAtG1(): Long = node.ledger.value.holdings(g1, node.self)

    // ── wakes ────────────────────────────────────────────────────────────────────

    @Test
    fun aDelegationThisPeerSchedulesWakesTheWaiter() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val c = onePeer()
        val waiter = async { c.node.awaitReserve(g1, 10L) }
        runCurrent()
        assertEquals(1, c.node.waitersForTest, "the rig: g1 holds nothing, so the waiter queues")
        // `schedule` serves no waiter itself: only the ledger wake can see what it delegated.
        c.fundG1(50L)
        assertAll(
            { assertTrue(waiter.isCompleted, "the delegation woke the waiter") },
            { assertIs<ReserveOutcome.Reserved>(waiter.getCompleted()) },
            { assertEquals(10L, c.node.earmarked(g1)) },
            { assertEquals(50L, c.heldAtG1(), "the rig: the schedule delegated 50 to g1") },
        )
    }

    /**
     * A restarted peer boots from its mint and gets its own earlier delegation back from the others
     * by anti-entropy: a merge, not a local write, is what raises its holdings. Peer A here has
     * forgotten delegating 50 to g1; peer B still carries it.
     */
    @Test
    fun aMergeThatBringsBackThisPeersDelegationWakesTheWaiter() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val loom = InMemoryLoom()
        val seamA = loom.host(Pattern("await-reserve-merge"))
        val seamB = loom.join(InMemoryTag("peer-1"))
        val a = ReplicaId(seamA.selfId.value)
        val b = ReplicaId(seamB.selfId.value)
        val minted = buildInitialLedger(root, mapOf(a to 100L, b to 0L), flatTopology())
        val delegated = minted.piece(checkNotNull(minted.delegate(a, e1, 50L)) { "rig: the delegation refused" })
        val clock: () -> Instant = { Instant.fromEpochMilliseconds(testScheduler.currentTime) }
        val replicationClock = MonotonicMillis { testScheduler.currentTime }
        // A is cut off until its waiter has queued, so the merge cannot land first.
        val gateA = GatedSeam(seamA).apply { connected.value = false }
        val nodeA = HeddleNode(backgroundScope, gateA, a, minted, clock, replicationClock, heddleTestConfig(seed = 1), epoch = 1L)
        HeddleNode(backgroundScope, seamB, b, delegated, clock, replicationClock, heddleTestConfig(seed = 2), epoch = 0L)
        val waiter = async { nodeA.sampleAwaitReserve(g1) }
        advanceTimeBy(400L)
        runCurrent()
        assertAll(
            { assertEquals(1, nodeA.waitersForTest, "the rig: the waiter queues") },
            { assertEquals(0L, nodeA.ledger.value.holdings(g1, a), "the rig: A holds nothing at g1 until the merge") },
        )
        gateA.connected.value = true
        advanceTimeBy(1_000L)
        runCurrent()
        assertAll(
            { assertTrue(waiter.isCompleted, "the merge woke the waiter") },
            { assertEquals("ran", waiter.getCompleted()) },
            { assertEquals(7L, nodeA.ledger.value.edge(e1)?.spent, "the sample charged what it ran") },
        )
    }

    @Test
    fun aLocalCompleteWakesTheWaiter() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val c = onePeer()
        c.fundG1(50L)
        val hold = assertIs<ReserveOutcome.Reserved>(c.node.reserve(g1, 50L)).id
        val waiter = async { c.node.awaitReserve(g1, 10L) }
        runCurrent()
        assertEquals(1, c.node.waitersForTest, "the rig: everything at g1 is earmarked")
        c.node.complete(hold, 30L)
        // Read before any dispatch: the waiter reserves on its own coroutine, never inside the complete.
        val earmarkedInsideTheCall = c.node.earmarked(g1)
        runCurrent()
        assertAll(
            { assertEquals(0L, earmarkedInsideTheCall, "complete only woke the waiter") },
            { assertIs<ReserveOutcome.Reserved>(waiter.getCompleted()) },
            { assertEquals(10L, c.node.earmarked(g1)) },
        )
    }

    /** A cancel charges nothing, so the ledger does not move at all: the local release is the only wake. */
    @Test
    fun aLocalCancelWakesTheWaiter() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val c = onePeer()
        c.fundG1(50L)
        val hold = assertIs<ReserveOutcome.Reserved>(c.node.reserve(g1, 50L)).id
        val waiter = async { c.node.awaitReserve(g1, 50L) }
        runCurrent()
        assertEquals(1, c.node.waitersForTest, "the rig: everything at g1 is earmarked")
        val ledgerBefore = c.node.ledger.value
        c.node.cancel(hold)
        c.pump()
        assertAll(
            { assertEquals(ledgerBefore, c.node.ledger.value, "the rig: a cancel leaves the ledger as it was") },
            { assertIs<ReserveOutcome.Reserved>(waiter.getCompleted()) },
            { assertEquals(50L, c.node.earmarked(g1)) },
        )
    }

    // ── first come, first served ─────────────────────────────────────────────────

    @Test
    fun aLaterSmallerRequestDoesNotJumpTheHeadOfTheLine() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val c = onePeer()
        c.fundG1(50L)
        val hold = assertIs<ReserveOutcome.Reserved>(c.node.reserve(g1, 50L)).id
        val first = async { c.node.awaitReserve(g1, 40L) }
        runCurrent()
        val second = async { c.node.awaitReserve(g1, 10L) }
        runCurrent()
        // 35 is left: too little for the head's 40, enough for the 10 behind it.
        c.node.complete(hold, 15L)
        c.pump()
        val freeAfterTheComplete = c.heldAtG1() - c.node.earmarked(g1)
        val aReserveBehindThem = c.node.reserve(g1, 5L)
        val bothWaiting = !first.isCompleted && !second.isCompleted
        // Delegate 50 more: both now fit, and are served in arrival order.
        c.fundG1(85L)
        assertAll(
            { assertEquals(35L, freeAfterTheComplete, "the rig: 35 free, which would cover the second") },
            { assertTrue(bothWaiting, "neither was served: the head did not fit, and nobody behind it was tried") },
            { assertEquals(ReserveOutcome.NoHoldings, aReserveBehindThem, "a reserve does not jump the queue either") },
            { assertIs<ReserveOutcome.Reserved>(first.getCompleted()) },
            { assertIs<ReserveOutcome.Reserved>(second.getCompleted()) },
            { assertEquals(50L, c.node.earmarked(g1)) },
        )
    }

    @Test
    fun aCancelledHeadLetsTheWaiterBehindItIn() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val c = onePeer()
        c.fundG1(50L)
        assertIs<ReserveOutcome.Reserved>(c.node.reserve(g1, 45L))
        val head = launch { c.node.awaitReserve(g1, 40L) }
        runCurrent()
        val behind = async { c.node.awaitReserve(g1, 5L) }
        runCurrent()
        val bothQueued = c.node.waitersForTest
        head.cancel()
        runCurrent()
        assertAll(
            { assertEquals(2, bothQueued, "the rig: the 5 waits behind the 40, though 5 is free") },
            { assertIs<ReserveOutcome.Reserved>(behind.getCompleted(), "the head left, so the 5 is served") },
            { assertEquals(50L, c.node.earmarked(g1)) },
        )
    }

    // ── leaving the queue ────────────────────────────────────────────────────────

    @Test
    fun aWaiterCancelledWhileQueuedLeavesNoTrace() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val c = onePeer()
        val waiter = launch { c.node.awaitReserve(g1, 10L) }
        runCurrent()
        assertEquals(1, c.node.waitersForTest, "the rig: the waiter queues")
        waiter.cancel()
        runCurrent()
        // Read before funding: a waiter left in the queue would block the reserve below.
        val queued = c.node.waitersForTest
        c.fundG1(50L)
        assertAll(
            { assertEquals(0, queued, "the cancelled waiter left its queue") },
            { assertEquals(0L, c.node.earmarked(g1)) },
            { assertIs<ReserveOutcome.Reserved>(c.node.reserve(g1, 50L), "all of g1 is free") },
        )
    }

    /**
     * The window between a head being woken and its try: the cancel wakes it, and it is cancelled
     * before it runs. A cancel moves no ledger, so the only wake the waiter behind can get is the one
     * the leaving head passes on.
     */
    @Test
    fun aHeadCancelledBetweenItsWakeAndItsTryPassesTheTurnOn() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val c = onePeer()
        c.fundG1(50L)
        val hold = assertIs<ReserveOutcome.Reserved>(c.node.reserve(g1, 50L)).id
        var headRan = false
        val head = launch {
            c.node.awaitReserve(g1, 10L)
            headRan = true
        }
        runCurrent()
        val behind = async { c.node.awaitReserve(g1, 10L) }
        runCurrent()
        val bothQueued = c.node.waitersForTest
        c.node.cancel(hold)
        head.cancel()
        runCurrent()
        assertAll(
            { assertEquals(2, bothQueued, "the rig: both wait, the head first") },
            { assertFalse(headRan, "the head never got past awaitReserve") },
            { assertIs<ReserveOutcome.Reserved>(behind.getCompleted(), "the head passed its turn on") },
            { assertEquals(10L, c.node.earmarked(g1), "only the waiter behind holds an earmark") },
            { assertEquals(0, c.node.waitersForTest) },
        )
    }

    @Test
    fun aHeadThatTimesOutPassesTheTurnOn() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val c = onePeer()
        c.fundG1(50L)
        assertIs<ReserveOutcome.Reserved>(c.node.reserve(g1, 45L))
        val head = async { c.node.awaitReserve(g1, 40L, timeout = 100.milliseconds) }
        runCurrent()
        val behind = async { c.node.awaitReserve(g1, 5L) }
        runCurrent()
        val behindWaitedForTheHead = !behind.isCompleted
        advanceTimeBy(150L)
        runCurrent()
        assertAll(
            { assertTrue(behindWaitedForTheHead, "the rig: the 5 waits behind the 40, though 5 is free") },
            { assertEquals(TimedReserveOutcome.TimedOut, head.getCompleted()) },
            { assertIs<ReserveOutcome.Reserved>(behind.getCompleted(), "the head timed out, so the 5 is served") },
            { assertEquals(50L, c.node.earmarked(g1)) },
        )
    }

    // ── the timed form ───────────────────────────────────────────────────────────

    @Test
    fun aTimedWaitMetInTimeReserves() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val c = onePeer()
        val waiter = async { c.node.sampleAwaitReserveFor(g1, patience = 1_000.milliseconds) }
        runCurrent()
        c.fundG1(50L)
        assertAll(
            { assertNotNull(waiter.getCompleted(), "the delegation came in time") },
            { assertEquals(10L, c.node.earmarked(g1), "the caller holds its earmark") },
        )
    }

    @Test
    fun aTimedWaitThatRunsOutHoldsNothing() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val c = onePeer()
        val waiter = async { c.node.sampleAwaitReserveFor(g1, patience = 100.milliseconds) }
        runCurrent()
        assertEquals(1, c.node.waitersForTest, "the rig: g1 holds nothing, so the waiter queues")
        c.pump()
        val answeredBeforeFunding = waiter.isCompleted
        c.fundG1(50L)
        assertAll(
            { assertTrue(answeredBeforeFunding, "the timeout answered the wait") },
            { assertNull(waiter.getCompleted(), "it timed out") },
            { assertEquals(0, c.node.waitersForTest, "the waiter left its queue") },
            { assertEquals(0L, c.node.earmarked(g1), "nothing stays earmarked, though g1 was funded after") },
        )
    }

    @Test
    fun aTimeoutOfZeroTriesOnceAndDoesNotWait() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val c = onePeer()
        val empty = async { c.node.awaitReserve(g1, 10L, timeout = kotlin.time.Duration.ZERO) }
        runCurrent()
        val emptyQueued = c.node.waitersForTest
        c.fundG1(50L)
        val funded = async { c.node.awaitReserve(g1, 10L, timeout = kotlin.time.Duration.ZERO) }
        runCurrent()
        assertAll(
            { assertEquals(0, emptyQueued, "a zero timeout never queues") },
            { assertEquals(TimedReserveOutcome.TimedOut, empty.getCompleted()) },
            { assertIs<ReserveOutcome.Reserved>(funded.getCompleted()) },
            { assertEquals(10L, c.node.earmarked(g1)) },
        )
    }

    /**
     * The timeout and the wake land at one instant, the timer queued first: the waiter is marked
     * timed out and woken before it runs. Its try still comes first, so it reserves, and holds what
     * it reserved; it never takes an earmark and then reports a timeout.
     */
    @Test
    fun aTimeoutThatLandsWithTheWakeHandsTheReservationToTheCaller() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val c = onePeer()
        c.fundG1(50L)
        val hold = assertIs<ReserveOutcome.Reserved>(c.node.reserve(g1, 50L)).id
        val waiter = async { c.node.awaitReserve(g1, 10L, timeout = 100.milliseconds) }
        runCurrent()
        advanceTimeBy(100L)
        val pendingAtTheTimeout = !waiter.isCompleted
        c.node.cancel(hold)
        runCurrent()
        assertAll(
            { assertTrue(pendingAtTheTimeout, "the rig: the timer had not fired yet") },
            { assertIs<ReserveOutcome.Reserved>(waiter.getCompleted(), "the caller got the reservation") },
            { assertEquals(10L, c.node.earmarked(g1), "and holds exactly it") },
            { assertEquals(0, c.node.waitersForTest) },
        )
    }

    // ── the untimed form inside withTimeoutOrNull: sampleAwaitReserveWithin ──────
    //
    // The sample's own hand-back covers a timeout that fires after `awaitReserve` returned and before
    // the block did. A single-threaded dispatcher cannot open that window, since nothing suspends
    // between the two; `AwaitReserveTimeoutStressTest` opens it on real threads. These arms pin the
    // windows one thread can reach.

    @Test
    fun aDeadlineMetKeepsTheReservation() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val c = onePeer()
        val waiter = async { c.node.sampleAwaitReserveWithin(g1, patience = 1_000.milliseconds) }
        runCurrent()
        c.fundG1(50L)
        assertAll(
            { assertNotNull(waiter.getCompleted(), "the delegation came in time") },
            { assertEquals(10L, c.node.earmarked(g1), "the caller holds its earmark") },
        )
    }

    @Test
    fun aDeadlinePassedWhileQueuedLeavesNothingEarmarked() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val c = onePeer()
        val waiter = async { c.node.sampleAwaitReserveWithin(g1, patience = 100.milliseconds) }
        runCurrent()
        assertEquals(1, c.node.waitersForTest, "the rig: g1 holds nothing, so the waiter queues")
        c.pump()
        c.fundG1(50L)
        assertAll(
            { assertNull(waiter.getCompleted(), "the deadline passed") },
            { assertEquals(0, c.node.waitersForTest, "the waiter left its queue") },
            { assertEquals(0L, c.node.earmarked(g1), "nothing stays earmarked, though g1 was funded after") },
        )
    }

    /** The wake and the deadline land at one instant, the deadline queued first, so the wait is cancelled before it tries. */
    @Test
    fun aDeadlineThatLandsWithTheWakeLeavesNothingEarmarked() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val c = onePeer()
        c.fundG1(50L)
        val hold = assertIs<ReserveOutcome.Reserved>(c.node.reserve(g1, 50L)).id
        val waiter = async { c.node.sampleAwaitReserveWithin(g1, patience = 100.milliseconds) }
        runCurrent()
        advanceTimeBy(100L)
        val pendingAtTheDeadline = !waiter.isCompleted
        c.node.cancel(hold)
        runCurrent()
        assertAll(
            { assertTrue(pendingAtTheDeadline, "the rig: the deadline had not fired yet") },
            { assertNull(waiter.getCompleted(), "the deadline won") },
            { assertEquals(0L, c.node.earmarked(g1), "nothing stays earmarked") },
            { assertEquals(0, c.node.waitersForTest) },
        )
    }

    // ── answers instead of waiting ───────────────────────────────────────────────

    @Test
    fun aGroupThatCannotBeReservedAgainstAnswersAtOnce() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val c = onePeer()
        val parent = async { c.node.awaitReserve(root, 10L) }
        val unknown = async { c.node.awaitReserve(GroupId("nowhere"), 10L) }
        // Prepared, never activated: its only inbound edge is not live.
        val prepared = AttachmentRecord(AttachmentId("e4"), root, GroupId("g4"), Weight.ONE)
        assertTrue(c.node.prepare(prepared), "the rig: g4's edge is prepared")
        val inactive = async { c.node.awaitReserve(prepared.child, 10L) }
        runCurrent()
        assertAll(
            { assertEquals(AwaitReserveOutcome.Unreservable(root, AwaitReserveOutcome.Reason.HasActiveChildren), parent.getCompleted()) },
            { assertEquals(AwaitReserveOutcome.Unreservable(GroupId("nowhere"), AwaitReserveOutcome.Reason.NoInboundEdge), unknown.getCompleted()) },
            { assertEquals(AwaitReserveOutcome.Unreservable(prepared.child, AwaitReserveOutcome.Reason.NoLiveLineage), inactive.getCompleted()) },
            { assertEquals(0, c.node.waitersForTest) },
        )
    }

    @Test
    fun theRootOfATreeWithNoChildrenAnswersAtOnce() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val c = staticCluster(root, peers = 1, mint = mapOf(0 to 100L), topology = emptyList())
        c.pump()
        val waiter = async { c.peers[0].node.awaitReserve(root, 10L) }
        runCurrent()
        assertEquals(AwaitReserveOutcome.Unreservable(root, AwaitReserveOutcome.Reason.NoInboundEdge), waiter.getCompleted())
    }

    @Test
    fun aQueuedWaiterIsAnsweredWhenItsLeafGainsAnActiveChild() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val c = onePeer()
        val waiter = async { c.node.awaitReserve(g1, 10L) }
        runCurrent()
        assertEquals(1, c.node.waitersForTest, "the rig: the waiter queues at g1, a leaf")
        val under = AttachmentRecord(AttachmentId("e3"), g1, GroupId("g3"), Weight.ONE)
        val reshaped = c.node.prepare(under) && c.node.activate(under.id)
        c.pump()
        assertAll(
            { assertTrue(reshaped, "the rig: g1 gained an active child") },
            { assertEquals(AwaitReserveOutcome.Unreservable(g1, AwaitReserveOutcome.Reason.HasActiveChildren), waiter.getCompleted()) },
            { assertEquals(0, c.node.waitersForTest) },
        )
    }

    @Test
    fun aClosedNodeAnswersItsWaitersAndEveryLaterCall() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val nodeScope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        val c = onePeer(nodeScope)
        val queued = async { c.node.awaitReserve(g1, 10L) }
        runCurrent()
        assertEquals(1, c.node.waitersForTest, "the rig: the waiter queues")
        nodeScope.cancel()
        runCurrent()
        val later = async { c.node.awaitReserve(g1, 10L) }
        runCurrent()
        assertAll(
            { assertEquals(AwaitReserveOutcome.NodeClosed, queued.getCompleted()) },
            { assertEquals(AwaitReserveOutcome.NodeClosed, later.getCompleted()) },
            { assertEquals(0, c.node.waitersForTest) },
        )
    }

    // ── a waiter's own timer, and a zero timeout behind a queue ──────────────────

    /**
     * Only the head tries. The waiter behind it is woken by its own timer, with 5 free that would
     * cover it: it times out and takes nothing, rather than reserving past the head.
     */
    @Test
    fun aWaiterBehindTheHeadWokenByItsTimerTakesNothing() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val c = onePeer()
        c.fundG1(50L)
        assertIs<ReserveOutcome.Reserved>(c.node.reserve(g1, 45L))
        val head = async { c.node.awaitReserve(g1, 40L) }
        runCurrent()
        val behind = async { c.node.awaitReserve(g1, 5L, timeout = 100.milliseconds) }
        runCurrent()
        assertEquals(2, c.node.waitersForTest, "the rig: both queued, with 5 free")
        advanceTimeBy(150L)
        runCurrent()
        assertAll(
            { assertEquals(TimedReserveOutcome.TimedOut, behind.getCompleted(), "the 5 behind the head timed out") },
            { assertEquals(45L, c.node.earmarked(g1), "and took nothing") },
            { assertFalse(head.isCompleted, "the head still waits") },
        )
        head.cancel()
    }

    /** A zero timeout behind a waiter answers at once without trying, since trying would jump the queue. */
    @Test
    fun aTimeoutOfZeroBehindAWaiterAnswersTimedOutUntried() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val c = onePeer()
        c.fundG1(50L)
        assertIs<ReserveOutcome.Reserved>(c.node.reserve(g1, 45L))
        val head = async { c.node.awaitReserve(g1, 40L) }
        runCurrent()
        val zero = async { c.node.awaitReserve(g1, 5L, timeout = Duration.ZERO) }
        runCurrent()
        assertAll(
            { assertEquals(TimedReserveOutcome.TimedOut, zero.getCompleted(), "5 is free, but the head is first") },
            { assertEquals(45L, c.node.earmarked(g1)) },
            { assertEquals(1, c.node.waitersForTest, "the zero timeout never queued") },
        )
        head.cancel()
    }

    /**
     * A timed call's timer is a coroutine on the node's scope, and it ends with the call: a call served
     * long before its timeout leaves no timer behind. Counted as the node scope's children, which are
     * otherwise steady once the node has started.
     */
    @Test
    fun aTimedCallLeavesNoTimerBehindOnceItIsServed() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val nodeJob = Job(backgroundScope.coroutineContext[Job])
        val c = onePeer(CoroutineScope(backgroundScope.coroutineContext + nodeJob))
        c.pump()
        val before = nodeJob.children.count()
        val waiter = async { c.node.awaitReserve(g1, 10L, timeout = 10.minutes) }
        runCurrent()
        val whileWaiting = nodeJob.children.count()
        c.fundG1(50L)
        val after = nodeJob.children.count()
        assertAll(
            { assertEquals(before + 1, whileWaiting, "the rig: the waiting call's timer is one child of the node's scope") },
            { assertIs<ReserveOutcome.Reserved>(waiter.getCompleted(), "the rig: served long before its timeout") },
            { assertEquals(before, after, "the timer ended with the call") },
        )
        nodeJob.cancel()
    }

    // ── wakes that must not be lost ──────────────────────────────────────────────

    /** A complete whose buffered-charge retry throws after the earmark was released still wakes the head. */
    @Test
    fun aCompleteThatThrowsAfterReleasingItsEarmarkStillWakesTheWaiter() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val c = onePeer()
        c.fundG1(50L)
        val hold = assertIs<ReserveOutcome.Reserved>(c.node.reserve(g1, 50L)).id
        val waiter = async { c.node.awaitReserve(g1, 10L) }
        runCurrent()
        assertEquals(1, c.node.waitersForTest, "the rig: everything at g1 is earmarked")
        var faults = 0
        c.node.beforeFlushForTest = {
            faults++
            error("a buffered charge's retry failed")
        }
        assertFailsWith<IllegalStateException> { c.node.cancel(hold) }
        c.node.beforeFlushForTest = null
        runCurrent()
        assertAll(
            { assertEquals(1, faults, "the rig: the retry threw once, inside the cancel") },
            { assertIs<ReserveOutcome.Reserved>(waiter.getCompleted(), "the released earmark still woke the waiter") },
            { assertEquals(10L, c.node.earmarked(g1)) },
        )
    }

    /**
     * The seam tears and the node's scope lives on. The replicator closes itself when its seam ends,
     * so nothing can move the ledger again: a queued waiter and a later arrival are both answered.
     */
    @Test
    fun aTornSeamAnswersItsWaitersAndEveryLaterCall() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val c = onePeer()
        val queued = async { c.node.awaitReserve(g1, 10L) }
        runCurrent()
        assertEquals(1, c.node.waitersForTest, "the rig: the waiter queues")
        c.peers[0].gate.close(CloseReason.Normal)
        c.pump()
        // The rig: the replicator closed, so no write lands.
        assertFailsWith<IllegalStateException> { c.node.schedule(root) }
        val later = async { c.node.awaitReserve(g1, 10L) }
        runCurrent()
        assertAll(
            { assertEquals(AwaitReserveOutcome.NodeClosed, queued.getCompleted()) },
            { assertEquals(AwaitReserveOutcome.NodeClosed, later.getCompleted()) },
            { assertEquals(0, c.node.waitersForTest) },
        )
    }

    // ── a write's inline resume holds no lock ─────────────────────────────────────

    /**
     * Under `UnconfinedTestDispatcher` a waiter's `yield` stays on the writer's stack, so its try runs
     * inside the call whose ledger write woke it. The write publishes only once it has let go of the
     * node's lock and the replicator's (#4128), so the try finds neither held, and answers as it would
     * off that stack. Before #4128 the publication ran under both locks, and the try threw rather than
     * reserve there. Two writers, because every one reaches the ledger through the same handle: a
     * [HeddleNode.schedule] that delegates, and an [HeddleNode.activate] that gives the leaf a child.
     */
    @Test
    fun aWaiterResumedInsideAScheduleReservesWithNoLockHeld() = runTest(UnconfinedTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val c = onePeer()
        val seen = resumedInside(c) {
            c.node.advertise(e1, Demand(targetOutstanding = 50L, maximumUsefulGrant = 50L))
            assertIs<ScheduleOutcome.Delegated>(c.node.schedule(root), "the outer write finished")
        }
        seen.assertAnsweredInsideTheWriteWithNoLockHeld(c, earmarked = 10L) { assertIs<ReserveOutcome.Reserved>(it) }
    }

    @Test
    fun aWaiterResumedInsideAnActivateAnswersWithNoLockHeld() = runTest(UnconfinedTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val c = onePeer()
        val under = AttachmentRecord(AttachmentId("e3"), g1, GroupId("g3"), Weight.ONE)
        val seen = resumedInside(c) {
            assertTrue(c.node.prepare(under) && c.node.activate(under.id), "the outer write finished")
        }
        seen.assertAnsweredInsideTheWriteWithNoLockHeld(c, earmarked = 0L) {
            assertEquals(AwaitReserveOutcome.Unreservable(g1, AwaitReserveOutcome.Reason.HasActiveChildren), it)
        }
    }

    /** A complete that charges writes the ledger too, inside its own lock, and wakes the waiter after it. */
    @Test
    fun aWaiterResumedInsideAChargingCompleteReservesWithNoLockHeld() = runTest(UnconfinedTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val c = onePeer()
        c.fundG1(50L)
        val hold = assertIs<ReserveOutcome.Reserved>(c.node.reserve(g1, 50L)).id
        val seen = resumedInside(c) { c.node.complete(hold, actualCost = 30L) }
        seen.assertAnsweredInsideTheWriteWithNoLockHeld(c, earmarked = 10L) { assertIs<ReserveOutcome.Reserved>(it) }
    }

    /**
     * A fresh call, not a woken waiter (#4080). A collector of the node's [HeddleNode.ledger] on
     * `UnconfinedTestDispatcher` runs on the stack of the write that moved the ledger, so an
     * [HeddleNode.awaitReserve] it makes there arrives inside that call, with nobody queued at g1 and
     * g1's holdings already raised. The write has let go of both locks by then (#4128), so the call
     * reserves with neither held.
     */
    @Test
    fun aFreshCallFromALedgerCollectorInsideAScheduleReservesWithNoLockHeld() = runTest(UnconfinedTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val c = onePeer()
        var writeReturned = false
        val calls = mutableListOf<String>()
        backgroundScope.launch {
            c.node.ledger.collect { s ->
                if (calls.isNotEmpty() || s.holdings(g1, c.node.self) < 10L) return@collect
                val inside = "writeReturned=$writeReturned ${c.node.locksHeldForTest}"
                calls += "$inside answered ${c.node.awaitReserve(g1, 10L)::class.simpleName}"
            }
        }
        c.node.advertise(e1, Demand(targetOutstanding = 50L, maximumUsefulGrant = 50L))
        assertIs<ScheduleOutcome.Delegated>(c.node.schedule(root), "the outer write finished")
        writeReturned = true
        assertAll(
            { assertEquals(50L, c.heldAtG1(), "the rig: the schedule delegated 50 to g1") },
            {
                assertEquals(
                    listOf("writeReturned=false node=false replicator=false answered Reserved"),
                    calls,
                    "the call arrived inside the write's call, with no lock held, and reserved",
                )
            },
            { assertEquals(10L, c.node.earmarked(g1), "it earmarked its 10") },
            { assertEquals(0, c.node.waitersForTest, "and nothing queued") },
        )
    }

    /**
     * A collector of [HeddleNode.ledger] that a schedule of several grants resumes sees all of them at
     * once, never the first of five (#4128): the node publishes once its own lock lets go, not per
     * grant. A collector that acts on what it sees, a waiter's wake among them, so acts on the
     * ledger the call left.
     */
    @Test
    fun aLedgerCollectorSeesAllOfAScheduleGrantsAtOnce() = runTest(UnconfinedTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val c = onePeer()
        val seen = mutableListOf<Long>()
        backgroundScope.launch { c.node.ledger.collect { seen += it.holdings(g1, c.node.self) } }
        c.node.advertise(e1, Demand(targetOutstanding = 50L, maximumUsefulGrant = 50L))
        val outcome = c.node.schedule(root)
        assertAll(
            { assertEquals(ScheduleOutcome.Delegated(5), outcome, "the rig: one call made five grants of the quantum") },
            { assertEquals(listOf(0L, 50L), seen, "the collector saw g1 before the call and with all five grants, nothing between") },
        )
    }

    private class Resumed(val outcome: AwaitReserveOutcome?, val heldAtTheAnswer: String?, val writeReturned: Boolean?) {
        fun assertAnsweredInsideTheWriteWithNoLockHeld(c: StaticCluster, earmarked: Long, answer: (AwaitReserveOutcome?) -> Unit) = assertAll(
            { assertEquals(false, writeReturned, "the rig: the waiter was answered inside the write's call") },
            { assertEquals("node=false replicator=false", heldAtTheAnswer, "no lock was held when it was answered") },
            { answer(outcome) },
            { assertEquals(earmarked, c.peers[0].node.earmarked(GroupId("g1"))) },
            { assertEquals(0, c.peers[0].node.waitersForTest, "and left its queue") },
        )
    }

    /** Queue one waiter at g1 on the unconfined dispatcher, run [write], and report how the waiter was answered. */
    private fun TestScope.resumedInside(c: StaticCluster, write: () -> Unit): Resumed {
        var writeReturned = false
        var answered: Resumed? = null
        backgroundScope.launch {
            val outcome = c.node.awaitReserve(g1, 10L)
            answered = Resumed(outcome, c.node.locksHeldForTest, writeReturned)
        }
        assertEquals(1, c.node.waitersForTest, "the rig: the waiter queues")
        write()
        writeReturned = true
        return answered ?: Resumed(null, null, null)
    }

    // ── the sample's hand-back window, opened on one thread ──────────────────────
    //
    // A hook between the wait's reservation and its return opens the window `sampleAwaitReserveWithin`
    // exists for: the wait holds a reservation its caller has not yet got. A cancel, or the deadline,
    // lands there, and the sample hands the reservation back.

    @Test
    fun aCancelAfterTheWaitReservedIsHandedBackBySampleAwaitReserveWithin() = handBackWindow(byTimeout = false)

    @Test
    fun aDeadlineAfterTheWaitReservedIsHandedBackBySampleAwaitReserveWithin() = handBackWindow(byTimeout = true)

    private fun handBackWindow(byTimeout: Boolean) = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val c = onePeer()
        c.fundG1(50L)
        val hold = assertIs<ReserveOutcome.Reserved>(c.node.reserve(g1, 50L)).id
        val caller = async { c.node.sampleAwaitReserveWithin(g1, patience = 100.milliseconds) }
        runCurrent()
        assertEquals(1, c.node.waitersForTest, "the rig: the sample waits")
        var fired = 0
        var earmarkedInTheWindow = -1L
        c.node.afterReservedForTest = {
            fired++
            earmarkedInTheWindow = c.node.earmarked(g1)
            // The window: the wait has reserved and not yet returned into the sample's block.
            if (byTimeout) testScheduler.advanceTimeBy(100L) else caller.cancel()
        }
        if (byTimeout) advanceTimeBy(99L)
        c.node.cancel(hold)
        runCurrent()
        c.node.afterReservedForTest = null
        advanceTimeBy(200L)
        runCurrent()
        assertAll(
            { assertEquals(1, fired, "the rig: the window opened once") },
            { assertEquals(10L, earmarkedInTheWindow, "the rig: the wait held its reservation in the window") },
            {
                if (byTimeout) {
                    assertEquals(null, caller.getCompleted(), "the rig: the deadline won")
                } else {
                    assertTrue(caller.isCancelled, "the rig: the cancel won")
                }
            },
            { assertEquals(0L, c.node.earmarked(g1), "the sample handed the reservation back") },
        )
    }
}
