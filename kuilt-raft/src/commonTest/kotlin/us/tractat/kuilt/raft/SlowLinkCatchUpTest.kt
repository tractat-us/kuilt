@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.raft

import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import us.tractat.kuilt.raft.internal.RaftMessage
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private const val KIB = 1024
private const val SLOWEST = 64 * KIB / 10

/** Long enough for what a repeat would have put on the link behind the last entry to arrive, and be seen. */
private val REST_OF_THE_LINK = 30.seconds

/**
 * A node that is far behind catches up over a slow link, and the group keeps its leader meanwhile (#4833).
 *
 * The leader used to put everything the node lacks into one message, up to what the link takes in one. While that
 * message was on its way no answer came back, so CheckQuorum took the leader down, and the next leader began again.
 */
class SlowLinkCatchUpTest {
    private val v1 = NodeId("v1")
    private val v2 = NodeId("v2")
    private val v3 = NodeId("v3")

    @Test
    fun aVoterFarBehindCatchesUpUnderOneLeader() = raftRunTest {
        val sim = slowGroup(config = patient(), maxPayloadBytes = 16 * 1024 * KIB)
        sim.network.setLinkPace(v1, v2, 256 * KIB)
        sim.network.setLinkPace(v2, v1, 256 * KIB)
        fill(sim, entries = 1024, bytes = 4 * KIB, on = listOf(v1))
        val leaders = leadersOf(sim)

        sim.awaitCommit(1025, within = 60.seconds)

        assertEquals(listOf(v1), leaders, "one leader, which stays")
        assertContentEquals(sim.appliedState(v1), sim.appliedState(v2))
        sim.checkInvariants()
    }

    /**
     * The slowest pace a link promises with both ends sending (`link-stall.md`) is 64 KiB in each 10 s. Then what is on its
     * way takes as long as that to arrive, but each end hears the other all the while.
     */
    @Test
    fun atTheSlowestPaceALinkPromisesBothEndsKeepHearingEachOther() = raftRunTest {
        val sim = slowGroup(config = patient())
        sim.slowLinkTo(v2)
        fill(sim, entries = 256, bytes = KIB, on = listOf(v1))
        val leaders = leadersOf(sim)
        val heard = mapOf(v1 to mutableListOf<Long>(), v2 to mutableListOf())
        sim.network.arrived = { heard.getValue(it.to) += testScheduler.currentTime }

        sim.awaitCommit(257, within = 120.seconds)

        val silence = heard.mapValues { (_, times) -> times.zipWithNext { a, b -> (b - a).milliseconds }.max() }
        assertAll(
            { assertEquals(listOf(v1), leaders, "one leader, which stays") },
            { assertTrue(silence.values.max() < patient().electionTimeoutMin, "longest silence at each end: $silence") },
        )
    }

    /** Heartbeats pass while entries are on their way. None of them may put the same entries on the link again. */
    @Test
    fun eachEntryGoesOverTheLinkOnce() = raftRunTest {
        val sim = slowGroup(config = patient(heartbeat = 0.2.seconds))
        sim.slowLinkTo(v2)
        fill(sim, entries = 64, bytes = KIB, on = listOf(v1))
        val carried = sim.entriesArrivingAt(v2)

        sim.awaitCommit(65, within = 120.seconds)
        delay(REST_OF_THE_LINK)

        assertEquals((1L..64L).toList(), carried.filter { it <= 64 })
    }

    @Test
    fun aLearnerFarBehindCatchesUpTheSameWay() = raftRunTest {
        val config = patient(heartbeat = 0.2.seconds)
        val sim = RaftSimulation(listOf(v1, v2), this, backgroundScope) { _, transport, storage, scope ->
            scope.raftNode(ClusterConfig(voters = setOf(v1), learners = setOf(v2)), transport, storage, config)
        }
        sim.slowLinkTo(v2)
        fill(sim, entries = 64, bytes = KIB, on = listOf(v1))
        val carried = sim.entriesArrivingAt(v2)

        sim.awaitCommit(65, within = 120.seconds)
        delay(REST_OF_THE_LINK)

        assertEquals((1L..64L).toList(), carried.filter { it <= 64 })
        assertContentEquals(sim.appliedState(v1), sim.appliedState(v2))
    }

