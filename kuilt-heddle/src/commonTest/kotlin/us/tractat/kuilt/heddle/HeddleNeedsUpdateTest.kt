package us.tractat.kuilt.heddle

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.liveness.HeartbeatConfig
import us.tractat.kuilt.quilter.MonotonicMillis
import us.tractat.kuilt.quilter.QuilterConfig
import us.tractat.kuilt.raft.LeadershipLostException
import us.tractat.kuilt.raft.LogEntry
import us.tractat.kuilt.raft.LogNeedsUpdateException
import us.tractat.kuilt.raft.NodeId
import us.tractat.kuilt.raft.RaftNode
import us.tractat.kuilt.raft.RaftRole
import us.tractat.kuilt.raft.test.FakeRaftNode
import us.tractat.kuilt.raft.test.MultiNodeRaftSim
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
 * A node whose Raft is too old for its log ([RaftNode.needsUpdate]) gets nothing more from it. So it stops writing, and answers whoever waits for
 * an act, as at a control entry that it cannot read (`HeddleControlLogFailClosedTest`). Unlike there, Raft can drop the entry, and then the gate is
 * again what the log says.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class HeddleNeedsUpdateTest {

    @Test
    fun theGateClosesAndSaysThatAnUpdateIsNeeded() = heddleTest {
        val raft = FakeRaftNode(initialRole = RaftRole.Leader)
        val governed = writable(raft)
        val proposalsBefore = raft.proposals.size

        raft.setNeedsUpdate(true)
        runCurrent()
        val enroll = governed.enroll(SELF)

        assertAll(
            { assertFalse(governed.isWritable) },
            { assertEquals(CLOSED, governed.reserve(ROOT, 1L)) },
            { assertEquals(CLOSED, governed.schedule(ROOT)) },
            { assertRefusedBeforeTheLog(enroll) },
            { assertEquals(proposalsBefore, raft.proposals.size, "nothing was proposed") },
        )
    }

    /** Raft answers the call with its entry, which lies behind the one that it cannot read, so the log never gives it to this peer. */
    @Test
    fun aDepartThatCommitsBehindTheEntryIsAnswered() = heddleTest {
        val raft = FakeRaftNode(initialRole = RaftRole.Leader)
        val governed = writable(raft)
        val answer = CompletableDeferred<Unit>()
        raft.proposeBehavior = { command ->
            answer.await()
            LogEntry(index = 99, term = 1, command = command)
        }
        val departing = async { governed.depart() }
        runCurrent()

        raft.setNeedsUpdate(true)
        runCurrent()
        answer.complete(Unit)
        runCurrent()

        assertAll(
            { assertEquals(ControlOutcome.Indeterminate(GateClosed.Reason.NeedsUpdate), departing.answer()) },
            { assertEquals(CLOSED, governed.reserve(ROOT, 1L), "the others may have seen it depart") },
        )
    }

    /** Raft can say so to a call before this plane has heard it. */
    @Test
    fun aCallThatRaftRefusesIsAnsweredThatNothingWasWritten() = heddleTest {
        val raft = FakeRaftNode(initialRole = RaftRole.Leader)
        val governed = writable(raft)
        raft.proposeBehavior = { throw LogNeedsUpdateException() }

        assertRefusedBeforeTheLog(governed.mint(SELF, 1L))
    }

    /** The first try was with a leader that stepped down, and can still commit. */
    @Test
    fun aCallThatRaftRefusesAtTheSecondTryMayHaveBeenWritten() = heddleTest {
        val raft = FakeRaftNode(initialRole = RaftRole.Leader)
        val governed = writable(raft)
        var tries = 0
        raft.proposeBehavior = { throw if (++tries == 1) LeadershipLostException() else LogNeedsUpdateException() }

        assertEquals<ControlOutcome>(ControlOutcome.Indeterminate(GateClosed.Reason.NeedsUpdate), governed.mint(SELF, 1L))
    }

    /**
     * Raft can read its log again and, before this plane has heard it, cannot once more. The plane never hears of that, so it would never release
     * a call that it let through in between.
     */
    @Test
    fun aCallIsRefusedUntilThisPlaneHasHeardThatTheEntryIsGone() = heddleTest {
        val raft = FakeRaftNode(initialRole = RaftRole.Leader)
        val governed = writable(raft)
        raft.setNeedsUpdate(true)
        runCurrent()
        raft.proposeBehavior = { command ->
            raft.setNeedsUpdate(true)
            LogEntry(index = 99, term = 1, command = command)
        }

        raft.setNeedsUpdate(false)
        val minting = async(start = CoroutineStart.UNDISPATCHED) { governed.mint(SELF, 1L) }
        runCurrent()

        assertRefusedBeforeTheLog(assertIs<ControlOutcome>(minting.answer(), "it hangs"))
    }

    @Test
    fun everyoneWhoWaitsToReserveIsAnswered() = heddleTest {
        val raft = FakeRaftNode(initialRole = RaftRole.Leader)
        val enrolled = writable(raft)
        assertIs<ControlOutcome.Applied>(enrolled.prepare(LANE))
        assertIs<ControlOutcome.Applied>(enrolled.activate(LANE.id))
        val waiting = async(start = CoroutineStart.UNDISPATCHED) { enrolled.awaitReserve(LANE.child, 1L) }
        runCurrent()
        assertEquals(1, enrolled.waitersForTest, "rig: it waits at an empty leaf")

        raft.setNeedsUpdate(true)
        runCurrent()

        assertEquals<Any?>(CLOSED, waiting.answer())
    }

    /** It waits for this run's enroll, which can no longer come. */
    @Test
    fun soIsOneWhoWaitsForTheEnroll() = heddleTest {
        val raft = FakeRaftNode(initialRole = RaftRole.Leader)
        val governed = boot(raft)
        val waiting = async(start = CoroutineStart.UNDISPATCHED) { governed.awaitReserve(ROOT, 1L) }
        runCurrent()
        assertEquals(1, governed.waitersForTest, "rig: it waits for the enroll")

        raft.setNeedsUpdate(true)
        runCurrent()

        assertEquals<Any?>(CLOSED, waiting.answer())
    }

    /** The entry was never committed, and another leader dropped it. This peer has missed nothing. */
    @Test
    fun theGateOpensAgainWhenTheEntryIsDropped() = heddleTest {
        val raft = FakeRaftNode(initialRole = RaftRole.Leader)
        val governed = writable(raft)
        raft.setNeedsUpdate(true)
        runCurrent()
        assertFalse(governed.isWritable, "rig: closed")

        raft.setNeedsUpdate(false)
        runCurrent()

        assertTrue(governed.isWritable)
        assertEquals<ReserveOutcome>(ReserveOutcome.NoHoldings, governed.reserve(ROOT, 1L), "the ledger answers, not the gate")
        assertIs<ControlOutcome.Applied>(governed.mint(SELF, 1L))
    }

    /** It opens to what the log says, and a peer that has yet to enroll, or has departed, may not write. */
    @Test
    fun itOpensAgainOnlyForAPeerThatMayWrite() = heddleTest {
        val neverEnrolled = FakeRaftNode(initialRole = RaftRole.Leader)
        val newcomer = boot(neverEnrolled)
        val departed = FakeRaftNode(initialRole = RaftRole.Leader)
        val leaver = writable(departed)
        assertIs<ControlOutcome.Applied>(leaver.depart())

        for (raft in listOf(neverEnrolled, departed)) raft.setNeedsUpdate(true)
        runCurrent()
        assertEquals(listOf<ReserveOutcome>(CLOSED, CLOSED), listOf(newcomer, leaver).map { it.reserve(ROOT, 1L) }, "rig: closed")
        for (raft in listOf(neverEnrolled, departed)) raft.setNeedsUpdate(false)
        runCurrent()

        assertAll(
            { assertEquals<ReserveOutcome>(GateClosed(SELF, GateClosed.Reason.AwaitingEnrollment), newcomer.reserve(ROOT, 1L)) },
            { assertEquals<ReserveOutcome>(GateClosed(SELF, GateClosed.Reason.Departed), leaver.reserve(ROOT, 1L)) },
        )
    }

    /** Raft still commits what lies before the entry. Here that is this peer's own depart, whose caller was told that nobody knows. */
    @Test
    fun whatCommitsBeforeTheEntryStillCounts() = heddleTest {
        val raft = FakeRaftNode(initialRole = RaftRole.Leader)
        val governed = writable(raft)
        val commit = CompletableDeferred<Unit>()
        raft.proposeBehavior = { command ->
            commit.await()
            raft.pushCommitted(command)
        }
        val departing = async { governed.depart() }
        runCurrent()
        raft.setNeedsUpdate(true)
        runCurrent()
        commit.complete(Unit)
        runCurrent()
        raft.setNeedsUpdate(false)
        runCurrent()

        assertAll(
            { assertIs<ControlOutcome.Indeterminate>(departing.answer()) },
            { assertEquals(emptySet(), governed.enrolledReplicas(), "the depart applied") },
            { assertEquals<ReserveOutcome>(GateClosed(SELF, GateClosed.Reason.Departed), governed.reserve(ROOT, 1L)) },
        )
    }

    /** Nothing brings a peer past a control entry that it cannot read, so that reason stays. */
    @Test
    fun aControlEntryThatItCannotReadKeepsTheGateClosed() = heddleTest {
        val raft = FakeRaftNode(initialRole = RaftRole.Leader)
        val governed = writable(raft)
        val entry = raft.pushCommitted(ControlLogVectors.taggedAtVersion(99))
        runCurrent()
        val halted = GateClosed(SELF, GateClosed.Reason.UnreadableControlEntry(entry.index, 99))

        raft.setNeedsUpdate(true)
        runCurrent()
        val tooOld = governed.reserve(ROOT, 1L)
        raft.setNeedsUpdate(false)
        runCurrent()

        assertAll(
            { assertEquals<ReserveOutcome>(halted, tooOld) },
            { assertEquals<ReserveOutcome>(halted, governed.reserve(ROOT, 1L)) },
        )
    }

    /**
     * On the real engine: a leader dies with an entry that only it has, and that its next run cannot read. While it is alone it is closed from the
     * start. The others then replace the entry, and it gets all that they agreed on meanwhile.
     */
    @Test
    fun aPeerThatComesBackWithSuchAnEntryIsClosedUntilTheOthersReplaceIt() = heddleTest {
        val ids = listOf(NodeId("a"), NodeId("b"), NodeId("c"))
        val sim = MultiNodeRaftSim(nodeIds = ids, scope = this, nodeScope = backgroundScope)
        val old = sim.awaitLeader()
        val oldId = sim.nodes.entries.first { it.value === old }.key
        val oldSelf = ReplicaId(oldId.value)
        assertIs<ControlOutcome.Applied>(boot(old, oldSelf).enroll(oldSelf))
        sim.crash(oldId)
        val disk = sim.storages.getValue(oldId)
        val last = disk.entries(1L).last()
        disk.appendEntries(listOf(LogEntry(last.index + 1, last.term, byteArrayOf(9), needs = Int.MAX_VALUE)))

        val new = sim.awaitLeader()
        val newId = sim.nodes.entries.first { it.value === new }.key
        val other = boot(new, ReplicaId(newId.value))
        assertIs<ControlOutcome.Applied>(other.mint(oldSelf, SUPPLY))

        sim.partitionOff(oldId)
        sim.restart(oldId)
        val back = boot(sim.nodes.getValue(oldId), oldSelf)
        sim.awaitTrue("closed: ${back.reserve(ROOT, 1L)}") { back.reserve(ROOT, 1L) == GateClosed(oldSelf, GateClosed.Reason.NeedsUpdate) }
        assertRefusedBeforeTheLog(back.enroll(oldSelf))

        sim.heal()
        sim.awaitTrue("the others replaced the entry") { !sim.nodes.getValue(oldId).needsUpdate.value }
        sim.awaitTrue("it has what they agreed on") { back.ledger.value.mintedTotal() == SUPPLY }
        assertEquals<ReserveOutcome>(GateClosed(oldSelf, GateClosed.Reason.AwaitingEnrollment), back.reserve(ROOT, 1L))
        assertIs<ControlOutcome.Applied>(back.enroll(oldSelf))
        assertTrue(back.isWritable)
    }

    private fun assertRefusedBeforeTheLog(outcome: ControlOutcome) {
        assertIs<ControlConflict.Refused>(assertIs<ControlOutcome.Conflict>(outcome).conflict)
        assertEquals(ControlOutcome.NOT_COMMITTED, outcome.index)
    }

    /** What it answered, or `null` while it still waits, so that a call that hangs is red as a value. */
    private fun <T> Deferred<T>.answer(): T? = if (isCompleted) getCompleted() else null

    private fun heddleTest(body: suspend TestScope.() -> Unit) = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP, testBody = body)

    private suspend fun TestScope.writable(raft: RaftNode): GovernedHeddleNode {
        val governed = boot(raft)
        assertIs<ControlOutcome.Applied>(governed.enroll(SELF))
        assertIs<ControlOutcome.Applied>(governed.mint(SELF, SUPPLY))
        assertTrue(governed.isWritable, "rig: open")
        return governed
    }

    private suspend fun TestScope.boot(raft: RaftNode, self: ReplicaId = SELF): GovernedHeddleNode {
        val seam = InMemoryLoom().host(Pattern("heddle-needs-update"))
        val scope: CoroutineScope = backgroundScope
        return scope.heddleGoverned(
            seam = seam, self = self, raft = raft, root = ROOT,
            clock = { Instant.fromEpochMilliseconds(testScheduler.currentTime) },
            replicationClock = MonotonicMillis { testScheduler.currentTime },
            config = HeddleConfig(
                policy = PolicyConfig(quantum = 10L),
                maxHoldingsPerPeer = 100_000L,
                demandTtl = 30.seconds,
                quilter = QuilterConfig(antiEntropyInterval = 100.milliseconds, fullStateRetryLimit = 0, expectVirtualTime = true),
                heartbeat = HeartbeatConfig(),
                random = Random(29),
            ),
            incarnation = "needs-update", epoch = 0L,
        )
    }

    private companion object {
        val ROOT = GroupId("root")
        val LANE: AttachmentRecord = draft("root") { lane("leaf") }.lower().single()
        val SELF = ReplicaId("self")
        const val SUPPLY = 5L
        val CLOSED = GateClosed(SELF, GateClosed.Reason.NeedsUpdate)
    }
}
