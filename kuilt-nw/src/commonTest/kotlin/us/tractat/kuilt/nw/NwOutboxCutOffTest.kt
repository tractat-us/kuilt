package us.tractat.kuilt.nw

import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Cutting off a replaced link against its writer finishing, in both orders (#4368).
 *
 * Every step here is one critical section in `NwSeam`, so an order of calls is an interleaving, and two orders are
 * all there are. `NwStalledPeerTest` has the timer that asks for it.
 */
class NwOutboxCutOffTest {

    private val wakes = Wakeups()
    private val frame = NwOutbox.Work.Frame(ByteArray(3))
    private val old = NwOutbox(maxQueuedBytes = 100)
    private val new = NwOutbox(maxQueuedBytes = 100)

    /** [old]'s writer has begun [frame], and [new] waits for it. */
    private fun replacedPartWay(lastPieceOut: Boolean) {
        old.offer(frame, wakes)
        assertSame(frame, old.next())
        assertEquals(NwOutbox.Piece.Go, old.startPiece(last = lastPieceOut, wakes))
        assertTrue(old.moveTo(new, wakes), "rig: the new link waits")
        assertNull(new.next(), "rig")
    }

    @Test
    fun aFrameFinishedJustBeforeTheCutOffIsNotSentAgain() {
        replacedPartWay(lastPieceOut = true)

        old.finished(wakes)
        val cutOff = old.cutOff(wakes)

        assertAll(
            { assertFalse(cutOff, "nothing waits any more, so the link keeps its goodbye") },
            { assertNull(new.next(), "nothing is sent again") },
            { assertEquals(0, new.queuedBytes) },
        )
    }

    @Test
    fun aFrameCutOffJustBeforeItsPieceReturnsIsSentAgainOnce() {
        replacedPartWay(lastPieceOut = false)

        val cutOff = old.cutOff(wakes)
        val nextPiece = old.startPiece(last = false, wakes)
        old.finished(wakes)
        val again = new.next()

        assertAll(
            { assertTrue(cutOff) },
            { assertEquals(NwOutbox.Piece.LinkGone, nextPiece) },
            { assertSame(frame, again) },
            { assertEquals(3, new.queuedBytes) },
            { assertFalse(old.cutOff(wakes), "once") },
            { assertIs<NwOutbox.Work.End>(old.next()) },
        )
        new.finished(wakes)
        assertNull(new.next())
    }

    @Test
    fun aLastPieceAlreadyOutIsNotCutOff() {
        replacedPartWay(lastPieceOut = true)

        assertFalse(old.cutOff(wakes))
        assertNull(new.next(), "the new link waits for it still")
        old.finished(wakes)
        assertEquals(0, new.queuedBytes)
    }

    @Test
    fun aBarredLastPieceIsBegunOnlyIfNothingWaits() {
        replacedPartWay(lastPieceOut = false)
        old.barLastPiece()

        val middle = old.startPiece(last = false, wakes)
        val last = old.startPiece(last = true, wakes)

        assertAll(
            { assertEquals(NwOutbox.Piece.Go, middle) },
            { assertEquals(NwOutbox.Piece.CutOff, last) },
            { assertSame(frame, new.next()) },
        )
    }

    /** The link that waited has gone too, so there is nowhere to send the frame again. The old one carries on. */
    @Test
    fun anOldLinkWhoseReplacementHasGoneIsNotCutOff() {
        replacedPartWay(lastPieceOut = false)
        old.barLastPiece()
        new.end(wakes)

        assertAll(
            { assertFalse(old.cutOff(wakes)) },
            { assertEquals(NwOutbox.Piece.Go, old.startPiece(last = true, wakes)) },
        )
    }
}