    /** The leader has sent to this node before, and entries were still on their way to it when it went. */
    @Test
    fun aVoterThatComesBackCatchesUpTheSameWay() = raftRunTest {
        val sim = slowGroup(config = patient(heartbeat = 0.2.seconds), n = 3)
        val leader = sim.awaitLeader(within = 30.seconds)
        val leaderId = sim.idOf(leader)
        val away = sim.nodeIds.first { it != leaderId }
        sim.awaitCommit(1)
        sim.slowLinkTo(away)
        val leaders = leadersOf(sim)
        sim.partitionOff(away)
        sim.crash(away)
        repeat(64) { leader.propose(ByteArray(KIB) { _ -> it.toByte() }) }
        val carried = sim.entriesArrivingAt(away)

        sim.heal()
        sim.restart(away)
        sim.awaitCommit(65, within = 120.seconds)
        delay(REST_OF_THE_LINK)

        assertAll(
            { assertEquals((2L..65L).toList(), carried) },
            { assertEquals(listOf(leaderId), leaders, "one leader, which stays") },
        )
        assertContentEquals(sim.appliedState(leaderId), sim.appliedState(away))
    }

    @Test
    fun aHealthyVoterBesideTheSlowOneGetsItsEntriesAtOnce() = raftRunTest {
        val sim = slowGroup(config = patient(), n = 3)
        fill(sim, entries = 256, bytes = KIB, on = listOf(v1, v2))
        sim.slowLinkTo(v3)
        val leader = sim.awaitLeader(within = 30.seconds)
        val healthy = listOf(v1, v2).single { it != sim.idOf(leader) }

        val took = (1..20).map {
            val start = testScheduler.currentTime
            val entry = leader.propose(ByteArray(KIB))
            sim.awaitTrue("the healthy voter has ${entry.index}") { sim.nodes.getValue(healthy).commitIndex.value >= entry.index - 1 }
            delay(0.5.seconds)
            testScheduler.currentTime - start - 500
        }

        assertAll(
            { assertTrue(sim.nodes.getValue(v3).commitIndex.value < 257, "rig: v3 is still behind") },
            { assertTrue(took.max() <= 2, "milliseconds until the healthy voter had each entry: $took") },
        )
    }

    /** An entry goes whole, whatever its size, and it holds up nothing behind it. */
    @Test
    fun anEntryLargerThanABatchGoesAlone() = raftRunTest {
        val sim = slowGroup(config = patient())
        fill(sim, entries = 5, bytes = KIB, on = listOf(v1)) { if (it == 3L) 100 * KIB else KIB }
        sim.network.recording = true

        sim.awaitCommit(6, within = 30.seconds)

        val batches = sim.network.sent.filter { it.to == v2 }.map { s -> s.entries().map { it.index } }
        assertTrue(listOf(3L) in batches, "batches: $batches")
        val atOnce = sim.network.sent.filter { it.to == v2 }.sumOf { s -> s.entries().sumOf { it.command.size } }
        assertEquals(104 * KIB, atOnce, "and once")
        assertContentEquals(sim.appliedState(v1), sim.appliedState(v2))
    }

    /** A batch can go down with a link that is replaced. The leader is not told, and has to send it again. */
    @Test
    fun aLostBatchIsSentAgain() = raftRunTest {
        val sim = slowGroup(config = patient())
        fill(sim, entries = 64, bytes = KIB, on = listOf(v1))
        val leaders = leadersOf(sim)
        var lost = 0
        sim.network.loses = { s -> (s.to == v2 && s.entries().any { it.index == 40L } && lost < 2).also { if (it) lost++ } }

        sim.awaitCommit(65, within = 30.seconds)

        assertAll(
            { assertEquals(2, lost, "rig: the batch was lost twice") },
            { assertEquals(listOf(v1), leaders, "one leader, which stays") },
        )
        assertContentEquals(sim.appliedState(v1), sim.appliedState(v2))
    }

    /**
     * Only the way back is slow: an answer takes three heartbeats. Then the answer to a heartbeat takes the place of the
     * probe's, which still waits. If it did not say what that one did, the leader would take each probe for lost.
     */
    @Test
    fun aProbeWhoseAnswerWaitsIsNotTakenForLost() = raftRunTest {
        val sim = slowGroup(config = RaftConfig(expectVirtualTime = true, random = Random(RAFT_TEST_SEED)))
        fill(sim, entries = 64, bytes = KIB, on = listOf(v1))
        sim.network.loses = { it.entries().isNotEmpty() }
        sim.awaitTrue("v1 leads", within = 30.seconds) { sim.nodes.getValue(v1).role.value is RaftRole.Leader }
        sim.network.setLinkPace(v2, v1, bytesPerSecond = 400, window = 1)
        listOf(v1 to v2, v2 to v1).forEach { (from, to) -> sim.network.setLinkLatency(from, to, 5.milliseconds) }
        delay(120)
        sim.network.loses = null

        sim.awaitCommit(65, within = 5.seconds)
    }

