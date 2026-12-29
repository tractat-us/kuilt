package us.tractat.kuilt.raft

import us.tractat.kuilt.raft.internal.LogPosition
import us.tractat.kuilt.raft.internal.SnapshotSender
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** What [SnapshotSender] knows of the chunk that is on its way, and what it reads from the answers to heartbeats (#4893). */
internal class SnapshotSenderOnItsWayTest {
    private val peer = NodeId("f1")
    private val meta = SnapshotMeta(lastIncludedIndex = 42L, lastIncludedTerm = 3L)

    /** A snapshot of ten bytes, in chunks of four, whose first is on its way since round 5. */
    private suspend fun sender(): SnapshotSender {
        val storage = InMemoryRaftStorage()
        storage.saveSnapshot(meta, ByteArray(10))
        return SnapshotSender(storage) { _, _ -> 4 }.also { assertEquals(0L, it.offsetSentIn(round = 5L)) }
    }

    private suspend fun SnapshotSender.offsetSentIn(round: Long) =
        nextChunk(peer, storedIndex = meta.lastIncludedIndex, storedConfig = null, round = round)?.offset

    @Test
    fun noChunkGoesWhileOneIsOnItsWay() = raftRunTest {
        val sender = sender()

        val meanwhile = sender.offsetSentIn(round = 6L)
        val answer = sender.onAck(peer, 4L, echoedRound = 5L)

        assertAll(
            { assertNull(meanwhile) },
            { assertEquals(SnapshotSender.AckOutcome.SendNext, answer) },
        )
        assertEquals(4L, sender.offsetSentIn(round = 6L))
    }

    /** A heartbeat of the chunk's own round can have gone before it. */
    @Test
    fun onlyTheAnswerToALaterRoundShowsThatAChunkIsLost() = raftRunTest {
        val sender = sender()

        assertEquals(listOf(false, false, true), listOf(4L, 5L, 6L).map { sender.lost(peer, echoedRound = it) })
        assertEquals(0L, sender.offsetSentIn(round = 8L))
        assertEquals(listOf(false, true), listOf(8L, 9L).map { sender.lost(peer, echoedRound = it) }, "the copy counts from its own round")
    }

    /** The first copy was only late. Its answer says that the peer has the chunk, and the second copy's says nothing new. */
    @Test
    fun twoCopiesOfAChunkBringTheNextOneOnce() = raftRunTest {
        val sender = sender()
        sender.lost(peer, echoedRound = 6L)
        sender.offsetSentIn(round = 6L)

        val toTheFirst = sender.onAck(peer, 4L, echoedRound = 5L)
        val afterTheFirst = sender.offsetSentIn(round = 7L)
        val toTheSecond = sender.onAck(peer, 4L, echoedRound = 6L)
        val afterTheSecond = sender.offsetSentIn(round = 8L)

        assertAll(
            { assertEquals(SnapshotSender.AckOutcome.SendNext, toTheFirst) },
            { assertEquals(4L, afterTheFirst) },
            { assertEquals(SnapshotSender.AckOutcome.Stale, toTheSecond) },
            { assertNull(afterTheSecond, "the next chunk is on its way") },
        )
    }

    /** What the peer held before that copy went is no news, and less than that may no longer be so. */
    @Test
    fun anAnswerToAnEarlierCopyThatSaysNothingNewDoesNotCount() = raftRunTest {
        val sender = sender()
        sender.lost(peer, echoedRound = 6L)
        sender.offsetSentIn(round = 6L)

        val answer = sender.onAck(peer, 0L, echoedRound = 5L)
        val afterIt = sender.offsetSentIn(round = 7L)

        assertAll(
            { assertEquals(SnapshotSender.AckOutcome.Stale, answer) },
            { assertNull(afterIt) },
        )
    }

    /** Then the copy that is on its way does not matter any more. */
    @Test
    fun anAnswerToAnEarlierCopyOfTheLastChunkEndsTheTransfer() = raftRunTest {
        val sender = sender()
        sender.lost(peer, echoedRound = 6L)
        sender.offsetSentIn(round = 6L)

        assertEquals(SnapshotSender.AckOutcome.Complete(42L), sender.onAck(peer, 10L, echoedRound = 5L))
    }

    @Test
    fun aPeerThatHasTheEndOfTheSnapshotNeedsNoMoreOfIt() = raftRunTest {
        val sender = sender()

        sender.reached(peer, matchIndex = 41L)
        val before = sender.goingTo(peer)
        sender.reached(peer, matchIndex = 42L)

        assertAll(
            { assertEquals(LogPosition(term = 3L, index = 42L), before) },
            { assertNull(sender.goingTo(peer)) },
            { assertEquals(false, sender.lost(peer, echoedRound = 9L)) },
        )
    }
}
