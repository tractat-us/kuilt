package us.tractat.kuilt.heddle

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * [HeddleNode.withReservation] (#3559): the node holds the reservation for the block's whole life
 * and settles it once the block ends, however it ends, so no scope boundary around the call can drop
 * one. One the block left open is charged its whole maximum; one the block settled, at any cost or by
 * a cancel, is not settled again; and a call that reserved nothing never runs its block.
 *
 * Bounded `pump`s only, never `advanceUntilIdle`: the replicator and liveness timers re-arm forever.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class HeddleNodeWithReservationTest {

    private val root = GroupId("root")
    private val g1 = GroupId("g1")
    private val g2 = GroupId("g2")
    private val e1 = AttachmentId("e1")
    private val e2 = AttachmentId("e2")

    private suspend fun TestScope.onePeer(nodeScope: CoroutineScope = backgroundScope): StaticCluster =
        staticCluster(
            root,
            peers = 1,
            mint = mapOf(0 to 100L),
            topology = listOf(AttachmentRecord(e1, root, g1, Weight.ONE), AttachmentRecord(e2, root, g2, Weight.ONE)),
            nodeScope = nodeScope,
        ).also { it.pump() }

    private val StaticCluster.node: HeddleNode get() = peers[0].node

    private fun StaticCluster.fundG1(outstanding: Long) {
        node.advertise(e1, Demand(targetOutstanding = outstanding, maximumUsefulGrant = outstanding))
        node.schedule(root)
        pump()
    }

    private fun StaticCluster.spentAtE1(): Long = node.ledger.value.edge(e1)?.spent ?: 0L

    /**
     * The window a caller's own `try`/`finally` cannot close: the wait reserves, and the caller is
     * cancelled while the reservation is on its way back across a `withContext` hop to another
     * dispatcher. Behind the hop [HeddleNode.awaitReserve] drops the id, which stays earmarked;
     * [HeddleNode.withReservation] behind the same hop settles it, from the `finally` of a cancelled
     * block, at its maximum. Both arms cancel the caller at the same moment: once the waiter has
     * reserved and left its queue.
     */
    @Test
    fun aCancelAcrossADispatcherHopDropsAnAwaitReserveButNeverAWithReservation() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val awaitArm = cancelAcrossAHop { node -> (awaitReserve(node) as? ReserveOutcome.Reserved)?.id }
        val scopedArm = cancelAcrossAHop { node ->
            node.withReservation(g1, maximumCost = 10L, timeout = 5.seconds) { id ->
                yield()
                node.complete(id, actualCost = 3L)
                id
            }
            null
        }
        assertAll(
            { assertTrue(awaitArm.cancelled, "the rig: the awaitReserve caller was cancelled") },
            { assertFalse(awaitArm.callerGotTheId, "the rig: the cancel landed before the caller kept the id") },
            { assertEquals(10L, awaitArm.earmarked, "the control: behind the hop, awaitReserve leaves its reservation earmarked") },
            { assertTrue(scopedArm.cancelled, "the rig: the withReservation caller was cancelled") },
            { assertEquals(0L, scopedArm.earmarked, "withReservation settled the reservation") },
            { assertEquals(10L, scopedArm.spent, "the block was cancelled before it completed, so it was charged its whole maximum") },
        )
    }

    private suspend fun awaitReserve(node: HeddleNode): TimedReserveOutcome = node.awaitReserve(g1, 10L, 5.seconds)

    private class HopArm(val cancelled: Boolean, val callerGotTheId: Boolean, val earmarked: Long, val spent: Long)

    /** One careful caller behind a `withContext` hop, cancelled once its waiter has reserved and left the queue. */
    private suspend fun TestScope.cancelAcrossAHop(call: suspend (HeddleNode) -> ReservationId?): HopArm {
        val nodeScope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        val c = onePeer(nodeScope)
        c.fundG1(50L)
        val hold = assertIs<ReserveOutcome.Reserved>(c.node.reserve(g1, 50L)).id
        var got = false
        val caller = launch {
            var mine: ReservationId? = null
            try {
                // Another dispatcher on the same scheduler, so the hop back is a real dispatch.
                mine = withContext(StandardTestDispatcher(testScheduler)) { call(c.node) }
                got = mine != null
            } finally {
                // A careful caller: hands back whatever it got.
                mine?.let(c.node::cancel)
            }
        }
        runCurrent()
        assertEquals(1, c.node.waitersForTest, "the rig: everything at g1 is earmarked, so the caller waits")
        val killer = launch {
            while (c.node.waitersForTest != 0) yield()
            caller.cancel()
        }
        c.node.cancel(hold)
        runCurrent()
        killer.join()
        caller.join()
        val arm = HopArm(caller.isCancelled, got, c.node.earmarked(g1), c.spentAtE1())
        nodeScope.cancel()
        return arm
    }

    @Test
    fun aBlockThatCompletesItsReservationIsNotSettledAgain() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val c = onePeer()
        c.fundG1(50L)
        val result = async { c.node.sampleWithReservation(g1) }
        runCurrent()
        c.pump()
        assertAll(
            { assertEquals("ran", result.getCompleted()) },
            { assertEquals(7L, c.spentAtE1(), "the block's complete charged once, and the charge at its end changed nothing") },
            { assertEquals(0L, c.node.earmarked(g1)) },
        )
    }

    @Test
    fun aBlockThatReturnsWithoutSettlingIsChargedItsMaximum() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val c = onePeer()
        c.fundG1(50L)
        var earmarkedInside = -1L
        val result = async { c.node.withReservation(g1, maximumCost = 10L) { earmarkedInside = c.node.earmarked(g1); "done" } }
        runCurrent()
        c.pump()
        assertAll(
            { assertEquals(ReservationResult.Ran("done"), result.getCompleted()) },
            { assertEquals(10L, earmarkedInside, "the rig: the block held the reservation") },
            { assertEquals(0L, c.node.earmarked(g1), "it was settled when the block ended") },
            { assertEquals(10L, c.spentAtE1(), "at the whole maximum") },
        )
    }

    @Test
    fun aBlockThatThrowsIsChargedItsMaximumAndTheThrowGoesOn() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val c = onePeer()
        c.fundG1(50L)
        val failure = assertFailsWith<IllegalStateException> {
            c.node.withReservation(g1, maximumCost = 10L) { error("the work failed") }
        }
        c.pump()
        assertAll(
            { assertEquals("the work failed", failure.message) },
            { assertEquals(0L, c.node.earmarked(g1)) },
            { assertEquals(10L, c.spentAtE1(), "work that failed still held the reservation, so it pays for all of it") },
        )
    }

    @Test
    fun aBlockThatCancelledItsReservationIsChargedNothing() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val c = onePeer()
        c.fundG1(50L)
        val result = async { c.node.withReservation(g1, maximumCost = 10L) { id -> c.node.cancel(id); "refunded" } }
        runCurrent()
        c.pump()
        assertAll(
            { assertEquals(ReservationResult.Ran("refunded"), result.getCompleted()) },
            { assertEquals(0L, c.node.earmarked(g1)) },
            { assertEquals(0L, c.spentAtE1(), "the block's cancel settled it, so the charge at its end did nothing") },
        )
    }

    @Test
    fun aWaitThatRunsOutNeverRunsTheBlock() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val c = onePeer()
        var ran = false
        val result = async { c.node.withReservation(g1, maximumCost = 10L, timeout = 100.milliseconds) { ran = true } }
        runCurrent()
        assertEquals(1, c.node.waitersForTest, "the rig: g1 holds nothing, so the call waits")
        advanceTimeBy(150L)
        runCurrent()
        assertAll(
            { assertEquals(TimedReserveOutcome.TimedOut, result.getCompleted()) },
            { assertFalse(ran, "the block never ran") },
            { assertEquals(0, c.node.waitersForTest) },
            { assertEquals(0L, c.node.earmarked(g1)) },
        )
    }

    @Test
    fun theTimedSampleRunsWhenHoldingsComeInTimeAndOtherwiseRunsNothing() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val c = onePeer()
        val late = async { c.node.sampleWithReservationFor(g1, patience = 100.milliseconds) }
        runCurrent()
        advanceTimeBy(150L)
        runCurrent()
        val inTime = async { c.node.sampleWithReservationFor(g1, patience = 1_000.milliseconds) }
        runCurrent()
        c.fundG1(50L)
        assertAll(
            { assertEquals("timed out", late.getCompleted()) },
            { assertEquals("ran", inTime.getCompleted()) },
            { assertEquals(7L, c.spentAtE1(), "only the call served in time charged") },
            { assertEquals(0L, c.node.earmarked(g1)) },
        )
    }

    @Test
    fun aLeafThatCannotBeReservedAgainstOrAClosedNodeNeverRunsTheBlock() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val nodeScope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        val c = onePeer(nodeScope)
        var ran = false
        val atRoot = async { c.node.withReservation(root, maximumCost = 10L) { ran = true } }
        runCurrent()
        nodeScope.cancel()
        runCurrent()
        val closed = async { c.node.withReservation(g1, maximumCost = 10L) { ran = true } }
        runCurrent()
        assertAll(
            { assertEquals(AwaitReserveOutcome.Unreservable(root, AwaitReserveOutcome.Reason.HasActiveChildren), atRoot.getCompleted()) },
            { assertEquals(AwaitReserveOutcome.NodeClosed, closed.getCompleted()) },
            { assertFalse(ran, "no block ran") },
        )
    }
}
