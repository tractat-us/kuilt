@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class, kotlinx.serialization.ExperimentalSerializationApi::class)

package us.tractat.kuilt.raft

import kotlinx.coroutines.test.TestScope
import kotlinx.serialization.encodeToByteArray
import us.tractat.kuilt.raft.internal.RaftMessage
import us.tractat.kuilt.raft.internal.raftCbor
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/**
 * What a follower takes that no leader of its own version sends (#4893).
 *
 * This version's leader sends one chunk of a snapshot and waits for the answer. A later one may send many, of any size,
 * without waiting, and more entries at once. The followers that it meets then are this one, so they have to take that now,
 * and answer so that the leader can tell what was lost and where to go on.
 *
 * The leader here is played by hand: each message has a round of its own, so an answer says which message it is to.
 */
class WhatALaterLeaderMaySendTest {
    private val state = ByteArray(5000) { it.toByte() }

    @Test
    fun chunksOfAnySizeThatDoNotWaitForAnAnswer() = raftRunTest {
        val rig = Rig(this)
        rig.chunks(0..1, 1..700, 700..4796, 4796..4800, 4800..5000)

        assertAll(
            { assertEquals(listOf(Held(1, 1), Held(700, 2), Held(4796, 3), Held(4800, 4), Held(5000, 5)), rig.answers()) },
            { assertContentEquals(state, rig.applied()) },
        )
    }

    /** Each chunk behind the gap says where the gap begins. From there the leader goes on, with chunks of another size. */
    @Test
    fun aLostChunk() = raftRunTest {
        val rig = Rig(this)
        rig.chunks(0..1000, 1000..2000, null, 3000..4000, 4000..5000)
        val behindTheGap = rig.answers()
        rig.chunks(2000..2500, 2500..5000)

        assertAll(
            { assertEquals(listOf(Held(1000, 1), Held(2000, 2), Held(2000, 4), Held(2000, 5)), behindTheGap) },
            { assertEquals(listOf(Held(2500, 6), Held(5000, 7)), rig.answers()) },
            { assertContentEquals(state, rig.applied()) },
        )
    }

    /** A chunk that comes twice, or reaches back before what the follower has, takes nothing away. */
    @Test
    fun aRepeatedChunk() = raftRunTest {
        val rig = Rig(this)
        rig.chunks(0..1000, 1000..2000, 1000..2000, 1500..3000, 2000..5000)

        assertAll(
            { assertEquals(listOf(Held(1000, 1), Held(2000, 2), Held(2000, 3), Held(2000, 4), Held(5000, 5)), rig.answers()) },
            { assertContentEquals(state, rig.applied()) },
        )
    }

    /** The first chunk always begins again, since a new leader may have other bytes for the same place in the log. */
    @Test
    fun theFirstChunkAgain() = raftRunTest {
        val rig = Rig(this)
        rig.chunks(0..1000, 1000..2000, 0..500, 2000..3000)
        val answers = rig.answers()
        rig.chunks(500..5000)

        assertAll(
            { assertEquals(listOf(Held(1000, 1), Held(2000, 2), Held(500, 3), Held(500, 4)), answers) },
            { assertContentEquals(state, rig.applied()) },
        )
    }

    /** It says that it holds nothing, whichever of the two the chunk is of. So the leader begins with the one it wants. */
    @Test
    fun aChunkOfAnotherSnapshotInBetween() = raftRunTest {
        val rig = Rig(this)
        for (other in listOf(BOUNDARY - 5, BOUNDARY + 5)) {
            rig.chunks(0..1000, 1000..2000)
            rig.chunks(1000..2000, through = other)
            rig.chunks(2000..3000)
        }
        val answers = rig.answers()
        rig.chunks(0..5000)

        assertAll(
            { assertEquals(listOf(1000L, 2000L, 0L, 0L, 1000L, 2000L, 0L, 0L), answers.map { (it as Held).bytes }) },
            { assertContentEquals(state, rig.applied()) },
        )
    }

    /** The first chunk of another snapshot takes the place of what there is. What is left of the old one changes nothing for good. */
    @Test
    fun aNewerSnapshotInTheMiddleOfOne() = raftRunTest {
        val rig = Rig(this)
        rig.chunks(0..1000, 1000..2000)
        rig.chunks(0..3000, 3000..5000, through = BOUNDARY + 5)

        assertAll(
            { assertEquals(listOf(Held(1000, 1), Held(2000, 2), Held(3000, 3), Held(5000, 4)), rig.answers()) },
            { assertEquals(BOUNDARY + 5, rig.node.commitIndex.value) },
            { assertContentEquals(state, rig.applied()) },
        )
    }

    /**
     * Another leader may have other bytes for the same place in the log. Its first chunk is lost here, so nothing says
     * that a new collection begins but the term. If the follower went on with what it has, it would install a mix.
     */
    @Test
    fun aNewLeaderWhoseFirstChunkIsLost() = raftRunTest {
        val rig = Rig(this)
        val ofTheOther = ByteArray(state.size) { -1 }
        rig.chunks(0..1000, 1000..2000, of = ofTheOther)
        rig.anotherLeads()
        rig.chunks(null, 1000..2000, 2000..3000, 3000..5000)
        val answers = rig.answers()
        val meanwhile = rig.node.commitIndex.value
        rig.chunks(0..5000)

        assertAll(
            { assertEquals(listOf(Held(1000, 1), Held(2000, 2), Held(0, 4), Held(0, 5), Held(0, 6)), answers) },
            { assertEquals(0L, meanwhile) },
            { assertContentEquals(state, rig.applied()) },
        )
    }

