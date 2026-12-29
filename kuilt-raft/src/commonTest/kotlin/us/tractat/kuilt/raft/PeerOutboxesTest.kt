@file:OptIn(
    kotlinx.coroutines.ExperimentalCoroutinesApi::class,
    kotlinx.serialization.ExperimentalSerializationApi::class,
)

package us.tractat.kuilt.raft

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.serialization.decodeFromByteArray
import us.tractat.kuilt.raft.internal.ForwardOutcome
import us.tractat.kuilt.raft.internal.PeerOutboxes
import us.tractat.kuilt.raft.internal.RaftMessage
import us.tractat.kuilt.raft.internal.SnapshotSender
import us.tractat.kuilt.raft.internal.raftCbor
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

/** What waits for a peer that does not read, and in which order it goes once the peer reads again. */
class PeerOutboxesTest {

    @Test
    fun aMessageForAPeerThatReadsIsWithTheTransportAtOnce() = raftRunTest {
        val rig = Rig(this)
        rig.outboxes.send(BOB, heartbeat(1))
        assertEquals(listOf<RaftMessage>(heartbeat(1)), rig.sentTo(BOB))
    }

    @Test
    fun aStoppedPeerHoldsUpOnlyItself() = raftRunTest {
        val rig = Rig(this)
        rig.stop(ALICE)
        rig.outboxes.send(ALICE, heartbeat(1))
        rig.outboxes.send(BOB, heartbeat(1))
        rig.outboxes.send(BOB, heartbeat(2))
        assertEquals(listOf<RaftMessage>(heartbeat(1), heartbeat(2)), rig.sentTo(BOB))
    }

    @Test
    fun onlyTheNewestOfAKindWaitsAndTakesThePlaceOfTheOneBefore() = raftRunTest {
        val rig = Rig(this)
        val go = rig.stop(ALICE)
        rig.outboxes.send(ALICE, heartbeat(1))
        rig.outboxes.send(ALICE, heartbeat(2))
        rig.outboxes.send(ALICE, vote)
        rig.outboxes.send(ALICE, heartbeat(3))
        go.complete(Unit)
        runCurrent()
        assertEquals(listOf(heartbeat(1), heartbeat(3), vote), rig.sentTo(ALICE))
    }

    /** Each has a caller waiting for it, and nobody sends it again. */
    @Test
    fun everyForwardedProposalAndEveryAnswerWaits() = raftRunTest {
        val rig = Rig(this)
        val go = rig.stop(ALICE)
        rig.outboxes.send(ALICE, heartbeat(1))
        val forwards = (1L..3L).map { RaftMessage.Forward(it, byteArrayOf(it.toByte())) }
        val answers = (1L..3L).map { RaftMessage.ForwardResponse(it, ForwardOutcome.NotLeader) }
        (forwards + answers).forEach { rig.outboxes.send(ALICE, it) }
        go.complete(Unit)
        runCurrent()
        assertAll(
            {
                assertEquals(
                    listOf(1L, 2L, 3L),
                    rig.sentTo(ALICE).filterIsInstance<RaftMessage.Forward>().map { it.clientRequestId },
                )
            },
            {
                assertEquals(
                    listOf(1L, 2L, 3L),
                    rig.sentTo(ALICE).filterIsInstance<RaftMessage.ForwardResponse>().map { it.clientRequestId },
                )
            },
        )
    }

    /** The engine passes a view of its own log, and goes on writing to that log. */
    @Test
    fun aWaitingMessageKeepsTheEntriesItWasGiven() = raftRunTest {
        val rig = Rig(this)
        val go = rig.stop(ALICE)
        val log = (1L..3L).mapTo(mutableListOf()) { LogEntry(it, 1L, byteArrayOf(it.toByte())) }
        rig.outboxes.send(ALICE, heartbeat(1))
        rig.outboxes.send(ALICE, heartbeat(2).copy(entries = log.subList(1, 3)))
        log.clear()
        go.complete(Unit)
        runCurrent()
        val last = rig.sentTo(ALICE).last() as RaftMessage.AppendEntries
        assertEquals(listOf(2L, 3L), last.entries.map { it.index })
    }

    /** Each begins behind the one before it, and the heartbeat behind both. */
    @Test
    fun everyBatchWaitsAndAHeartbeatStaysBehindTheBatchesItCameAfter() = raftRunTest {
        val rig = Rig(this)
        val go = rig.stop(ALICE)
        val sent = listOf(heartbeat(1), batch(1, round = 1), heartbeat(2), batch(2, round = 2), heartbeat(3), heartbeat(4))
        sent.forEach { rig.outboxes.send(ALICE, it) }
        go.complete(Unit)
        runCurrent()
        assertEquals(listOf(0L to 1L, 1L to 1L, 1L to 2L, 0L to 4L), rig.sentTo(ALICE).map { it as RaftMessage.AppendEntries; it.entries.size.toLong() to it.round })
    }

