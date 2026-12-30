@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class, kotlinx.serialization.ExperimentalSerializationApi::class)

package us.tractat.kuilt.raft

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToByteArray
import us.tractat.kuilt.raft.internal.ForwardOutcome
import us.tractat.kuilt.raft.internal.LeadsAs
import us.tractat.kuilt.raft.internal.RaftEngine
import us.tractat.kuilt.raft.internal.RaftMessage
import us.tractat.kuilt.raft.internal.raftCbor
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * What a node does that is too old for its own log and wins an election (#4572). It is a *caretaker*: it brings the others up to date, serves nobody, and
 * hands over to a voter that has all of the log and can read it.
 *
 * Nodes named `n…` run a newer kuilt, made up here, which reads what needs 1. Nodes named `o…` run this one, which reads up to 0. Each test writes the
 * logs that the nodes start with. `X` is an entry that needs 1.
 */
class CaretakerTest {
    private val n1 = NodeId("n1")
    private val n2 = NodeId("n2")
    private val n3 = NodeId("n3")
    private val o = NodeId("o")
    private val o2 = NodeId("o2")
    private val o3 = NodeId("o3")
    private val withX = listOf(entry(1, 'a'), entry(2, 'X', needs = 1))

    // ── It hands over ─────────────────────────────────────────────────────────

    /** The leader wrote X, `o` stored it, and the leader is gone. `n2` has not got it, so only `o` can win. */
    @Test
    fun itBringsTheOthersUpToDateAndHandsOver() = raftRunTest {
        val g = group(listOf(n1, n2, o), up = setOf(n2, o), logs = mapOf(o to withX))
        val leader = g.sim.awaitLeader()
        val b = leader.propose(byteArrayOf('b'.code.toByte()))
        g.sim.awaitCommit(b.index, on = setOf(n2))

        assertAll(
            { assertEquals(n2, g.idOf(leader)) },
            { assertEquals("aXb", g.applied(n2)) },
            { assertEquals("a", g.applied(o)) },
            { assertEquals(listOf(o, n2), g.won, "o won first, and handed over once") },
            { assertEquals(listOf(n2), g.askedToStand) },
        )
        g.sim.checkInvariants()
    }

    @Test
    fun soItIsWithASnapshotThatItCannotRead() = raftRunTest {
        val g = group(listOf(n1, n2, o), up = setOf(n2, o))
        g.sim.crash(o)
        g.sim.storages.getValue(o).saveTermAndVotedFor(1, null)
        g.sim.storages.getValue(o).saveSnapshot(SnapshotMeta(5, 1, config = null, needs = 1), "aX".encodeToByteArray())
        g.sim.restart(o)
        val leader = g.sim.awaitLeader()
        g.sim.awaitCommit(leader.propose(byteArrayOf('b'.code.toByte())).index, on = setOf(n2))

        assertEquals(n2, g.idOf(leader))
        assertEquals("aXb", g.applied(n2))
        assertEquals("", g.applied(o))
        g.sim.checkInvariants()
    }

    /** `n2` has a tail that nobody else has, longer than `o`'s log and from an earlier term. */
    @Test
    fun itHandsOverToAVoterThatHadATailOfItsOwn() = raftRunTest {
        val tail = listOf(entry(1, 'a'), entry(2, 'p'), entry(3, 'q'), entry(4, 'r'))
        val g = group(listOf(n1, n2, o), up = setOf(n2, o), logs = mapOf(n2 to tail, o to listOf(entry(1, 'a'), entry(2, 'X', term = 2, needs = 1))))
        val leader = g.sim.awaitLeader()
        g.sim.awaitCommit(leader.propose(byteArrayOf('b'.code.toByte())).index, on = setOf(n2))
        assertEquals("aXb", g.applied(n2))
        g.sim.checkInvariants()
    }

    /** The first hand-over fails. Nothing else has changed, so the same voter gets another. */
    @Test
    fun itTriesAgainWhenTheMessageIsLost() = raftRunTest {
        val g = group(listOf(n1, n2, o), up = setOf(n2, o), logs = mapOf(o to withX))
        g.loseTimeoutNowUntil = 25
        g.awaitCaretaker(o)
        val waits = async { g.sim.nodes.getValue(n2).propose(byteArrayOf('b'.code.toByte())) }
        val leader = g.sim.awaitLeader()
        val b = withTimeout(1.seconds) { waits.await() }
        g.sim.awaitCommit(b.index, on = setOf(n2))
        g.sim.settle()

        assertAll(
            { assertEquals(n2, g.idOf(leader)) },
            { assertTrue(testScheduler.currentTime >= 25, "the rig: the messages were lost") },
            { assertEquals(listOf(o, n2), g.won, "o stays until it succeeds") },
            { assertEquals("aXb", g.applied(n2), "what waited is applied once") },
        )
        g.sim.checkInvariants()
    }

    /** If two stood at once they would split the vote, `o` could win again, and so on. */
    @Test
    fun itAsksOneVoterAtATimeAndEachOnceBeforeAnyAgain() = raftRunTest {
        val g = group(listOf(n1, n2, o, o2), logs = mapOf(o to withX), onlyOWinsFirst = 1)
        g.loseTimeoutNowUntil = Long.MAX_VALUE
        g.awaitCaretaker(o)
        delay(100)

        val turns = g.turns
        assertAll(
            { assertTrue(turns.size >= 4, "$turns") },
            { assertEquals(setOf(n1, n2), turns.map { it.first }.toSet()) },
            { assertTrue(turns.zipWithNext().all { (a, b) -> a.first != b.first }, "in turn: $turns") },
            { assertTrue(turns.zipWithNext().all { (a, b) -> b.second - a.second >= 10 }, "an election timeout apart: $turns") },
            { assertEquals(listOf(o), g.won) },
        )
        g.sim.checkInvariants()
    }

    /**
     * `n1` hears only `o`, so it stands and cannot win, and that ends `o`'s term. `o` wins again. If it asked `n1` each time, this would never end, though
     * `n2` could win at once.
     */
    @Test
    fun itRemembersWhomItAskedWhenItIsElectedAgain() = raftRunTest {
        val ids = listOf(n1, n2, o, o2, o3)
        val g = group(ids, logs = mapOf(o to withX), onlyOWinsFirst = 2)
        g.sim.partition(setOf(n1), setOf(n2, o2, o3))
        g.sim.network.setLinkLatency(o, n2, 1.milliseconds)   // so n1 has all of the log first
        g.losesToo = { it.to == n2 && it.message is RaftMessage.AppendEntries && g.won.size < 2 }
        val leader = g.sim.awaitLeader()

        assertAll(
            { assertEquals(n2, g.idOf(leader)) },
            { assertEquals(n1, g.askedToStand.first(), "the rig: n1 was asked first") },
            { assertEquals(1, g.askedToStand.count { it == n1 }) },
            { assertEquals(listOf(o, o), g.won.take(2), "the rig: o was elected again") },
        )
        g.sim.checkInvariants()
    }

    /** `o2` is no better off, so the group has not moved on. */
    @Test
    fun itRemembersThemUnderAnotherCaretakerToo() = raftRunTest {
        val g = group(listOf(n1, n2, o, o2), logs = mapOf(o to withX), onlyOWinsFirst = 2)
        g.loseTimeoutNowUntil = Long.MAX_VALUE
        g.sim.network.setLinkLatency(o, n2, 1.milliseconds)   // so n1 has all of the log first
        g.sim.awaitTrue("the first hand-over") { g.turns.isNotEmpty() }
        g.sim.deliverAppendEntries(to = o, from = o2, term = g.sim.storages.getValue(o).term() + 1, leadsAs = LeadsAs.Caretaker)
        g.sim.awaitTrue("o wins again") { g.won.size == 2 }
        g.sim.awaitTrue("the next hand-over") { g.turns.size == 2 }

        assertAll(
            { assertEquals(listOf(o, o), g.won) },
            { assertEquals(listOf(n1, n2), g.askedToStand) },
        )
        g.sim.checkInvariants()
    }

    /** `o2` has not got X at first, and does not say then that it is too old. A hand-over to it would only cost time. */
    @Test
    fun itDoesNotHandOverToAVoterThatTurnsOutToBeTooOld() = raftRunTest {
        val g = group(listOf(n1, o, o2), up = setOf(o, o2), logs = mapOf(o to withX, o2 to withX.take(1)))
        val begun = mutableListOf<RaftTraceEvent.LeadershipTransferStarted>()
        backgroundScope.launch { g.sim.nodes.getValue(o).trace.collect { if (it is RaftTraceEvent.LeadershipTransferStarted) begun += it } }
        g.sim.awaitTrue("the group waits") { g.sim.nodes.getValue(o).groupWaitsForUpdate.value }

        assertEquals(listOf(o), g.won)
        assertTrue(g.sim.nodes.getValue(o2).needsUpdate.value, "o2 has got X")
        assertEquals(emptyList(), begun)
    }

    /** `o2` has got the log only as far as X, which comes to it in a later message. What it says until then tells nothing about X. */
    @Test
    fun itDoesNotHandOverToAVoterThatHasNotGotAllOfTheLog() = raftRunTest {
        val g = group(listOf(o, o2, o3), up = setOf(o, o3), logs = mapOf(o to withX, o3 to withX), onlyOWinsFirst = 1)
        val begun = mutableListOf<RaftTraceEvent.LeadershipTransferStarted>()
        backgroundScope.launch { g.sim.nodes.getValue(o).trace.collect { if (it is RaftTraceEvent.LeadershipTransferStarted) begun += it } }
        g.sim.awaitNode(o) { it.groupWaitsForUpdate.value }
        g.sim.deliverAppendEntriesResponse(to = o, from = o2, term = g.sim.storages.getValue(o).term(), success = true, matchIndex = 1)
        g.sim.settle()

        assertFalse(g.sim.nodes.getValue(o).groupWaitsForUpdate.value, "the rig: o has heard it, and it may turn out to read the log")
        assertEquals(emptyList(), begun)
    }

    /** Then the group has moved on. When `o` has to hand over the next time, everybody may be asked again. */
    @Test
    fun itForgetsWhomItAskedOnceAnotherOneHasLed() = raftRunTest {
        val g = group(listOf(n1, n2, o, o2), logs = mapOf(o to withX), onlyOWinsFirst = 1)
        g.sim.network.setLinkLatency(o, n2, 1.milliseconds)   // so n1 has all of the log first
        val first = g.sim.awaitLeader()
        g.sim.awaitTheLogOf(o, first.propose(byteArrayOf('b'.code.toByte())).index)
        val term = g.sim.storages.getValue(o).term()
        listOf(n1, n2).forEach { g.sim.crash(it) }
        val last = g.sim.storages.getValue(o).entries().last()
        g.sim.deliverAppendEntries(
            to = o, from = n1, term = term, prevLogIndex = last.index, prevLogTerm = last.term, entries = listOf(entry(last.index + 1, 'Y', term, needs = 1)),
        )
        g.sim.awaitTheLogOf(o, last.index + 1)
        g.onlyOWinsFirst = 2
        listOf(n1, n2).forEach { g.sim.restart(it) }
        g.sim.awaitLeader()
        assertEquals(listOf(n1, n1), g.askedToStand)
        g.sim.checkInvariants()
    }

    @Test
    fun whatItCopiedStaysIfItCrashesInTheMiddle() = raftRunTest {
        val g = group(listOf(n1, n2, o), logs = mapOf(o to withX), onlyOWinsFirst = 1)
        g.loseTimeoutNowUntil = Long.MAX_VALUE
        g.sim.awaitTrue("it hands over") { g.askedToStand.isNotEmpty() }
        g.sim.crash(o)
        val leader = g.sim.awaitLeader()
        val b = leader.propose(byteArrayOf('b'.code.toByte()))
        g.sim.awaitCommit(b.index, on = setOf(n1, n2))
        assertEquals(listOf("aXb", "aXb"), listOf(g.applied(n1), g.applied(n2)))
        g.sim.checkInvariants()
    }

    /** `n1` is asked first, and `n1`'s answer alone does not commit the change. `n2`'s does, while `n1` is on its way to stand. */
    @Test
    fun itWritesNothingWhileItHandsOver() = raftRunTest {
        val before = ClusterConfig(setOf(n1, n2, o))
        val after = ClusterConfig(setOf(n1, n2, n3, o))
        val joint = LogEntry(3, 1, byteArrayOf(), config = ConfigPayload(old = before, new = after))
        val g = group(listOf(n1, n2, n3, o), logs = mapOf(o to withX + joint), voters = before, onlyOWinsFirst = 1)
        g.sim.network.setLinkLatency(o, n2, 1.milliseconds)
        g.sim.network.setLinkLatency(o, n3, 1.milliseconds)
        g.loseTimeoutNowUntil = 0
        g.loseTheFirstTimeoutNow = true
        g.awaitCaretaker(o)
        g.sim.awaitTrue("the first hand-over") { g.turns.isNotEmpty() }
        val end = g.sim.storages.getValue(o).entries().last().index
        while (testScheduler.currentTime < g.turns.first().second + 9) {
            assertEquals(end, g.sim.storages.getValue(o).entries().last().index, "at ${testScheduler.currentTime}, asked at ${g.turns.first().second}")
            delay(1)
        }
        g.sim.awaitStored("o finishes the change") { g.sim.storages.getValue(o).entries().any { it.config?.old == null && it.config != null } }
        g.sim.awaitLeader()
        g.sim.awaitTrue("the change is made") { listOf(n1, n2, n3).all { g.sim.nodes.getValue(it).membership.value == after } }
        g.sim.checkInvariants()
    }

    /** It wrote nothing during the hand-over. That failed, so it writes it now. */
    @Test
    fun itFinishesAChangeOfVotersOnceTheHandOverHasFailed() = raftRunTest {
        val before = ClusterConfig(setOf(n1, n2, o))
        val after = ClusterConfig(setOf(n1, n2, n3, o))
        val joint = LogEntry(3, 1, byteArrayOf(), config = ConfigPayload(old = before, new = after))
        val g = group(listOf(n1, n2, n3, o), logs = mapOf(o to withX + joint), voters = before, onlyOWinsFirst = 1)
        listOf(n2, n3).forEach { g.sim.network.setLinkLatency(o, it, 1.milliseconds) }
        g.loseTimeoutNowUntil = Long.MAX_VALUE
        g.sim.awaitTrue("the first hand-over") { g.turns.isNotEmpty() }
        assertFalse(g.finished(o), "the rig: it is not finished yet")
        g.sim.awaitStored("o finishes the change") { g.finished(o) }
        assertEquals(listOf(o), g.won)
    }

    /** What it wrote after the first hand-over has still to come to the voter that is next. If the turn began before that, some of its time would be lost. */
    @Test
    fun aTurnBeginsOnlyWhenTheVoterHasTheLastEntry() = raftRunTest {
        val before = ClusterConfig(setOf(n1, n2, o))
        val after = ClusterConfig(setOf(n1, n2, n3, o))
        val joint = LogEntry(3, 1, byteArrayOf(), config = ConfigPayload(old = before, new = after))
        val g = group(listOf(n1, n2, n3, o), logs = mapOf(o to withX + joint), voters = before, onlyOWinsFirst = 1)
        listOf(n1, n2, n3).forEach { g.sim.network.setLinkLatency(o, it, 3.milliseconds) }
        g.loseTimeoutNowUntil = Long.MAX_VALUE
        val begun = mutableListOf<RaftTraceEvent.LeadershipTransferStarted>()
        backgroundScope.launch { g.sim.nodes.getValue(o).trace.collect { if (it is RaftTraceEvent.LeadershipTransferStarted) begun += it } }
        g.sim.awaitStored("o finishes the change") { g.finished(o) }
        val next = listOf(n1, n2).first { it != g.turns.first().first }
        val last = g.sim.storages.getValue(o).entries().last().index
        g.sim.deliverAppendEntriesResponse(to = o, from = next, term = g.sim.storages.getValue(o).term(), success = true, matchIndex = last - 1)
        g.sim.settle()
        assertEquals(1, begun.size)
        g.sim.awaitTrue("the next turn") { begun.size == 2 }
        assertEquals(listOf(o), g.won)
    }

    /** An ordinary leader holds it back as well, while it hands over because its app asked. */
    @Test
    fun aLeaderFinishesAChangeOfVotersOnceTheTransferIsCancelled() = raftRunTest {
        val all = setOf(n1, n2, n3)
        val before = ClusterConfig(all)
        val joint = LogEntry(2, 1, byteArrayOf(), config = ConfigPayload(old = before, new = ClusterConfig(setOf(n1, n2))))
        val g = group(listOf(n1, n2, n3), logs = all.associateWith { listOf(entry(1, 'a'), joint) }, voters = before)
        g.loseTimeoutNowUntil = Long.MAX_VALUE
        for (from in all) for (to in all - from) g.sim.network.setLinkLatency(from, to, 1.milliseconds)
        val leader = g.sim.awaitLeader()
        val id = g.idOf(leader)
        val asked = async { runCatchingTransfer { leader.transferLeadership(listOf(n1, n2).first { it != id }) } }
        g.sim.awaitTrue("the joint change is committed") { leader.commitIndex.value >= joint.index }
        delay(1)
        assertFalse(g.finished(id), "it writes nothing")
        assertFalse(asked.isCompleted, "the rig: the transfer is on its way")
        leader.cancelTransfer()
        g.sim.settle()
        assertTrue(g.finished(id))
        assertTrue("cancelled" in asked.await().orEmpty())
    }

    /** Its log says that `o` is no voter any more. That is not committed, so it may still lead, and has to. */
    @Test
    fun itHandsOverThoughItsLogRemovesIt() = raftRunTest {
        val before = ClusterConfig(setOf(n1, n2, o))
        val joint = LogEntry(3, 1, byteArrayOf(), config = ConfigPayload(old = before, new = ClusterConfig(setOf(n1, n2))))
        val g = group(listOf(n1, n2, o), logs = mapOf(o to withX + joint), onlyOWinsFirst = 1)
        val leader = g.sim.awaitLeader()
        g.sim.awaitTrue("the change is made") { leader.membership.value == ClusterConfig(setOf(n1, n2)) }
        g.sim.awaitCommit(leader.propose(byteArrayOf('b'.code.toByte())).index, on = setOf(n1, n2))
        assertEquals(listOf("aXb", "aXb"), listOf(g.applied(n1), g.applied(n2)))
        g.sim.checkInvariants()
    }

    // ── A turn that brought nothing ───────────────────────────────────────────

    /**
     * `o` has a long entry, and `n1` has it too. `n2` came later over a link with less room, so it answers each heartbeat and never gets that entry.
     * `n1` is suspended for a moment just when it is told to stand, as a phone can be. Then it is back for good.
     */
    @Test
    fun aVoterThatNeverGetsTheLogDoesNotHoldUpTheOthers() = raftRunTest {
        val log = listOf(LogEntry(1, 1, ByteArray(3000)), entry(2, 'X', needs = 1))
        val g = group(listOf(n1, n2, o), logs = mapOf(o to log, n1 to log), onlyOWinsFirst = 1, budget = 1024)
        g.cutOffWhenAsked(n1, 15.milliseconds)
        g.sim.awaitTrue("n1 is asked") { g.turns.isNotEmpty() }
        val asked = testScheduler.currentTime
        val leader = g.sim.awaitLeader()

        assertAll(
            { assertEquals(n1, g.idOf(leader)) },
            { assertTrue(g.turns.size > 1, "the rig: the first turn brought nothing, ${g.turns}") },
            { assertTrue(testScheduler.currentTime - asked < 50, "asked at $asked, led at ${testScheduler.currentTime}") },
        )
        g.sim.checkInvariants()
    }

    /** The timers of an app. `n2` gets 4 MB at 500 kB/s, so it needs eight seconds and more, and `n1` was away for less than half a second. */
    @Test
    fun aSnapshotToOneVoterHoldsUpTheOthersOnlyForAMoment() = raftRunTest {
        val g = group(listOf(n1, n2, o), up = emptySet(), onlyOWinsFirst = 1, budget = 16 * 1024, timers = RaftConfig(expectVirtualTime = true))
        g.startWithASnapshot(on = listOf(o, n1), bytes = 4_000_000)
        g.sim.network.setLinkPace(o, n2, 500_000, window = 64 * 1024)
        g.cutOffWhenAsked(n1, 400.milliseconds)
        listOf(n1, n2, o).forEach { g.sim.restart(it) }
        g.sim.awaitTrue("n1 is asked", within = 5.seconds) { g.turns.isNotEmpty() }
        val asked = testScheduler.currentTime
        val leader = g.sim.awaitLeader(within = 20.seconds)

        assertEquals(n1, g.idOf(leader))
        assertTrue(testScheduler.currentTime - asked in 400..1000, "asked at $asked, led at ${testScheduler.currentTime}")
    }

    /**
     * `n1` hears only `o`, so it stands in vain each time, and that ends `o`'s term. In each new term the snapshot for `n2` begins again. It needs longer
     * than the longest wait between two turns otherwise is, and has to get there all the same.
     */
    @Test
    fun aVoterThatNeedsLongForASnapshotGetsItInTheEnd() = raftRunTest {
        val ids = listOf(n1, n2, o, o2, o3)
        val g = group(ids, up = emptySet(), onlyOWinsFirst = Int.MAX_VALUE, budget = 1024)
        g.startWithASnapshot(on = ids - n2, bytes = 100_000)
        g.sim.network.setLinkPace(o, n2, 100_000, window = 2048)
        g.sim.partition(setOf(n1), setOf(n2, o2, o3))
        ids.forEach { g.sim.restart(it) }
        val leader = g.sim.awaitLeader(within = 20.seconds)

        assertEquals(n2, g.idOf(leader))
        assertTrue(g.askedToStand.count { it == n1 } > 4, "the rig: n1 stood again and again, ${g.turns}")
        g.sim.checkInvariants()
    }

    /** `n2` takes no snapshot of that size. It gets part of it in each term, and then no more. */
    @Test
    fun aSnapshotThatIsRefusedHoldsUpNobodyForLong() = raftRunTest {
        assertLedSoonAfterN1IsBack(refusedBy = n2)
    }

    /** Heartbeats get through to `n2`, and it answers them. */
    @Test
    fun aSnapshotThatGetsLostHoldsUpNobodyForLong() = raftRunTest {
        assertLedSoonAfterN1IsBack { it.message is RaftMessage.InstallSnapshot && it.to == n2 }
    }

    /** `n2` goes away only once a snapshot that got further has made the wait long. */
    @Test
    fun aSnapshotWhoseVoterGoesAwayLateHoldsUpNobodyForLong() = raftRunTest {
        val g = groupWithN1CutOff(bytes = 2_000_000)
        g.sim.network.setLinkPace(o, n2, 100_000, window = 2048)
        fun lastWait() = g.turns.takeLast(2).let { it.last().second - it.first().second }
        g.sim.awaitTrue("the wait is long", within = 20.seconds) { g.turns.isNotEmpty() && lastWait() > 2000 }
        delay(50)
        g.sim.crash(n2)
        assertN1LeadsSoon(g)
    }

    /** `n2` can read the log and gets a long snapshot, but it is a learner. */
    @Test
    fun aSnapshotForALearnerHoldsUpNobody() = raftRunTest {
        val voters = listOf(n1, o, o2, o3)
        val g = group(voters + n2, up = emptySet(), voters = ClusterConfig(voters.toSet(), learners = setOf(n2)), onlyOWinsFirst = Int.MAX_VALUE, budget = 1024)
        g.startWithASnapshot(on = voters, bytes = 2_000_000)
        g.sim.network.setLinkPace(o, n2, 100_000, window = 2048)
        g.sim.partition(setOf(n1), setOf(n2, o2, o3))
        (voters + n2).forEach { g.sim.restart(it) }
        assertN1LeadsSoonAfterItsNextTurn(g)
    }

    /**
     * `n1` hears only `o` for a while and stands in vain, and the snapshot for `n2` never gets there. Then `n1`'s links are back, just after a turn. It has to
     * lead within one longest wait, which is 320 ms here. That was half as long again as the fault had lasted.
     */
    private suspend fun TestScope.assertLedSoonAfterN1IsBack(refusedBy: NodeId? = null, loses: (InMemoryRaftNetwork.Sent) -> Boolean = { false }) {
        val g = groupWithN1CutOff(bytes = 100_000, takesOnlyHalf = refusedBy)
        g.losesToo = loses
        assertN1LeadsSoonAfterItsNextTurn(g)
    }

    private suspend fun TestScope.assertN1LeadsSoonAfterItsNextTurn(g: Group) {
        delay(3.seconds)
        val had = g.turns.size
        g.sim.awaitTrue("n1 has one more turn", within = 20.seconds) { g.turns.size > had }
        delay(50)
        assertN1LeadsSoon(g)
    }

    private suspend fun TestScope.groupWithN1CutOff(bytes: Int, takesOnlyHalf: NodeId? = null): Group {
        val ids = listOf(n1, n2, o, o2)
        val g = group(ids, up = emptySet(), onlyOWinsFirst = Int.MAX_VALUE, budget = 1024, ceilings = mapOf(takesOnlyHalf to bytes / 2))
        g.startWithASnapshot(on = ids - n2, bytes = bytes)
        g.sim.partition(setOf(n1), setOf(n2, o2))
        // A refused snapshot is sent again at once, so without this no time would pass.
        (ids - n2).forEach { g.sim.network.setLinkLatency(it, n2, 5.milliseconds) }
        ids.forEach { g.sim.restart(it) }
        return g
    }

    private suspend fun TestScope.assertN1LeadsSoon(g: Group) {
        assertNull(g.sim.leader(), "the rig: nobody could lead so far")
        g.sim.heal()
        val from = testScheduler.currentTime
        val leader = g.sim.awaitLeader(within = 60.seconds)
        assertEquals(n1, g.idOf(leader))
        assertTrue(testScheduler.currentTime - from <= 400, "it took ${testScheduler.currentTime - from} ms, ${g.turns.takeLast(5)}")
        g.sim.checkInvariants()
    }

    /** `n1` never gets the message, so nothing ends `o`'s term. */
    @Test
    fun itAsksMoreAndMoreSeldomAndNeverGivesUp() = raftRunTest {
        val g = group(listOf(n1, o), logs = mapOf(o to withX), onlyOWinsFirst = 1)
        g.loseTimeoutNowUntil = Long.MAX_VALUE
        g.awaitCaretaker(o)
        delay(1500)
        val apart = g.turns.zipWithNext { a, b -> b.second - a.second }

        assertEquals(listOf(o), g.won)
        listOf(10, 20, 40, 80, 160, 320, 320, 320).forEachIndexed { i, wait -> assertTrue(apart[i] in wait..wait + 3, "$apart") }
        assertEquals(8, apart.size, "$apart")
    }

    /** What `n1` did in vain says nothing about a voter that comes back, and it need not wait. */
    @Test
    fun aVoterThatHadNoTurnIsAskedAtOnce() = raftRunTest {
        val g = group(listOf(n1, n2, o), up = setOf(n1, o), logs = mapOf(o to withX), onlyOWinsFirst = 1)
        g.losesToo = { it.to == n1 && it.message is RaftMessage.TimeoutNow }
        g.sim.awaitTrue("the group waits") { g.sim.nodes.getValue(n1).groupWaitsForUpdate.value }
        delay(200)
        assertTrue(g.sim.nodes.getValue(n1).groupWaitsForUpdate.value)
        g.sim.restart(n2)
        g.sim.awaitTrue("n2 may take over", within = 5.milliseconds) { !g.sim.nodes.getValue(o).groupWaitsForUpdate.value }
        assertEquals(n2, g.idOf(g.sim.awaitLeader(within = 20.milliseconds)))
    }

    /** A `TimeoutNow` can get lost, so one turn in vain proves nothing about `n2`. The wait is long here, since `n1` was asked often before. */
    @Test
    fun oneTurnInVainIsNotEnoughToSaySo() = raftRunTest {
        val g = group(listOf(n1, n2, o), up = setOf(n1, o), logs = mapOf(o to withX), onlyOWinsFirst = 1)
        g.loseTimeoutNowUntil = Long.MAX_VALUE
        g.awaitCaretaker(o)
        delay(200)
        g.sim.restart(n2)
        fun askedN2() = g.turns.count { it.first == n2 }
        g.sim.awaitTrue("n2 is asked") { askedN2() == 1 }
        delay(50)
        assertEquals(1, askedN2(), "the rig: its turn is over and it had no other, ${g.turns}")
        assertTrue(g.sim.nodes.values.none { it.groupWaitsForUpdate.value })
        g.sim.awaitTrue("n2 is asked again") { askedN2() == 2 }
        delay(50)
        assertTrue(g.sim.nodes.values.all { it.groupWaitsForUpdate.value })
    }

    /** Both have all of the log, and the one whose turn is next goes away. The other one is asked in its place. */
    @Test
    fun aVoterThatIsGoneDoesNotKeepItsPlace() = raftRunTest {
        val g = group(listOf(n1, n2, o), logs = mapOf(o to withX), onlyOWinsFirst = 1)
        g.loseTimeoutNowUntil = Long.MAX_VALUE
        g.sim.awaitTrue("each had two turns") { g.turns.size == 4 }
        val (next, last) = g.turns.takeLast(2).map { it.first }
        g.sim.crash(next)
        g.sim.awaitTrue("$last is asked again") { g.turns.size > 4 }

        assertEquals(last, g.turns[4].first)
        assertEquals(listOf(o), g.won)
    }

    /** The wait is 320 ms by then. In an app it is ten seconds and more. */
    @Test
    fun aNodeThatIsClosedDoesNotWaitAnyMore() = raftRunTest {
        val g = group(listOf(n1, o), logs = mapOf(o to withX), onlyOWinsFirst = 1)
        g.loseTimeoutNowUntil = Long.MAX_VALUE
        g.sim.awaitTrue("the wait has grown") { g.turns.size == 7 }
        val running = g.scopes.getValue(o).coroutineContext.job.children.toList()
        g.sim.nodes.getValue(o).close()
        delay(1)

        // What stays is what listens to the transport and to the app's snapshots. It lives as long as the node's scope.
        assertEquals(1, running.count { it.isActive }, "of ${running.size}")
    }

    /** `n2` goes away while a snapshot is on its way to it. Nobody waits for that. */
    @Test
    fun aSnapshotToAVoterThatIsGoneMakesNobodyWaitLonger() = raftRunTest {
        val g = group(listOf(n1, n2, o), up = emptySet(), onlyOWinsFirst = 1, budget = 1024)
        g.startWithASnapshot(on = listOf(n1, o), bytes = 100_000)
        g.sim.network.setLinkPace(o, n2, 100_000, window = 2048)
        g.loseTimeoutNowUntil = Long.MAX_VALUE
        listOf(n1, n2, o).forEach { g.sim.restart(it) }
        g.sim.awaitTrue("n1 is asked") { g.turns.isNotEmpty() }
        delay(50)
        g.sim.crash(n2)
        delay(2500)
        val apart = g.turns.zipWithNext { a, b -> b.second - a.second }

        assertEquals(listOf(o), g.won)
        assertTrue(apart.last() in 320..323 && apart.size > 8, "$apart")
    }

    /** A voter that can read the log has led. So the turns before that say nothing any more, and neither does the wait. */
    @Test
    fun theWaitIsShortAgainOnceAnotherOneHasLed() = raftRunTest {
        val g = group(listOf(n1, o), logs = mapOf(o to withX), onlyOWinsFirst = 1)
        g.loseTimeoutNowUntil = 200
        g.sim.awaitTheLogOf(o, g.sim.awaitLeader().propose(byteArrayOf('b'.code.toByte())).index)
        assertTrue(testScheduler.currentTime > 200, "the rig: the wait has grown, ${g.turns}")
        g.sim.crash(n1)
        delay(30)
        g.onlyOWinsFirst = 2
        g.loseTimeoutNowUntil = Long.MAX_VALUE
        g.turns.clear()
        g.sim.restart(n1)
        g.sim.awaitTrue("n1 has two turns") { g.turns.size == 2 }

        assertEquals(listOf(o, n1, o), g.won)
        assertTrue(g.turns[1].second - g.turns[0].second <= 13, "${g.turns}")
    }

    /** `n1` can read the log, and only `o` hears it. So nobody can lead. The group stands still, and says so, and does not hold one election after another. */
    @Test
    fun aGroupThatNobodyCanLeadStandsStillAndSaysSo() = raftRunTest {
        val o4 = NodeId("o4")
        val ids = listOf(n1, o, o2, o3, o4)
        val g = group(ids, logs = mapOf(o to withX), onlyOWinsFirst = Int.MAX_VALUE)
        g.sim.partition(setOf(n1), setOf(o2, o3, o4))
        delay(1000)
        val before = g.sim.storages.getValue(o).run { term() to entries().size }
        var says = 0
        repeat(1000) {
            delay(1)
            if (g.sim.nodes.getValue(o2).groupWaitsForUpdate.value) says++
        }
        val after = g.sim.storages.getValue(o).run { term() to entries().size }

        assertAll(
            { assertTrue(g.askedToStand.count { it == n1 } > 4, "the rig: n1 stood in vain") },
            { assertTrue(after.first - before.first <= 12, "terms $before to $after") },
            { assertTrue(after.second - before.second <= 6, "entries $before to $after") },
            { assertTrue(says > 800, "said it in $says of 1000 ms") },
            { assertNull(g.sim.leader()) },
        )
        g.sim.heal()
        assertEquals(n1, g.idOf(g.sim.awaitLeader()))
        g.sim.awaitTrue("nobody says so any more") { g.sim.nodes.values.none { it.groupWaitsForUpdate.value } }
        g.sim.checkInvariants()
    }

    /** People may leave their phones like that for days. So it must not cost more of the battery than a game that runs. */
    @Test
    fun aGroupThatWaitsSendsNoMoreThanOneThatIsLed() = raftRunTest {
        val gone = NodeId("gone")
        /** What two voters and a learner send in half a second. The third voter is not there. */
        suspend fun sentBy(first: NodeId, second: NodeId, waits: Boolean): Int {
            val there = listOf(first, second, n3)
            val voters = ClusterConfig(setOf(first, second, gone), learners = setOf(n3))
            val g = group(there + gone, up = there.toSet(), logs = mapOf(first to withX, second to withX), voters = voters)
            delay(200)
            var sent = 0
            g.onSend = { sent++ }
            delay(500)
            assertEquals(List(3) { waits }, there.map { g.sim.nodes.getValue(it).groupWaitsForUpdate.value }, "rig")
            assertEquals(waits, g.sim.leader() == null, "rig")
            return sent
        }
        val led = sentBy(n1, n2, waits = false)
        val waiting = sentBy(o, o2, waits = true)

        assertTrue(waiting in 1..led * 11 / 10, "a group that waits sends $waiting messages in half a second, and one that is led $led")
    }

    // ── What a later kuilt can do about a group that stands still ─────────────
    //
    // This build owes these two to later ones. The voter that could lead always runs the newer build. So a later kuilt can let it stand by itself after a while,
    // as if it had been told to: that is a `RequestVote` with `leadershipTransfer`. It works only if the voters of this build heed it.

    /** `o2` hears a caretaker, and knows of no hand-over. */
    @Test
    fun aVoterThatHearsACaretakerVotesForOneThatStandsAsIfItWereTold() = raftRunTest {
        val g = group(listOf(n1, o, o2), logs = mapOf(o to withX), onlyOWinsFirst = 1)
        g.loseTimeoutNowUntil = Long.MAX_VALUE
        g.awaitCaretaker(o)
        delay(200)
        val votes = g.votesOf(o2)

        g.standsAsIfItWereTold(n1, tells = o2, yes = false)
        assertEquals(listOf(false), votes, "the rig: it hears a leader")
        g.standsAsIfItWereTold(n1, tells = o2, yes = true)
        assertEquals(listOf(false, true), votes)
        assertEquals(n1, g.idOf(g.sim.awaitLeader()))
        assertEquals(listOf(o, n1), g.won)
        g.sim.checkInvariants()
    }

    /**
     * Only `o` cannot hear `n1`, and `o` leads. So `n1` lacks the last entry, and nobody votes for it. But its message ends `o`'s term. Once `o2` wins, it
     * brings `n1` up to date and hands over.
     */
    @Test
    fun aVoterThatTheCaretakerCannotHearCanEndItsTerm() = raftRunTest {
        val ids = listOf(n1, o, o2)
        val g = group(ids, logs = ids.associateWith { withX }, onlyOWinsFirst = 1)
        g.sim.dropLink(o, n1)
        g.sim.dropLink(n1, o)
        delay(1000)
        g.standsAsIfItWereTold(n1, tells = o2, yes = false)
        delay(200)
        assertEquals(listOf(o), g.won, "the rig: o keeps its majority, and the group stands still")
        assertTrue(g.turns.isEmpty(), "the rig: nobody was told to stand")

        repeat(20) {
            if (g.sim.leader() == null) g.standsAsIfItWereTold(n1, tells = o2, yes = true)
            delay(100)
        }
        assertEquals(n1, g.idOf(g.sim.awaitLeader()))
        assertEquals(listOf(o2, n1), g.won.takeLast(2))
        g.sim.checkInvariants()
    }

    // ── It serves nobody ──────────────────────────────────────────────────────

    @Test
    fun itServesNobodyAndNobodyIsToldThatItLeads() = raftRunTest {
        val g = group(listOf(n1, n2, o), up = setOf(n2, o), logs = mapOf(o to withX))
        g.loseTimeoutNowUntil = Long.MAX_VALUE
        g.awaitCaretaker(o)
        val old = g.sim.nodes.getValue(o)
        val other = async { g.sim.nodes.getValue(n2).propose(byteArrayOf(1)) }
        delay(30)

        assertFailsWith<LogNeedsUpdateException> { old.propose(byteArrayOf(1)) }
        assertFailsWith<NotLeaderException> { old.readIndex() }
        assertFailsWith<NotLeaderException>("it would wait for good, since its app never gets that far") { old.awaitRead(old.commitIndex) }
        assertFailsWith<NotLeaderException> { old.changeMembership(ClusterConfig(setOf(n2, o))) }
        assertFailsWith<NotLeaderException> { old.transferLeadership(n2) }
        assertAll(
            { assertEquals(RaftRole.Follower, old.role.value) },
            { assertNull(old.leader.value) },
            { assertEquals(RaftRole.Follower, g.sim.nodes.getValue(n2).role.value) },
            { assertNull(g.sim.nodes.getValue(n2).leader.value) },
            { assertFalse(other.isCompleted, "it waits for a leader") },
            { assertEquals(listOf(o), g.won, "o leads all the time") },
        )
        g.sim.checkInvariants()
        other.cancel()
    }

    /** Nobody sends it one, unless the message was meant for the leader that this node was before. */
    @Test
    fun itRefusesAProposalThatSomebodySendsIt() = raftRunTest {
        val g = group(listOf(n1, n2, o), up = setOf(n2, o), logs = mapOf(o to withX))
        g.loseTimeoutNowUntil = Long.MAX_VALUE
        g.awaitCaretaker(o)
        g.sim.network.recording = true
        g.sim.network.deliver(from = n2, to = o, bytes = raftCbor.encodeToByteArray<RaftMessage>(RaftMessage.Forward(77, byteArrayOf(1), null)))
        g.sim.settle()
        val answer = g.sim.network.sent.map { it.message }.filterIsInstance<RaftMessage.ForwardResponse>().single()
        assertEquals(ForwardOutcome.NotLeader, answer.outcome)
    }

    /**
     * X is committed and the answer was lost. A caretaker does not say that X failed for good, so the retry goes on to the next leader. That one starts
     * without a memory, as every new leader does, and writes X again under the same key, by which each app knows it.
     */
    @Test
    fun aRetryOfACommittedXIsNotRefusedForGood() = raftRunTest {
        val key = DedupKey(ClientId("n1's"), requestId = 7)
        val g = group(listOf(n1, n2, o), up = setOf(n2, o), logs = mapOf(o to listOf(entry(1, 'a'), entry(2, 'X', needs = 1).copy(dedupKey = key))))
        g.loseTimeoutNowUntil = Long.MAX_VALUE
        g.awaitCaretaker(o)
        g.sim.awaitTheLogOf(n2, 2)
        val x = RaftMessage.Forward(77, byteArrayOf('X'.code.toByte()), key, needs = 1)
        suspend fun answerOf(id: NodeId): ForwardOutcome {
            g.sim.network.sent.clear()
            g.sim.network.recording = true
            g.sim.network.deliver(from = n1, to = id, bytes = raftCbor.encodeToByteArray<RaftMessage>(x))
            g.sim.settle()
            return g.sim.network.sent.map { it.message }.filterIsInstance<RaftMessage.ForwardResponse>().single().outcome
        }

        val byTheCaretaker = answerOf(o)
        g.loseTimeoutNowUntil = 0
        val leader = g.sim.awaitLeader()
        g.sim.awaitCommit(2, on = setOf(n2))

        assertEquals(ForwardOutcome.NotLeader, byTheCaretaker)
        assertEquals(n2, g.idOf(leader))
        val again = assertIs<ForwardOutcome.Committed>(answerOf(n2)).index
        assertEquals(key, g.sim.storages.getValue(n2).entries(again).first().dedupKey)
    }

    /** `o` cannot give its app what lies behind X, and what it commits there it does not remember. It would write a repeated request twice. */
    @Test
    fun aRepeatedRequestIsNotWrittenTwice() = raftRunTest {
        val g = group(listOf(n1, o, o2), up = setOf(o, o2), logs = mapOf(o to withX, o2 to withX))
        g.sim.awaitTrue("the group waits") { g.sim.nodes.getValue(o).groupWaitsForUpdate.value }
        g.sim.restart(n1)
        val back = g.sim.nodes.getValue(n1)

        val first = back.propose(byteArrayOf('p'.code.toByte()), requestId = 70)
        val again = back.propose(byteArrayOf('p'.code.toByte()), requestId = 70)

        assertEquals(first.index, again.index)
        assertEquals("aXp", g.applied(n1))
    }

    /** The app was told of no hand-over. If it could end one, the group could stay without a leader. */
    @Test
    fun itsAppCannotCancelTheHandOver() = raftRunTest {
        val g = group(listOf(n1, n2, o), up = setOf(n2, o), logs = mapOf(o to withX))
        val seen = mutableListOf<RaftTraceEvent>()
        backgroundScope.launch {
            g.sim.nodes.getValue(o).trace.collect {
                seen += it
                if (it is RaftTraceEvent.LeadershipTransferStarted) g.sim.nodes.getValue(o).cancelTransfer()
            }
        }
        g.sim.network.setLinkLatency(o, n2, 1.milliseconds)
        g.sim.awaitLeader()
        assertTrue(seen.any { it is RaftTraceEvent.LeadershipTransferStarted }, "the rig: it was cancelled")
        assertEquals(emptyList(), seen.filterIsInstance<RaftTraceEvent.LeadershipTransferAbandoned>())
        assertEquals(listOf(n2), g.askedToStand)
    }

    /** It asked for the transfer itself, so it may cancel it, though it leads no more. */
    @Test
    fun aFormerLeaderCanStillCancelItsOwn() = raftRunTest {
        val g = group(listOf(n1, n2, n3))
        val leader = g.sim.awaitLeader()
        val id = g.idOf(leader)
        val target = listOf(n1, n2, n3).first { it != id }
        g.loseTimeoutNowUntil = Long.MAX_VALUE
        val asked = async { runCatchingTransfer { leader.transferLeadership(target) } }
        g.sim.settle()
        val term = g.sim.storages.getValue(id).term()
        g.sim.deliverAppendEntriesResponse(to = id, from = listOf(n1, n2, n3).last { it != id && it != target }, term = term + 1)
        g.sim.settle()
        assertEquals(RaftRole.Follower, leader.role.value)
        assertFalse(asked.isCompleted)
        leader.cancelTransfer()
        g.sim.settle()
        assertTrue("cancelled" in asked.await().orEmpty(), asked.await())
    }

    /** It could win, but only to hand over in its turn. */
    @Test
    fun aNodeThatIsTooOldIgnoresTimeoutNow() = raftRunTest {
        val g = group(listOf(n1, n2, o), up = setOf(o))
        val refused = mutableListOf<RefusalGate>()
        backgroundScope.launch { g.sim.nodes.getValue(o).trace.collect { if (it is RaftTraceEvent.FrameRefused) refused += it.gate } }
        g.sim.settle()
        g.sim.deliverAppendEntries(to = o, from = n1, term = 5, entries = withX)
        g.sim.settle()
        g.sim.deliverTimeoutNow(to = o, from = n1, term = 5)
        g.sim.settle()
        assertEquals(5L, g.sim.storages.getValue(o).term())
        assertEquals(listOf(RefusalGate.TimeoutNowSelfTooOld), refused)
    }

    // ── It stands late ────────────────────────────────────────────────────────

    /** Both could win. The one that can read the log had better. */
    @Test
    fun aNodeThatIsTooOldLetsTheOthersStandFirst() = raftRunTest {
        repeat(20) { seed ->
            val g = group(listOf(n1, n2, o), up = setOf(n2, o), logs = mapOf(n2 to withX, o to withX), seed = seed)
            g.sim.awaitLeader()
            assertEquals(listOf(n2), g.won, "seed $seed")
            listOf(n2, o).forEach { g.sim.crash(it) }
        }
    }

    /** One longest wait, and then the ordinary ones: the group is not without a leader for much longer than others are. */
    @Test
    fun itWaitsOnceAndNoMore() = raftRunTest {
        val g = group(listOf(n1, n2, o), up = setOf(o), logs = mapOf(o to withX))
        val asks = mutableListOf<Long>()
        g.onSend = { if (it.from == o && it.to == n1 && it.message is RaftMessage.PreVote) asks += testScheduler.currentTime }
        delay(100)
        assertTrue(asks.first() in 15..20, "$asks")
        assertTrue(asks.zipWithNext().all { (a, b) -> b - a in 5..10 }, "$asks")
    }

    /** Each time that the group loses its leader, the others get to stand first. */
    @Test
    fun itWaitsAgainOnceItHasHeardALeader() = raftRunTest {
        val g = group(listOf(n1, n2, o), up = setOf(o), logs = mapOf(o to withX))
        val asks = mutableListOf<Long>()
        g.onSend = { if (it.from == o && it.to == n1 && it.message is RaftMessage.PreVote) asks += testScheduler.currentTime }
        delay(100)
        g.sim.deliverAppendEntries(to = o, from = n1, term = 5, prevLogIndex = 2, prevLogTerm = 1)
        g.sim.settle()
        val heard = testScheduler.currentTime
        asks.clear()
        delay(50)
        assertTrue(asks.first() - heard in 14..20, "heard at $heard, asked at $asks")
    }

    /** It led, and handed over to nobody. */
    @Test
    fun itWaitsAgainAfterItHasLedItself() = raftRunTest {
        val g = group(listOf(n1, o, o2), up = setOf(o, o2), logs = mapOf(o to withX, o2 to withX), onlyOWinsFirst = 1)
        val asks = mutableListOf<Long>()
        g.onSend = { if (it.from == o && it.to == n1 && it.message is RaftMessage.PreVote) asks += testScheduler.currentTime }
        g.sim.awaitTrue("the group waits") { g.sim.nodes.getValue(o).groupWaitsForUpdate.value }
        g.sim.crash(o2)
        g.sim.awaitTrue("o steps down") { !g.sim.nodes.getValue(o).groupWaitsForUpdate.value }
        val ended = testScheduler.currentTime
        asks.clear()
        delay(50)
        assertTrue(asks.first() - ended in 14..20, "it led until $ended, and asked at $asks")
    }

    // ── The group waits ───────────────────────────────────────────────────────

    /** `o2` was too old when `o` led the last time. Then it was updated, and now it lacks the end of the log, so nobody knows yet whether it can read that. */
    @Test
    fun whatAVoterSaidInAnEarlierTermDoesNotCount() = raftRunTest {
        val g = group(listOf(n1, o, o2), up = setOf(o, o2), logs = mapOf(o to withX, o2 to withX), onlyOWinsFirst = 2)
        g.sim.awaitTrue("the group waits") { g.sim.nodes.getValue(o).groupWaitsForUpdate.value }
        g.sim.crash(o2)
        val last = g.sim.storages.getValue(o).entries().last()
        val next = last.term + 1
        g.sim.deliverAppendEntries(o, from = n1, term = next, prevLogIndex = last.index, prevLogTerm = last.term, entries = listOf(entry(last.index + 1, 'Y', next)))
        g.sim.awaitTheLogOf(o, last.index + 1)
        g.losesToo = { sent -> sent.to == o2 && (sent.message as? RaftMessage.AppendEntries)?.entries.orEmpty().isNotEmpty() }
        g.updated += o2
        g.sim.restart(o2)
        g.sim.awaitTrue("o wins again") { g.won.size == 2 }
        var said = false
        repeat(50) {
            delay(1)
            said = said || g.sim.nodes.getValue(o).groupWaitsForUpdate.value
        }
        assertEquals(listOf(o, o), g.won)
        assertFalse(said)
        g.losesToo = { false }
        assertEquals(o2, g.idOf(g.sim.awaitLeader()))
    }

    @Test
    fun theGroupWaitsWhenNobodyIsThereWhoCanReadTheLog() = raftRunTest {
        val voters = ClusterConfig(setOf(n1, o, o2), learners = setOf(n3))
        val g = group(listOf(n1, o, o2, n3), up = setOf(o, o2, n3), logs = mapOf(o to withX, o2 to withX), voters = voters)
        val there = listOf(o, o2, n3)
        g.sim.awaitTrue("all of them say so") { there.all { g.sim.nodes.getValue(it).groupWaitsForUpdate.value } }
        val waits = async { g.sim.nodes.getValue(n3).propose(byteArrayOf('b'.code.toByte())) }
        val terms = there.map { g.sim.storages.getValue(it).term() }
        val end = g.sim.storages.getValue(o).entries().last().index
        var alwaysSo = true
        repeat(300) {
            delay(1)
            alwaysSo = alwaysSo && there.all { g.sim.nodes.getValue(it).run { groupWaitsForUpdate.value && leader.value == null } }
        }
        val termsNow = there.map { g.sim.storages.getValue(it).term() }
        val endNow = g.sim.storages.getValue(o).entries().last().index
        assertAll(
            { assertTrue(alwaysSo, "nobody changes its mind") },
            { assertEquals(terms, termsNow, "no elections") },
            { assertEquals(end, endNow, "nothing is written") },
            { assertEquals(listOf(true, true, false), there.map { g.sim.nodes.getValue(it).needsUpdate.value }) },
            { assertEquals(emptyList(), g.askedToStand) },
            { assertFalse(waits.isCompleted) },
            { assertEquals("aX", g.applied(n3), "what was written before is there to read") },
        )
        for (old in listOf(o, o2)) assertFailsWith<LogNeedsUpdateException> { g.sim.nodes.getValue(old).propose(byteArrayOf(1)) }

        val waitingWhenItHandsOver = mutableListOf<Boolean>()
        g.onSend = { if (it.message is RaftMessage.TimeoutNow) waitingWhenItHandsOver += g.sim.nodes.getValue(o).groupWaitsForUpdate.value }
        g.sim.restart(n1)
        val leader = g.sim.awaitLeader()
        assertEquals(n1, g.idOf(leader))
        assertFalse(leader.groupWaitsForUpdate.value, "it leads, so the group goes on")
        assertEquals(setOf(false), waitingWhenItHandsOver.toSet())
        val b = withTimeout(1.seconds) { waits.await() }
        g.sim.awaitCommit(b.index, on = setOf(n1, n3))
        assertEquals(listOf("aXb", "aXb"), listOf(g.applied(n1), g.applied(n3)))
        g.sim.awaitTrue("nobody says so any more") { g.sim.nodes.values.none { it.groupWaitsForUpdate.value } }
        g.sim.checkInvariants()
    }

    /** An update is a restart with a newer kuilt. */
    @Test
    fun theGroupGoesOnOnceOneOfThemIsUpdated() = raftRunTest {
        val g = group(listOf(n1, o, o2), up = setOf(o, o2), logs = mapOf(o to withX, o2 to withX))
        g.sim.awaitTrue("the group waits") { listOf(o, o2).all { g.sim.nodes.getValue(it).groupWaitsForUpdate.value } }
        g.sim.crash(o)
        g.updated += o
        g.sim.restart(o)
        val leader = g.sim.awaitLeader()
        g.sim.awaitCommit(leader.propose(byteArrayOf('b'.code.toByte())).index, on = setOf(o))
        assertEquals(o, g.idOf(leader))
        assertEquals("aXb", g.applied(o))
        g.sim.awaitTrue("nobody says so any more") { g.sim.nodes.values.none { it.groupWaitsForUpdate.value } }
        g.sim.checkInvariants()
    }

    /** It cannot tell a group that waits from one that it has lost. */
    @Test
    fun aNodeThatHearsNothingDoesNotSayThatTheGroupWaits() = raftRunTest {
        val voters = ClusterConfig(setOf(n1, o, o2), learners = setOf(n3))
        val g = group(listOf(n1, o, o2, n3), up = setOf(o, o2, n3), logs = mapOf(o to withX, o2 to withX), voters = voters)
        val there = listOf(o, o2, n3)
        g.sim.awaitTrue("all of them say so") { there.all { g.sim.nodes.getValue(it).groupWaitsForUpdate.value } }
        there.forEach { g.sim.partitionOff(it) }
        delay(25)
        assertEquals(listOf(false, false, false), there.map { g.sim.nodes.getValue(it).groupWaitsForUpdate.value })
    }

    /** A snapshot can take a while, and until it is all there it is the only thing that a node hears. */
    @Test
    fun aSnapshotOnItsWaySaysItToo() = raftRunTest {
        val g = group(listOf(o, n3), up = emptySet(), voters = ClusterConfig(setOf(o), learners = setOf(n3)))
        g.sim.storages.getValue(o).saveTermAndVotedFor(1, null)
        g.sim.storages.getValue(o).saveSnapshot(SnapshotMeta(5, 1, config = null, needs = 1), "aX".encodeToByteArray())
        g.sim.restart(o)
        g.sim.awaitNode(o) { it.groupWaitsForUpdate.value }
        val chunks = mutableListOf<RaftMessage.InstallSnapshot>()
        g.onSend = { sent -> (sent.message as? RaftMessage.InstallSnapshot)?.let { chunks += it } }
        g.sim.restart(n3)
        g.sim.awaitTrue("n3 has the snapshot") { g.applied(n3) == "aX" }

        assertEquals(setOf(LeadsAs.CaretakerOfAGroupThatWaits), chunks.map { it.leadsAs }.toSet())
    }

    @Test
    fun aVoterOnItsOwnThatIsTooOldSaysThatTheGroupWaits() = raftRunTest {
        val g = group(listOf(o), logs = mapOf(o to withX))
        g.sim.awaitNode(o) { it.groupWaitsForUpdate.value }
        assertNull(g.sim.nodes.getValue(o).leader.value)
        g.sim.checkInvariants()
    }

    // ── What the others make of it ────────────────────────────────────────────

    @Test
    fun aFollowerShowsNoLeaderAndStillNamesItToOthers() = raftRunTest {
        val g = group(listOf(n1, n2, o), up = setOf(n2))
        val node = g.sim.nodes.getValue(n2)
        g.sim.settle()
        g.sim.deliverAppendEntries(to = n2, from = o, term = 5, leadsAs = LeadsAs.CaretakerOfAGroupThatWaits)
        g.sim.settle()
        assertNull(node.leader.value)
        assertTrue(node.groupWaitsForUpdate.value)

        g.sim.network.recording = true
        g.sim.deliverPreVote(to = n2, from = n1, term = 6, lastLogIndex = 9, lastLogTerm = 9)
        g.sim.settle()
        val answer = g.sim.network.sent.map { it.message }.filterIsInstance<RaftMessage.PreVoteResponse>().single()
        assertEquals(o, answer.follows)

        g.sim.deliverInstallSnapshot(to = n2, from = o, term = 5, lastIncludedIndex = 1, lastIncludedTerm = 1, done = false, leadsAs = LeadsAs.Caretaker)
        g.sim.settle()
        assertNull(node.leader.value)
        assertFalse(node.groupWaitsForUpdate.value)

        g.sim.deliverAppendEntries(to = n2, from = n1, term = 7)
        g.sim.settle()
        assertEquals(n1, node.leader.value)
    }

    /** The last thing that `n2` heard from `o` is that the group waits. */
    @Test
    fun whoeverTakesOverDoesNotSayAnyMoreThatTheGroupWaits() = raftRunTest {
        val g = group(listOf(n1, n2, o), up = setOf(n1, n2))
        val node = g.sim.nodes.getValue(n2)
        g.sim.settle()
        g.sim.deliverAppendEntries(to = n2, from = o, term = 5, leadsAs = LeadsAs.CaretakerOfAGroupThatWaits)
        g.sim.settle()
        assertTrue(node.groupWaitsForUpdate.value, "the rig")
        g.sim.deliverTimeoutNow(to = n2, from = o, term = 5)
        g.sim.settle()
        assertEquals(n2, node.leader.value)
        assertFalse(node.groupWaitsForUpdate.value)
    }

    // ── The rig ───────────────────────────────────────────────────────────────

    private class Group(val sim: RaftSimulation, private val test: TestScope, val updated: MutableSet<NodeId>, val scopes: Map<NodeId, CoroutineScope>) {
        /** Who won an election, in order. */
        val won = mutableListOf<NodeId>()

        /** Each voter that was told to stand, and when. One that is told several times in a row counts once in an election timeout. */
        val turns = mutableListOf<Pair<NodeId, Long>>()
        val askedToStand get() = turns.map { it.first }
        var loseTimeoutNowUntil = 0L
        var loseTheFirstTimeoutNow = false

        /** Until `o` has won this often, nobody else can ask for votes, unless it is told to stand. */
        var onlyOWinsFirst = 0
        var onSend: (InMemoryRaftNetwork.Sent) -> Unit = {}

        var losesToo: (InMemoryRaftNetwork.Sent) -> Boolean = { false }

        /** The first time that [id] is told to stand, nothing goes to it or comes from it for [time]. */
        fun cutOffWhenAsked(id: NodeId, time: Duration) {
            var until: Long? = null
            losesToo = { sent ->
                val now = test.testScheduler.currentTime
                if (until == null && sent.to == id && sent.message is RaftMessage.TimeoutNow) {
                    until = now + time.inWholeMilliseconds
                    turns += id to now
                }
                id in listOf(sent.from, sent.to) && now < (until ?: 0)
            }
        }

        /** Each of [on] has nothing but a snapshot that ends with X. */
        suspend fun startWithASnapshot(on: Collection<NodeId>, bytes: Int) = on.map { sim.storages.getValue(it) }.forEach {
            it.saveTermAndVotedFor(1, null)
            it.saveSnapshot(SnapshotMeta(5, 1, config = null, needs = 1), ByteArray(bytes))
        }

        fun loses(sent: InMemoryRaftNetwork.Sent): Boolean {
            onSend(sent)
            if (losesToo(sent)) return true
            val now = test.testScheduler.currentTime
            val message = sent.message
            if (message is RaftMessage.PreVote && sent.from.value != "o" && won.count { it.value == "o" } < onlyOWinsFirst) return true
            if (message !is RaftMessage.TimeoutNow) return false
            val last = turns.lastOrNull()
            if (last == null || last.first != sent.to || now - last.second >= 10) turns += sent.to to now
            return now < loseTimeoutNowUntil || (loseTheFirstTimeoutNow && turns.size == 1)
        }

        /** What [id] answers from now on to those who ask for its vote. */
        fun votesOf(id: NodeId): List<Boolean> = mutableListOf<Boolean>().also { votes ->
            onSend = { sent -> (sent.message as? RaftMessage.RequestVoteResponse)?.let { if (sent.from == id) votes += it.voteGranted } }
        }

        /** [id] asks [tells] for its vote in the next term. If [yes], it says that it was told to stand. */
        suspend fun standsAsIfItWereTold(id: NodeId, tells: NodeId, yes: Boolean) {
            val last = sim.storages.getValue(id).entries().last()
            sim.deliverRequestVote(tells, from = id, sim.storages.getValue(tells).term() + 1, last.index, last.term, leadershipTransfer = yes)
            delay(1)
        }

        fun idOf(node: RaftNode) = sim.nodes.entries.first { it.value === node }.key

        /** Whether the last change of voters is complete in the log of [id]. */
        suspend fun finished(id: NodeId) = sim.storages.getValue(id).entries().last { it.config != null }.config?.old == null
        fun applied(id: NodeId) = sim.appliedState(id).decodeToString()
        suspend fun awaitCaretaker(id: NodeId) = sim.awaitTrue("$id wins") { won.lastOrNull() == id }
    }

    /** The nodes in [up] start with what [logs] gives them, all in term 1 or later. The others are down. */
    private suspend fun TestScope.group(
        ids: List<NodeId>,
        up: Set<NodeId> = ids.toSet(),
        logs: Map<NodeId, List<LogEntry>> = emptyMap(),
        voters: ClusterConfig = ClusterConfig(ids.toSet()),
        seed: Int = 0,
        onlyOWinsFirst: Int = 0,
        budget: Int? = null,
        timers: RaftConfig = fastRaftConfig(),
        ceilings: Map<NodeId?, Int> = emptyMap(),
    ): Group {
        val updated = ids.filter { it.value.startsWith("n") }.toMutableSet()
        val config = timers.copy(random = kotlin.random.Random(RAFT_TEST_SEED + seed))
        fun knows(id: NodeId) = if (id in updated) 1 else 0
        lateinit var group: Group
        val scopes = mutableMapOf<NodeId, CoroutineScope>()
        val sim = RaftSimulation(ids, this, backgroundScope, budget, knows = ::knows) { id, transport, storage, scope ->
            scopes[id] = scope
            val own = ceilings[id]?.let { config.copy(snapshotTotalCeiling = it) } ?: config
            RaftEngine(voters, transport, storage, own, scope, onMetric = { if (it is RaftMetric.ElectionWon) group.won += id }, knows = knows(id))
        }
        group = Group(sim, this, updated, scopes)
        group.onlyOWinsFirst = onlyOWinsFirst
        sim.network.loses = group::loses
        ids.forEach { sim.crash(it) }
        logs.forEach { (id, log) ->
            sim.storages.getValue(id).saveTermAndVotedFor(log.last().term, null)
            sim.storages.getValue(id).appendEntries(log)
        }
        up.forEach { sim.restart(it) }
        return group
    }

    private suspend fun RaftSimulation.awaitTheLogOf(id: NodeId, index: Long) =
        awaitStored("$id has the log up to $index") { (storages.getValue(id).entries().lastOrNull()?.index ?: 0L) >= index }

    private suspend fun RaftSimulation.awaitStored(what: String, cond: suspend () -> Boolean) {
        repeat(500) {
            if (cond()) return
            delay(1)
        }
        throw AssertionError(dumpState(what))
    }

    private suspend fun runCatchingTransfer(block: suspend () -> Unit): String? = try {
        block()
        null
    } catch (e: LeadershipTransferException) {
        e.message
    }

    private fun entry(index: Long, command: Char, term: Long = 1, needs: Int = 0) =
        LogEntry(index, term, byteArrayOf(command.code.toByte()), needs = needs)
}
