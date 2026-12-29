@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.raft

import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import us.tractat.kuilt.raft.internal.RaftMessage
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private const val CHUNK = 16L * KIB

/** The offsets of the chunks that a snapshot of 96 entries of 1 KiB goes in. */
private val EACH_ONCE = (0L..5L).map { it * CHUNK }

/**
 * A node that needs a snapshot gets it over a slow link in the time that its bytes take, each chunk once (#4893).
 *
 * The leader used to send the chunk that was on its way again at every heartbeat. Over a link that carries less than a
 * chunk in each heartbeat interval most of what arrived was a repeat.
 */
class SlowLinkSnapshotTest {
    private val v1 = NodeId("v1")
    private val v2 = NodeId("v2")
    private val v3 = NodeId("v3")

    @Test
    fun eachChunkGoesOverTheLinkOnce() = raftRunTest {
        val (sim, leader) = groupWithASnapshotFor(v3)
        val leaders = leadersOf(sim)
        val heard = mapOf(v1 to mutableListOf<Long>(), v2 to mutableListOf(), v3 to mutableListOf())
        val offsets = mutableListOf<Long>()
        sim.network.arrived = { s ->
            heard.getValue(s.to) += testScheduler.currentTime
            s.chunk()?.let { offsets += it.offset }
        }
        val start = testScheduler.currentTime

        sim.heal()
        sim.awaitCommit(97, within = 120.seconds)
        val took = (testScheduler.currentTime - start).milliseconds
        delay(REST_OF_THE_LINK)

        val silence = listOf(sim.idOf(leader), v3).associateWith { id -> heard.getValue(id).zipWithNext { a, b -> (b - a).milliseconds }.max() }
        assertAll(
            { assertEquals(EACH_ONCE, offsets) },
            { assertTrue(took < 20.seconds, "96 KiB take 15 s at this pace. It took $took") },
            { assertEquals(listOf(sim.idOf(leader)), leaders, "one leader, which stays") },
            { assertTrue(silence.values.max() < patient().electionTimeoutMin, "longest silence at each end: $silence") },
            { assertContentEquals(sim.appliedState(sim.idOf(leader)), sim.appliedState(v3)) },
        )
        sim.checkInvariants()
    }

    @Test
    fun aLostChunkIsSentAgain() = raftRunTest {
        val (sim, leader) = groupWithASnapshotFor(v3)
        val sent = sim.chunksSentTo(v3, losingFirst = { s -> s.chunk()?.offset == 2 * CHUNK })

        sim.heal()
        sim.awaitCommit(97, within = 120.seconds)
        delay(REST_OF_THE_LINK)

        assertAll(
            { assertEquals((EACH_ONCE + 2 * CHUNK).sorted(), sent.map { it.offset }) },
            { assertContentEquals(sim.appliedState(sim.idOf(leader)), sim.appliedState(v3)) },
        )
    }

    /** The answer is lost, and not the chunk. The leader cannot tell, and sends the chunk again. */
    @Test
    fun aLostAnswerCostsOneChunk() = raftRunTest {
        val (sim, leader) = groupWithASnapshotFor(v3)
        val sent = sim.chunksSentTo(v3, losingFirst = { s -> s.answer()?.nextOffset == 3 * CHUNK })

        sim.heal()
        sim.awaitCommit(97, within = 120.seconds)
        delay(REST_OF_THE_LINK)

        assertAll(
            { assertEquals((EACH_ONCE + 2 * CHUNK).sorted(), sent.map { it.offset }) },
            { assertContentEquals(sim.appliedState(sim.idOf(leader)), sim.appliedState(v3)) },
        )
    }

    /** The node has the whole snapshot then, and keeps no part of it. A heartbeat tells the leader so. */
    @Test
    fun aLostLastAnswerDoesNotBringTheSnapshotAgain() = raftRunTest {
        val (sim, leader) = groupWithASnapshotFor(v3)
        val sent = sim.chunksSentTo(v3, losingFirst = { s -> s.answer()?.nextOffset == 6 * CHUNK })
        val installs = sim.collectInstalls(v3)

        sim.heal()
        sim.awaitCommit(97, within = 120.seconds)
        delay(REST_OF_THE_LINK)

        assertAll(
            { assertEquals(EACH_ONCE, sent.map { it.offset }) },
            { assertEquals(listOf(96L), installs.map { it.snapshot.throughIndex }) },
            { assertContentEquals(sim.appliedState(sim.idOf(leader)), sim.appliedState(v3)) },
        )
    }

    /** A node keeps the parts of a snapshot in memory only. So one that starts again begins at the first chunk. */
    @Test
    fun aNodeThatStartsAgainMeanwhileGetsItFromTheStart() = raftRunTest {
        val (sim, leader) = groupWithASnapshotFor(v3)
        val sent = sim.chunksSentTo(v3)

        sim.heal()
        sim.awaitTrue("half of it is there", within = 60.seconds) { sent.size == 4 }
        sim.crash(v3)
        sim.restart(v3)
        sim.awaitCommit(97, within = 120.seconds)
        delay(REST_OF_THE_LINK)

        assertAll(
            { assertEquals(EACH_ONCE.take(4) + EACH_ONCE, sent.map { it.offset }) },
            { assertContentEquals(sim.appliedState(sim.idOf(leader)), sim.appliedState(v3)) },
        )
    }