    /** Fifteen batches behind the lost one are refused. The leader begins again once, and only what was on its way goes twice. */
    @Test
    fun oneLossInAFullWindowIsOneRestart() = raftRunTest {
        val sim = slowGroup(config = patient())
        sim.network.setLinkPace(v1, v2, 256 * KIB)
        sim.network.setLinkPace(v2, v1, 256 * KIB)
        fill(sim, entries = 256, bytes = KIB, on = listOf(v1))
        var lost = 0
        sim.network.loses = { s -> (lost == 0 && s.to == v2 && s.entries().firstOrNull()?.index == 91L).also { if (it) lost++ } }
        sim.network.recording = true

        sim.awaitCommit(257, within = 30.seconds)

        val sent = sim.network.sent.filter { it.to == v2 }.flatMap { s -> s.entries().map { it.index } }.filter { it <= 256 }
        val again = sent.size - 256
        val restarts = sent.zipWithNext().count { (a, b) -> b <= a }
        assertAll(
            { assertEquals(1, lost, "rig: a batch was lost") },
            { assertEquals(1, restarts) },
            { assertTrue(again in 48..64 + 90, "$again KiB went twice. The window begins at 64, and grew by no more than the 90 that had arrived") },
        )
        assertContentEquals(sim.appliedState(v1), sim.appliedState(v2))
    }

    /** A link that is replaced can bring a late message out of its place. That may cost a batch more, and nothing else. */
    @Test
    fun twoMessagesInTheWrongOrderAreMadeGood() = raftRunTest {
        val sim = slowGroup(config = patient())
        fill(sim, entries = 128, bytes = KIB, on = listOf(v1))
        val leaders = leadersOf(sim)
        val late = mutableListOf<InMemoryRaftNetwork.Sent>()
        sim.network.loses = { s ->
            (late.isEmpty() && s.to == v2 && s.entries().firstOrNull()?.index in 40L..60L).also { if (it) late += s }
        }
        backgroundScope.launch {
            sim.awaitTrue("the later one is there", within = 30.seconds) { late.isNotEmpty() }
            delay(3.seconds)
            val m = late.single().message as RaftMessage.AppendEntries
            sim.deliverAppendEntries(v2, v1, m.term, m.prevLogIndex, m.prevLogTerm, m.entries, m.leaderCommit, m.round)
        }

        sim.awaitCommit(129, within = 30.seconds)
        delay(REST_OF_THE_LINK)
        val more = sim.nodes.getValue(v1).propose(byteArrayOf(1))
        sim.awaitCommit(more.index, within = 30.seconds)

        assertAll(
            { assertEquals(1, late.size, "rig: one message came late") },
            { assertEquals(listOf(v1), leaders, "one leader, which stays") },
        )
        assertContentEquals(sim.appliedState(v1), sim.appliedState(v2))
    }

    /** The voter has entries of an older term where the leader has others. They go, and none of them is ever committed. */
    @Test
    fun aTailOfAnotherTermIsReplaced() = raftRunTest {
        val sim = slowGroup(config = patient())
        sim.slowLinkTo(v2)
        fill(sim, entries = 10, bytes = KIB, on = listOf(v1, v2))
        sim.storages.getValue(v2).appendEntries((11L..80L).map { LogEntry(it, term = 1L, command = "never".encodeToByteArray()) })
        sim.storages.getValue(v1).saveTerm(2L)
        sim.storages.getValue(v1).appendEntries((11L..60L).map { LogEntry(it, term = 2L, command = ByteArray(KIB) { 2 }) })

        sim.awaitCommit(61, within = 120.seconds)

        assertContentEquals(sim.appliedState(v1), sim.appliedState(v2))
        sim.checkInvariants()
    }

