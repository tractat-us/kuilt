package us.tractat.kuilt.core.composite

import kotlinx.coroutines.Job
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** One link's queue, with no coroutines: the test is the writer. */
class PlyLinkTest {
    // The moment between a writer taking a frame and saying which coroutine sends it, which only real threads reach.
    @Test
    fun aFrameWithdrawnBeforeItsSendIsKnownIsStillCancelled() = interrupted { link, copy, wakes -> link.withdraw(copy, wakes) }

    @Test
    fun aLinkThatEndsBeforeItsSendIsKnownStillCancelsIt() = interrupted { link, _, wakes -> link.end(wakes) }

    private fun interrupted(interrupt: (PlyLink, PlyLink.Copy, Wakeups) -> Unit) {
        val link = PlyLink(PeerId("peer"), name = 1, hello = { byteArrayOf(0) })
        val copy = PlyLink.Copy(byteArrayOf(1), number = 1, far = 1, recipient = SendCall().Recipient())
        val send = Job()
        val wakes = Wakeups()
        link.offer(copy, wakes)
        assertSame(copy.bytes, link.next(wakes))
        interrupt(link, copy, wakes)
        link.underWay(send, wakes)
        wakes.run()
        assertTrue(send.isCancelled)
    }

    /** A caller that is cancelled again and again while a ply is stalled must not fill the queue with marks. */
    @Test
    fun theMarksOfWithdrawnFramesDoNotPileUp() {
        val link = link()
        link.start(from = 1, first = 1, far = RUN, Wakeups())
        val copies = List(100) { link.queued(number = it + 1L) }
        copies.forEach { link.withdraw(it, Wakeups()) }
        link.queued(number = 101)
        assertEquals(listOf("start 101 first 1", "data 101"), link.given())
    }

    @Test
    fun marksForTwoRunsStayApart() {
        val link = link()
        link.withdraw(link.queued(number = 4, far = RUN), Wakeups())
        link.withdraw(link.queued(number = 9, far = RUN + 1), Wakeups())
        assertEquals(listOf("start 5 first 0", "start 10 first 0"), link.given())
    }

    /** The peer must know where the link starts before it is given a frame. Another ply may carry them meanwhile. */
    @Test
    fun framesBehindARefusedStartAreRefusedTooAndLeaveMarks() {
        val link = link()
        link.start(from = 1, first = 1, far = RUN, Wakeups())
        val behind = List(2) { link.queued(number = it + 1L) }
        link.next(Wakeups())
        val before = behind.map { it.settled }
        Wakeups().also { link.finished(takenByPly = false, it) }.run()
        val after = behind.map { it.settled }
        val untilRetried = link.given()
        link.queued(number = 3)
        assertAll(
            { assertEquals(listOf(false, false), before) },
            { assertEquals(listOf(true, true), after, "their callers are let go") },
            { assertEquals(emptyList(), untilRetried) },
            { assertEquals(listOf("start 3 first 1", "data 3"), link.given()) },
        )
    }

    // What should have it tried again can come while the ply is still refusing it (#4557).
    @Test
    fun aRetryDuringARefusedSendIsNotLost() = triedAgain { retry(it) }

    @Test
    fun aHelloDuringARefusedSendHasItTriedAgain() = triedAgain { greet(it) }

    @Test
    fun aFrameDuringARefusedSendHasItTriedAgain() = triedAgain { queued(number = 1) }

    private fun triedAgain(meanwhile: PlyLink.(Wakeups) -> Unit) {
        val link = link()
        link.greet(Wakeups())
        val tries = List(3) { round ->
            link.next(Wakeups()).also {
                if (round == 0) link.meanwhile(Wakeups())
                link.finished(takenByPly = false, Wakeups())
            }
        }
        assertEquals(listOf(true, true, false), tries.map { it != null }, "once more, and not for ever")
    }

    private val calls = mutableMapOf<PlyLink.Copy, SendCall>()

    /** Whether the call that made this copy may return. */
    private val PlyLink.Copy.settled: Boolean get() = calls.getValue(this).settled.isCompleted

    private fun link() = PlyLink(PeerId("bob"), name = 1, hello = { ByteArray(0) })

    private fun PlyLink.queued(number: Long, far: Long = RUN): PlyLink.Copy {
        val call = SendCall()
        val copy = PlyLink.Copy(PlyFrame.encode(PlyFrame.Data(number, far, frame(1))), number, far, call.Recipient())
        calls[copy] = call
        offer(copy, Wakeups())
        call.seal(Wakeups())
        return copy
    }

    private fun PlyLink.given() = generateSequence { next(Wakeups())?.also { finished(takenByPly = true, Wakeups()) } }.map {
        when (val frame = PlyFrame.decode(it)) {
            is PlyFrame.Start -> "start ${frame.from} first ${frame.first}"
            is PlyFrame.Data -> "data ${frame.number}"
            is PlyFrame.Hello -> "hello"
        }
    }.toList()

    private companion object {
        const val RUN = 7L
    }
}