    /** The one on its way is finished first. The leader has only its name by then, and no longer its last entry. */
    @Test
    fun aNewerSnapshotGoesAfterTheOneOnItsWay() = raftRunTest {
        val (sim, leader) = groupWithASnapshotFor(v3)
        val leaderId = sim.idOf(leader)
        val whole = sim.nodeIds.single { it != leaderId && it != v3 }   // it keeps its log, so it can say what the state is
        val sent = sim.chunksSentTo(v3, losingFirst = { s -> s.answer()?.nextOffset == 6 * CHUNK })
        val installs = sim.collectInstalls(v3)

        sim.heal()
        sim.awaitTrue("a part of it is there", within = 60.seconds) { sent.size == 3 }
        repeat(16) { leader.propose(ByteArray(KIB) { _ -> it.toByte() }) }
        leader.snapshots.value = Snapshot(110L, sim.stateBytes(whole, 110L))
        sim.awaitTrue("the leader keeps the newer one") { leader.compactionFloor.value == 110L }
        sim.awaitCommit(113, within = 120.seconds)
        delay(REST_OF_THE_LINK)

        val (older, newer) = sent.partition { it.lastIncludedIndex == 96L }
        assertAll(
            { assertEquals(EACH_ONCE, older.map { it.offset }) },
            { assertEquals((0L..6L).map { it * CHUNK }, newer.map { it.offset }) },
            { assertEquals(listOf(96L, 110L), installs.map { it.snapshot.throughIndex }) },
            { assertContentEquals(sim.appliedState(leaderId), sim.appliedState(v3)) },
        )
        sim.checkInvariants()
    }

    /** The leader here did not make the snapshot: it got it from the leader before it. */
    @Test
    fun aSnapshotThatIsSentOnGoesOnceToo() = raftRunTest {
        val (sim, first) = groupWithASnapshotFor(v3)
        sim.heal()
        sim.awaitCommit(97, within = 120.seconds)
        val gone = sim.idOf(first)
        val other = sim.nodeIds.single { it != gone && it != v3 }
        sim.crash(gone)
        sim.crash(other)
        sim.storages.getValue(other).truncateFrom(0L)   // it comes back with nothing
        val sent = sim.chunksSentTo(other)

        sim.restart(other)
        val second = sim.awaitLeader(among = setOf(v3, other), within = 60.seconds)
        sim.awaitCommit(98, on = setOf(v3, other), within = 120.seconds)
        delay(REST_OF_THE_LINK)

        assertAll(
            { assertEquals(v3, sim.idOf(second), "rig: the node that got the snapshot leads") },
            { assertEquals(EACH_ONCE, sent.map { it.offset }) },
            { assertContentEquals(sim.appliedState(v3), sim.appliedState(other)) },
        )
    }

    /** [behind] is cut off and has nothing. The two others have 96 entries of 1 KiB, and their leader keeps only a snapshot of them. */
    private suspend fun TestScope.groupWithASnapshotFor(behind: NodeId): Pair<RaftSimulation, RaftNode> {
        val sim = slowGroup(config = patient(), n = 3)
        val others = sim.nodeIds.filter { it != behind }
        sim.slowLinkTo(behind)
        sim.partitionOff(behind)
        fill(sim, entries = 96, bytes = KIB, on = others)
        val leader = sim.awaitLeader(among = others.toSet(), within = 30.seconds)
        sim.awaitCommit(97, on = others.toSet(), within = 30.seconds)
        leader.snapshots.value = Snapshot(96L, sim.stateBytes(sim.idOf(leader), 96L))
        sim.awaitTrue("the leader keeps only the snapshot") { leader.compactionFloor.value == 96L }
        return sim to leader
    }

    /**
     * Every chunk that is sent to [node], in order, the lost ones too. The network loses one message, the first that
     * [losingFirst] picks.
     */
    private fun RaftSimulation.chunksSentTo(
        node: NodeId,
        losingFirst: (InMemoryRaftNetwork.Sent) -> Boolean = { false },
    ): List<RaftMessage.InstallSnapshot> {
        val chunks = mutableListOf<RaftMessage.InstallSnapshot>()
        var lost = false
        network.loses = { s ->
            if (s.to == node) s.chunk()?.let { chunks += it }
            (!lost && losingFirst(s)).also { lost = lost || it }
        }
        return chunks
    }

    private fun InMemoryRaftNetwork.Sent.chunk() = message as? RaftMessage.InstallSnapshot

    private fun InMemoryRaftNetwork.Sent.answer() = message as? RaftMessage.InstallSnapshotResponse
}