    /** A learner may have only a log in memory. The leader still remembers what it once took. */
    @Test
    fun aNodeThatComesBackWithoutItsLogIsFilledAgain() = raftRunTest {
        val config = patient()
        val stores = mutableListOf<InMemoryRaftStorage>()
        val sim = RaftSimulation(listOf(v1, v2), this, backgroundScope) { id, transport, storage, scope ->
            val own = if (id == v2) InMemoryRaftStorage().also { stores += it } else storage
            scope.raftNode(ClusterConfig(voters = setOf(v1), learners = setOf(v2)), transport, own, config)
        }
        fill(sim, entries = 256, bytes = KIB, on = listOf(v1))
        sim.awaitCommit(257, within = 30.seconds)

        sim.crash(v2)
        sim.restart(v2)
        sim.awaitCommit(257, within = 30.seconds)

        assertAll({ assertEquals(2, stores.size, "rig: the second start had a new storage") })
        assertContentEquals(sim.appliedState(v1), sim.appliedState(v2))
    }

    /** What was on its way in an earlier leadership is forgotten: the same node leads again and fills the voter. */
    @Test
    fun aLeaderThatIsElectedAgainBeginsAnew() = raftRunTest {
        val sim = slowGroup(config = patient())
        sim.network.setLinkPace(v1, v2, 32 * KIB)
        sim.network.setLinkPace(v2, v1, 32 * KIB)
        fill(sim, entries = 256, bytes = KIB, on = listOf(v1))
        val leaders = leadersOf(sim)
        sim.awaitTrue("the stream runs", within = 30.seconds) { leaders.size == 1 }
        delay(3.seconds)
        sim.partitionOff(v2)
        sim.awaitTrue("the leader steps down", within = 60.seconds) { sim.leader() == null }
        sim.heal()

        sim.awaitTrue("all of it is committed", within = 120.seconds) {
            sim.nodes.values.all { it.commitIndex.value >= 257 }
        }

        assertAll({ assertEquals(listOf(v1, v1), leaders) })
        assertContentEquals(sim.appliedState(v1), sim.appliedState(v2))
    }

    /** The first message is held by the link, so the others wait with the leader. A restart takes them back. */
    @Test
    fun whatStillWaitsWhenTheStreamBeginsAgainIsNotSent() = raftRunTest {
        val sim = slowGroup(config = patient(), n = 3)
        val leader = sim.awaitLeader(within = 30.seconds)
        val leaderId = sim.idOf(leader)
        val held = sim.nodeIds.first { it != leaderId }
        sim.awaitCommit(1, within = 10.seconds)
        sim.network.recording = true
        sim.network.stopReading(leaderId, held)
        repeat(20) { leader.propose(ByteArray(KIB) { _ -> it.toByte() }) }

        val term = sim.storages.getValue(leaderId).term()
        sim.deliverAppendEntriesResponse(to = leaderId, from = held, term = term, echoedRound = sim.network.lastRound())
        sim.settle()
        sim.network.resume(leaderId, held)
        sim.awaitCommit(21, on = listOf(held), within = 30.seconds)

        val sent = sim.network.sent.filter { it.to == held }.flatMap { s -> s.entries().map { it.index } }
        assertEquals(listOf(2L) + (2L..21L), sent, "only the one that the link held goes twice")
    }

    @Test
    fun whatStillWaitsWhenTheLeaderStepsDownIsNotSent() = raftRunTest {
        val sim = slowGroup(config = patient(), n = 3)
        val leader = sim.awaitLeader(within = 30.seconds)
        val leaderId = sim.idOf(leader)
        val held = sim.nodeIds.first { it != leaderId }
        sim.awaitCommit(1, within = 10.seconds)
        sim.network.recording = true
        sim.network.stopReading(leaderId, held)
        repeat(20) { leader.propose(ByteArray(KIB)) }

        val term = sim.storages.getValue(leaderId).term()
        sim.deliverAppendEntriesResponse(to = leaderId, from = held, term = term + 1)
        sim.awaitTrue("the leader steps down") { leader.role.value !is RaftRole.Leader }
        sim.network.resume(leaderId, held)
        sim.settle()

        val sent = sim.network.sent.filter { it.from == leaderId && it.to == held && it.message is RaftMessage.AppendEntries }
        assertEquals(1, sent.size, "only the one that the link held")
    }

    /** Answers to entries that were on their way before the read say nothing about the leader's standing after it. */
    @Test
    fun aReadIsAnsweredOnlyByWhatWasSentAfterIt() = raftRunTest {
        val sim = slowGroup(config = patient())
        sim.slowLinkTo(v2)
        fill(sim, entries = 10, bytes = KIB, on = listOf(v1))
        val leader = sim.awaitLeader(within = 30.seconds)
        sim.awaitCommit(11, within = 60.seconds)
        sim.network.recording = true
        var arrived = 0L
        sim.network.arrived = { s -> (s.message as? RaftMessage.AppendEntries)?.let { if (s.to == v2) arrived = maxOf(arrived, it.round) } }
        repeat(100) { backgroundScope.launch { leader.propose(ByteArray(KIB)) } }
        delay(1.seconds)
        val before = sim.network.lastRound()

        leader.readIndex()

        assertTrue(arrived > before, "the newest round that arrived is $arrived, and $before was sent before the read")
    }