    /** Once it has all that a snapshot covers it says so, and does not collect any of it again. */
    @Test
    fun aChunkOfWhatTheFollowerHasAlready() = raftRunTest {
        val rig = Rig(this)
        rig.chunks(0..2500, 2500..5000)
        rig.answers()
        rig.chunks(2500..5000, 0..2500, 1000..2000)
        rig.chunks(0..2500, through = BOUNDARY - 5)

        assertEquals(listOf(Has(BOUNDARY, 3), Has(BOUNDARY, 4), Has(BOUNDARY, 5), Has(BOUNDARY - 5, 6)), rig.answers())
    }

    /** That takes nothing from a newer snapshot which is on its way. */
    @Test
    fun aChunkOfWhatTheFollowerHasInTheMiddleOfANewerSnapshot() = raftRunTest {
        val rig = Rig(this)
        rig.chunks(0..5000)
        rig.chunks(0..1000, through = BOUNDARY + 5)
        rig.chunks(0..1000, 1000..2000)
        rig.chunks(1000..5000, through = BOUNDARY + 5)

        assertAll(
            { assertEquals(listOf(Held(5000, 1), Held(1000, 2), Has(BOUNDARY, 3), Has(BOUNDARY, 4), Held(5000, 5)), rig.answers()) },
            { assertEquals(BOUNDARY + 5, rig.node.commitIndex.value) },
        )
    }

    /** Batches of 1 MiB, several at once. One is lost, and each behind it says from where on entries are missing. */
    @Test
    fun largeBatchesOfEntriesThatDoNotWaitForAnAnswer() = raftRunTest {
        val rig = Rig(this)
        rig.entries(1L..1024L, 1025L..2048L, null, 3073L..4096L)
        val behindTheGap = rig.answers()
        rig.entries(2049L..4096L)

        assertAll(
            { assertEquals(listOf(Has(1024, 1), Has(2048, 2), LacksFrom(2049, 4)), behindTheGap) },
            { assertEquals(listOf<Answer>(Has(4096, 5)), rig.answers()) },
        )
    }

    private sealed interface Answer
    private data class Held(val bytes: Long, val round: Long) : Answer
    private data class Has(val through: Long, val round: Long) : Answer
    private data class LacksFrom(val index: Long?, val round: Long) : Answer

    /** One real follower of three voters. The other two are only names, so nobody but [chunks] and [entries] speaks to it. */
    private inner class Rig(private val test: TestScope) {
        private val me = NodeId("follower")
        private val third = NodeId("third")
        private var leader = NodeId("leader")
        private var term = 1L
        private val voters = ClusterConfig(setOf(me, leader, third))
        private val sim = RaftSimulation(listOf(me), test, test.backgroundScope) { _, transport, storage, scope ->
            scope.raftNode(voters, transport, storage, patient())
        }
        private var round = 0L
        val node = sim.nodes.getValue(me)

        init {
            sim.network.recording = true
        }

        /** What comes from now on is from another voter, in the next term. */
        fun anotherLeads() {
            leader = third
            term++
        }

        /** One after another without a pause, each from one offset up to another. A null is a message that is lost. */
        suspend fun chunks(vararg parts: IntRange?, through: Long = BOUNDARY, of: ByteArray = state) = inARow(parts) { part ->
            val data = of.copyOfRange(part.first, part.last)
            RaftMessage.InstallSnapshot(
                term = term, lastIncludedIndex = through, lastIncludedTerm = 1L, offset = part.first.toLong(),
                data = data, done = part.last == of.size, round = round,
            )
        }

        suspend fun entries(vararg batches: LongRange?) = inARow(batches) { batch ->
            val before = batch.first - 1
            RaftMessage.AppendEntries(
                term = term, prevLogIndex = before, prevLogTerm = if (before == 0L) 0L else 1L,
                entries = batch.map { LogEntry(it, term = 1L, command = ByteArray(KIB)) }, leaderCommit = 0L, round = round,
            )
        }

        private suspend fun <T : Any> inARow(parts: Array<out T?>, message: (T) -> RaftMessage) {
            for (part in parts) {
                round++
                if (part != null) sim.network.deliver(leader, me, raftCbor.encodeToByteArray(message(part)))
            }
            sim.settle()
        }

        /** What the follower answered since the last call. */
        fun answers(): List<Answer> {
            val answers = sim.network.sent.mapNotNull { (_, _, m) ->
                when (m) {
                    is RaftMessage.InstallSnapshotResponse -> Held(m.nextOffset, m.echoedRound)
                    is RaftMessage.AppendEntriesResponse ->
                        if (m.success) Has(m.matchIndex, m.echoedRound) else LacksFrom(m.conflictIndex, m.echoedRound)
                    else -> null
                }
            }
            sim.network.sent.clear()
            return answers
        }

        fun applied(): ByteArray = sim.appliedState(me)
    }

    private companion object {
        const val BOUNDARY = 50L
    }
}
