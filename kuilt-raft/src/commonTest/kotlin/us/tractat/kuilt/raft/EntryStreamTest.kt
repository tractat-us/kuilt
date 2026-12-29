package us.tractat.kuilt.raft

import us.tractat.kuilt.raft.internal.EntryStream
import us.tractat.kuilt.raft.internal.RaftMessage
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What one peer's [EntryStream] says of the answers it is told of. Its first entry is 11, its messages count from round 5. */
class EntryStreamTest {
    private val stream = EntryStream(nextIndex = 11, since = 5, window = 100)

    /** The leader's log: entries 1 to 40, all of term 1. */
    private val log = (1L..40L).map { LogEntry(it, term = 1L, command = byteArrayOf()) }

    @Test
    fun aProbeGoesAloneAndHeartbeatsBeginWhereItDoes() {
        assertTrue(stream.takes(10))
        stream.sent(lastIndex = 12, bytes = 10, round = 5)
        assertAll(
            { assertFalse(stream.takes(1)) },
            { assertEquals(10, stream.prevLogIndex) },
        )
    }

    @Test
    fun onceThePeerHasTheProbeEachMessageBeginsBehindTheOneBefore() {
        startStreaming()
        assertEquals(12, stream.prevLogIndex)
        stream.sent(lastIndex = 14, bytes = 60, round = 6)
        assertAll(
            { assertEquals(14, stream.prevLogIndex) },
            { assertEquals(13, stream.nextIndex) },
            { assertTrue(stream.takes(40), "up to the window") },
            { assertFalse(stream.takes(41), "and not past it") },
        )
    }

    @Test
    fun anAnswerMakesRoomForWhatItCovers() {
        startStreaming()
        stream.sent(lastIndex = 14, bytes = 60, round = 6)
        stream.sent(lastIndex = 16, bytes = 40, round = 6)
        assertFalse(stream.accepted(matchIndex = 14, echoedRound = 6))
        assertAll(
            { assertEquals(40, stream.bytesOnTheirWay) },
            { assertEquals(15, stream.nextIndex) },
            { assertEquals(16, stream.prevLogIndex) },
        )
    }

    @Test
    fun anEntryLargerThanTheWindowGoesWhenNothingElseIsOnItsWay() {
        startStreaming()
        assertTrue(stream.takes(1000))
        stream.sent(lastIndex = 13, bytes = 10, round = 6)
        assertFalse(stream.takes(1000))
        stream.accepted(matchIndex = 13, echoedRound = 6)
        assertTrue(stream.takes(1000))
    }

    @Test
    fun aRefusalInAStreamBeginsAgainWithWhatThePeerIsNotKnownToHave() {
        startStreaming()
        stream.sent(lastIndex = 14, bytes = 10, round = 6)
        stream.sent(lastIndex = 16, bytes = 10, round = 6)
        assertEquals(13, stream.restartAfter(refusal(conflictIndex = 13, round = 6), log))
    }

    @Test
    fun aRefusalOfTheProbeGoesBackInTheLog() {
        stream.sent(lastIndex = 12, bytes = 10, round = 5)
        assertEquals(4, stream.restartAfter(refusal(conflictIndex = 4, round = 5), log))
    }

    /** A peer that has lost its log refuses the stream and then the probe. */
    @Test
    fun aPeerThatLostWhatItOnceTookIsFollowedBack() {
        startStreaming()
        stream.sent(lastIndex = 14, bytes = 10, round = 6)
        stream.restart(checkNotNull(stream.restartAfter(refusal(conflictIndex = 1, round = 6), log)), since = 7)
        stream.restart(checkNotNull(stream.restartAfter(refusal(conflictIndex = 1, round = 7), log)), since = 8)
        stream.sent(lastIndex = 2, bytes = 10, round = 8)
        stream.accepted(matchIndex = 2, echoedRound = 8)
        assertEquals(3, stream.nextIndex, "and not behind the 12 that it had before")
    }

    @Test
    fun answersToWhatWentBeforeARestartSayNothing() {
        startStreaming()
        stream.sent(lastIndex = 14, bytes = 10, round = 6)
        stream.restart(nextIndex = 13, since = 7)
        stream.sent(lastIndex = 14, bytes = 10, round = 7)
        assertAll(
            { assertNull(stream.restartAfter(refusal(conflictIndex = 13, round = 6), log)) },
            { assertFalse(stream.accepted(matchIndex = 12, echoedRound = 6)) },
            { assertFalse(stream.accepted(matchIndex = 14, echoedRound = 6)) },
            { assertEquals(12, stream.prevLogIndex, "the probe is still on its way") },
            { assertFalse(stream.takes(1)) },
        )
    }

    @Test
    fun aHeartbeatBehindTheProbeThatIsAnsweredWithoutItSaysThatTheProbeIsLost() {
        stream.sent(lastIndex = 12, bytes = 10, round = 5)
        assertFalse(stream.accepted(matchIndex = 10, echoedRound = 5), "this heartbeat may have gone before the probe")
        assertTrue(stream.accepted(matchIndex = 10, echoedRound = 6))
    }

    private fun startStreaming() {
        stream.sent(lastIndex = 12, bytes = 10, round = 5)
        assertFalse(stream.accepted(matchIndex = 12, echoedRound = 5))
    }

    private fun refusal(conflictIndex: Long, round: Long) =
        RaftMessage.AppendEntriesResponse(term = 1, success = false, conflictIndex = conflictIndex, echoedRound = round)
}