    /** If a heartbeat came before the chunk it was sent after, its answer would say that the chunk is lost ([SnapshotSender.lost]). */
    @Test
    fun aHeartbeatAndItsAnswerStayBehindTheChunkAndTheAnswerTheyCameAfter() = raftRunTest {
        val chunk = RaftMessage.InstallSnapshot(
            term = 1L, lastIncludedIndex = 9L, lastIncludedTerm = 1L, offset = 0L, data = byteArrayOf(1), done = true, round = 2L,
        )
        val chunkAnswer = RaftMessage.InstallSnapshotResponse(term = 1L, nextOffset = 1L, echoedRound = 2L)
        fun answer(round: Long) = RaftMessage.AppendEntriesResponse(term = 1L, success = false, echoedRound = round)
        val rig = Rig(this)
        val go = listOf(ALICE, BOB).map { rig.stop(it) }

        listOf(heartbeat(1), heartbeat(2), chunk, heartbeat(3), heartbeat(4)).forEach { rig.outboxes.send(ALICE, it) }
        listOf(answer(1), answer(2), chunkAnswer, answer(3), answer(4)).forEach { rig.outboxes.send(BOB, it) }
        go.forEach { it.complete(Unit) }
        runCurrent()

        assertAll(
            { assertEquals(listOf(1L, 2L, 4L), rig.sentTo(ALICE).map { (it as? RaftMessage.AppendEntries)?.round ?: (it as RaftMessage.InstallSnapshot).round }) },
            { assertEquals(listOf(answer(1), chunkAnswer, answer(4)), rig.sentTo(BOB)) },
        )
    }

    /** Within a term what a log has matched stays matched. A refusal, or an answer of another term, says nothing about that. */
    @Test
    fun anAnswerSaysNoLessThanTheOneWhosePlaceItTakes() = raftRunTest {
        fun answer(matchIndex: Long, round: Long, term: Long = 1L, success: Boolean = true) =
            RaftMessage.AppendEntriesResponse(term, success, matchIndex, echoedRound = round)

        suspend fun arrives(vararg waiting: RaftMessage): RaftMessage {
            val rig = Rig(this)
            val go = rig.stop(ALICE)
            listOf(vote, *waiting).forEach { rig.outboxes.send(ALICE, it) }
            go.complete(Unit)
            runCurrent()
            return rig.sentTo(ALICE).last()
        }
        val merged = arrives(answer(7, round = 3), answer(4, round = 4))
        val higher = arrives(answer(4, round = 3), answer(7, round = 4))
        val refused = arrives(answer(7, round = 3), answer(0, round = 4, success = false))
        val ofAnotherTerm = arrives(answer(7, round = 3), answer(4, round = 1, term = 2L))
        val behindAChunksAnswer = arrives(answer(7, round = 3), RaftMessage.InstallSnapshotResponse(1L, nextOffset = 1L, echoedRound = 3), answer(4, round = 4))
        assertAll(
            { assertEquals(answer(7, round = 4), merged) },
            { assertEquals(answer(7, round = 4), higher) },
            { assertEquals(answer(0, round = 4, success = false), refused) },
            { assertEquals(answer(4, round = 1, term = 2L), ofAnotherTerm) },
            { assertEquals(answer(7, round = 4), behindAChunksAnswer) },
        )
    }

    @Test
    fun whatIsTakenBackForOnePeerStaysForTheOther() = raftRunTest {
        val rig = Rig(this)
        val go = listOf(ALICE, BOB).map { rig.stop(it) }
        listOf(ALICE, BOB).forEach { peer ->
            listOf(heartbeat(1), batch(1, round = 1), vote, heartbeat(2)).forEach { rig.outboxes.send(peer, it) }
        }
        rig.outboxes.withdrawAppendEntries(ALICE)
        go.forEach { it.complete(Unit) }
        runCurrent()
        assertAll(
            { assertEquals(listOf(heartbeat(1), vote), rig.sentTo(ALICE)) },
            { assertEquals(4, rig.sentTo(BOB).size) },
        )
    }

    private fun batch(index: Long, round: Long) =
        heartbeat(round).copy(entries = listOf(LogEntry(index, 1L, byteArrayOf(index.toByte()))))

    @Test
    fun whatTheTransportThrowsIsReported() = raftRunTest {
        val broken = IllegalStateException("broken")
        val failures = mutableListOf<Throwable>()
        val transport = object : RaftTransport by InMemoryRaftNetwork().transport(NodeId("self")) {
            override suspend fun sendTo(peer: NodeId, message: ByteArray): Unit = throw broken
        }
        PeerOutboxes(transport, backgroundScope) { failures += it }.send(ALICE, heartbeat(1))
        assertSame(broken, failures.single())
    }

    private class Rig(test: TestScope) {
        val sent = mutableListOf<Pair<NodeId, RaftMessage>>()
        private val stopped = mutableMapOf<NodeId, CompletableDeferred<Unit>>()
        private val transport = object : RaftTransport by InMemoryRaftNetwork().transport(NodeId("self")) {
            override suspend fun sendTo(peer: NodeId, message: ByteArray) {
                stopped[peer]?.await()
                sent += peer to raftCbor.decodeFromByteArray<RaftMessage>(message)
            }
        }
        val outboxes = PeerOutboxes(transport, test.backgroundScope) { throw it }

        fun stop(peer: NodeId) = CompletableDeferred<Unit>().also { stopped[peer] = it }

        fun sentTo(peer: NodeId): List<RaftMessage> = sent.filter { it.first == peer }.map { it.second }
    }

    private companion object {
        val ALICE = NodeId("alice")
        val BOB = NodeId("bob")

        fun heartbeat(round: Long) = RaftMessage.AppendEntries(
            term = 1L,
            prevLogIndex = 0L,
            prevLogTerm = 0L,
            entries = emptyList(),
            leaderCommit = 0L,
            round = round,
        )

        val vote = RaftMessage.RequestVoteResponse(term = 1L, voteGranted = true)
    }
}