    /** The leader drops a prefix of its log while that is on its way, and then a part of it is lost. */
    @Test
    fun aSnapshotTakesOverWhenWhatWasLostIsCompactedAway() = raftRunTest {
        val sim = slowGroup(config = patient(), n = 3)
        sim.slowLinkTo(v3, pace = 32 * KIB)
        fill(sim, entries = 100, bytes = KIB, on = listOf(v1, v2))
        val leader = sim.awaitLeader(within = 30.seconds)
        val leaderId = sim.idOf(leader)
        var lost = 0
        sim.network.loses = { s -> (lost == 0 && s.to == v3 && s.entries().any { it.index == 50L }).also { if (it) lost++ } }
        sim.awaitTrue("a batch is lost", within = 60.seconds) { lost == 1 }
        val installs = sim.collectInstalls(v3)
        val through = 90L
        leader.snapshots.value = Snapshot(through, sim.stateBytes(leaderId, through))
        sim.awaitTrue("the prefix is gone") { leader.compactionFloor.value == through }

        val last = leader.propose(byteArrayOf(9))
        sim.awaitCommit(last.index, within = 120.seconds)

        assertAll(
            { assertEquals(listOf(through), installs.map { it.snapshot.throughIndex }) },
            { assertContentEquals(sim.appliedState(leaderId), sim.appliedState(v3)) },
        )
    }

    /** Timings for a slow link: two heartbeats and more within the shortest election timeout. */
    private fun patient(heartbeat: Duration = 2.seconds) = RaftConfig(
        electionTimeoutMin = 5.seconds,
        electionTimeoutMax = 8.seconds,
        heartbeatInterval = heartbeat,
        expectVirtualTime = true,
        random = Random(RAFT_TEST_SEED),
    )

    private fun TestScope.slowGroup(config: RaftConfig, maxPayloadBytes: Int? = null, n: Int = 2) =
        raftSim(this, backgroundScope, n = n, config = config, maxPayloadBytes = maxPayloadBytes)

    private fun RaftSimulation.idOf(node: RaftNode) = nodes.entries.first { it.value === node }.key

    /** Every link to and from [node] at [pace], by default the slowest that a link promises. */
    private fun RaftSimulation.slowLinkTo(node: NodeId, pace: Int = SLOWEST) = nodeIds.filter { it != node }.forEach {
        network.setLinkPace(it, node, pace)
        network.setLinkPace(node, it, pace)
    }

    /** The index of each entry that comes out of a link to [node], in order, each as often as it comes. */
    private fun RaftSimulation.entriesArrivingAt(node: NodeId): List<Long> {
        val indices = mutableListOf<Long>()
        network.arrived = { s -> if (s.to == node) indices += s.entries().map { it.index } }
        return indices
    }

    /** The newest heartbeat round that a leader has sent. Needs `recording`. */
    private fun InMemoryRaftNetwork.lastRound(): Long = sent.mapNotNull { it.message as? RaftMessage.AppendEntries }.maxOf { it.round }

    private fun InMemoryRaftNetwork.Sent.entries(): List<LogEntry> = (message as? RaftMessage.AppendEntries)?.entries.orEmpty()

    /** Gives the nodes [on] a log of term 1. Call it before anything suspends: the nodes read their storage when they first run. */
    private suspend fun fill(sim: RaftSimulation, entries: Int, bytes: Int, on: List<NodeId>, sizeOf: (Long) -> Int = { bytes }) {
        val log = (1L..entries).map { LogEntry(it, term = 1L, command = ByteArray(sizeOf(it)) { _ -> it.toByte() }) }
        sim.nodeIds.forEach { sim.storages.getValue(it).saveTerm(1L) }
        on.forEach { sim.storages.getValue(it).appendEntries(log) }
    }

    /** Every node that became the leader, in order. */
    private fun TestScope.leadersOf(sim: RaftSimulation): List<NodeId> {
        val leaders = mutableListOf<NodeId>()
        sim.nodes.forEach { (id, node) ->
            backgroundScope.launch { node.role.collect { if (it is RaftRole.Leader) leaders += id } }
        }
        return leaders
    }
}
