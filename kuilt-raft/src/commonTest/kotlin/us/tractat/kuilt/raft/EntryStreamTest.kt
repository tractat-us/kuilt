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
    private val stream = EntryStream(nextIndex = 11, since = 5, patience = 1, smallest = 100, largest = 400)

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

    /** They would be about a stream that is over. */
    @Test
    fun whatWentBeforeARestartSaysNothingOfALoss() {
        startStreaming()
        stream.sent(lastIndex = 14, bytes = 10, round = 6)
        stream.restart(nextIndex = 13, since = 7)
        assertFalse(stream.accepted(matchIndex = 12, echoedRound = 6), "and the next batch is a probe after it")
        stream.sent(lastIndex = 14, bytes = 10, round = 7)
        assertAll(
            { assertNull(stream.restartAfter(refusal(conflictIndex = 13, round = 6), log)) },
            { assertFalse(stream.accepted(matchIndex = 12, echoedRound = 6)) },
            { assertEquals(12, stream.prevLogIndex, "the probe is still on its way") },
            { assertFalse(stream.takes(1)) },
        )
    }

    /** What was taken for lost was only late. So the peer has the entries, whichever copy it speaks of. */
    @Test
    fun anAnswerFromBeforeARestartCountsIfItCoversTheProbe() {
        startStreaming()
        stream.sent(lastIndex = 14, bytes = 10, round = 6)
        stream.sent(lastIndex = 16, bytes = 10, round = 6)
        stream.restart(nextIndex = 13, since = 7)
        stream.sent(lastIndex = 14, bytes = 10, round = 7)
        stream.accepted(matchIndex = 14, echoedRound = 6)
        val afterTheFirst = stream.nextIndex to stream.prevLogIndex
        stream.accepted(matchIndex = 16, echoedRound = 6)
        assertAll(
            { assertEquals(15L to 14L, afterTheFirst) },
            { assertEquals(17L to 16L, stream.nextIndex to stream.prevLogIndex) },
            { assertEquals(0, stream.bytesOnTheirWay) },
            { assertTrue(stream.takes(60), "it streams again") },
        )
    }

    @Test
    fun aHeartbeatBehindTheProbeThatIsAnsweredWithoutItSaysThatTheProbeIsLost() {
        stream.sent(lastIndex = 12, bytes = 10, round = 5)
        assertFalse(stream.accepted(matchIndex = 10, echoedRound = 5), "this heartbeat may have gone before the probe")
        assertTrue(stream.accepted(matchIndex = 10, echoedRound = 6))
    }

    @Test
    fun theWindowGrowsByWhatArrivesQuicklyIfItWasFull() {
        startStreaming()
        fill()
        stream.accepted(matchIndex = 14, echoedRound = 6)
        val notFull = stream.window
        stream.heartbeat()
        stream.accepted(matchIndex = 16, echoedRound = 6)
        assertAll(
            { assertEquals(100, notFull, "more would have fitted behind entry 14") },
            { assertEquals(150, stream.window) },
        )
    }

    @Test
    fun theWindowHasATop() {
        startStreaming()
        for (last in 13L..18L) {
            stream.sent(last, bytes = stream.window, round = 6)
            stream.accepted(last, echoedRound = 6)
        }
        assertEquals(400, stream.window)
    }

    @Test
    fun aLateAnswerOrARestartTakesTheWindowBack() {
        startStreaming()
        fill()
        stream.accepted(matchIndex = 16, echoedRound = 6)
        val grown = stream.window
        stream.sent(lastIndex = 18, bytes = 10, round = 6)
        repeat(2) { stream.heartbeat() }
        stream.accepted(matchIndex = 18, echoedRound = 6)
        val afterALateOne = stream.window
        fill(from = 18)
        stream.accepted(matchIndex = 22, echoedRound = 6)
        val grownAgain = stream.window
        stream.restart(nextIndex = 23, since = 7)
        assertAll(
            { assertEquals(listOf(200, 100, 200), listOf(grown, afterALateOne, grownAgain)) },
            { assertEquals(100, stream.window) },
            { assertEquals(0, stream.bytesOnTheirWay) },
        )
    }

    /** Then it is the way back that takes long, or the distance, and not what waits on the link before the batch. */
    @Test
    fun anAnswerIsNotLateIfABatchAloneTakesAsLong() {
        stream.sent(lastIndex = 12, bytes = 10, round = 5)
        repeat(9) { stream.heartbeat() }
        stream.accepted(matchIndex = 12, echoedRound = 5)
        fill()
        repeat(10) { stream.heartbeat() }
        stream.accepted(matchIndex = 16, echoedRound = 6)
        assertEquals(200, stream.window)
    }

    /** The way back can become slow later. So after a late answer one batch goes alone again, but not too often. */
    @Test
    fun aLateAnswerBringsABatchAloneAgain() {
        startStreaming()
        fill()
        repeat(16) { stream.heartbeat() }
        stream.accepted(matchIndex = 14, echoedRound = 6)
        val whileOthersAreOnTheirWay = stream.takes(1)
        stream.accepted(matchIndex = 16, echoedRound = 6)
        stream.sent(lastIndex = 17, bytes = 10, round = 6)
        val behindTheLoneOne = stream.takes(1)
        repeat(9) { stream.heartbeat() }
        stream.accepted(matchIndex = 17, echoedRound = 6)
        fill(from = 17)
        repeat(10) { stream.heartbeat() }
        stream.accepted(matchIndex = 21, echoedRound = 6)
        assertAll(
            { assertFalse(whileOthersAreOnTheirWay) },
            { assertFalse(behindTheLoneOne) },
            { assertEquals(200, stream.window, "ten heartbeats are not late any more") },
        )
    }

    /** A large entry takes a slow link long by itself. That says nothing of how long a batch may take. */
    @Test
    fun anEntryLargerThanTheWindowIsNoMeasureOfWhatIsLate() {
        startStreaming()
        stream.restart(nextIndex = 13, since = 7)
        stream.sent(lastIndex = 13, bytes = 1000, round = 7)
        repeat(9) { stream.heartbeat() }
        stream.accepted(matchIndex = 13, echoedRound = 7)
        stream.sent(lastIndex = 17, bytes = 100, round = 7)
        repeat(2) { stream.heartbeat() }
        stream.accepted(matchIndex = 17, echoedRound = 7)
        assertEquals(100, stream.window)
    }

    /** Two batches of 50 bytes, two entries each. The second fills the window. */
    private fun fill(from: Long = 12) {
        stream.sent(from + 2, bytes = 50, round = 6)
        stream.sent(from + 4, bytes = 50, round = 6)
    }

    private fun startStreaming() {
        stream.sent(lastIndex = 12, bytes = 10, round = 5)
        assertFalse(stream.accepted(matchIndex = 12, echoedRound = 5))
    }

    private fun refusal(conflictIndex: Long, round: Long) =
        RaftMessage.AppendEntriesResponse(term = 1, success = false, conflictIndex = conflictIndex, echoedRound = round)
}
