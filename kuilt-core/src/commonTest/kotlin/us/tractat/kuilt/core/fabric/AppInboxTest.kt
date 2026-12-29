@file:OptIn(ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.core.fabric

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.FrameOverflow
import us.tractat.kuilt.core.Overflow
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

private const val MOST = 10
private val SIGN_EVERY = 3.seconds

/** The inbox is limited in bytes as well (#4897). Here it holds 10 of them, and a frame is told by its size. */
class AppInboxTest {
    @Test
    fun itHoldsSoManyBytesAndTheNextFrameWaits(): TestResult = test {
        val inbox = inbox()
        val went = deliverAll(inbox, 4, 6, 1)
        runCurrent()
        val atOnce = went.toList()
        inbox.incoming.first()
        runCurrent()
        assertAll(
            { assertEquals(listOf(4, 6), atOnce) },
            { assertEquals(listOf(4, 6, 1), went) },
        )
    }

    @Test
    fun aLargerFrameGoesInAloneAndTheNextWaits(): TestResult = test {
        val inbox = inbox()
        val went = deliverAll(inbox, 50, 1)
        runCurrent()
        val atOnce = went.toList()
        val read = inbox.incoming.first().payloadSize
        runCurrent()
        assertAll(
            { assertEquals(listOf(50), atOnce) },
            { assertEquals(50, read) },
            { assertEquals(listOf(50, 1), went) },
        )
    }

    /** Its far end hears of no progress otherwise, since the frame has to wait until the app has read all five. */
    @Test
    fun whileALargeFrameWaitsItsLinkIsToldThatTheAppGoesOn(): TestResult = test {
        val inbox = inbox()
        var signs = 0
        val went = deliverAll(inbox, 2, 2, 2, 2, 2, 50) { signs++ }
        runCurrent()
        inbox.incoming.first()
        advanceTimeBy(SIGN_EVERY)
        val before = signs
        runCurrent()
        val after = signs
        advanceTimeBy(1.minutes)
        val muchLater = signs
        inbox.incoming.first()
        runCurrent()
        val atOnce = signs
        inbox.incoming.first()
        runCurrent()
        assertAll(
            { assertEquals(listOf(0, 1), listOf(before, after)) },
            { assertEquals(1, muchLater, "the app has taken nothing since") },
            { assertEquals(2, atOnce, "the sign was due") },
            { assertEquals(2, signs, "there is some time between two of them") },
            { assertEquals(5, went.size, "the frame itself waits for all that is before it") },
        )
    }

    /** The timer has ended by then, and the next frame that waits starts it again. */
    @Test
    fun aLinkThatWaitsMuchLaterHasSignsToo(): TestResult = test {
        val inbox = inbox()
        val signs = mutableListOf<Int>()
        repeat(2) { round ->
            deliverAll(inbox, 5, 5, MOST) { signs += round }
            runCurrent()
            inbox.incoming.first()
            advanceTimeBy(SIGN_EVERY + 1.milliseconds)
            repeat(2) { inbox.incoming.first() }
            advanceTimeBy(1.minutes)
        }
        assertEquals(listOf(0, 1), signs)
    }

    @Test
    fun nothingGoesInForAnAppThatHasStopped(): TestResult = test {
        val inbox = inbox()
        backgroundScope.launch { inbox.incoming.collect { delay(Duration.INFINITE) } }
        runCurrent()
        // The app takes the first, and hangs on it.
        inbox.deliver(PEER, ByteArray(1))
        var signs = 0
        val went = deliverAll(inbox, 5, 5, 50) { signs++ }
        runCurrent()
        val mark = inbox.progress.takenSoFar
        advanceTimeBy(1.minutes)
        val held = went.toList()
        val goesOn = inbox.progress.goesOnSince(mark)
        assertAll(
            { assertEquals(0, signs) },
            { assertEquals(listOf(5, 5), held) },
            { assertTrue(!goesOn) },
        )
    }

    /** Nothing has gone in, but the app has taken one. Whoever judges by [AppProgress.goesOnSince] sees that at once. */
    @Test
    fun anAppThatReadsWhileALargeFrameWaitsGoesOn(): TestResult = test {
        val inbox = inbox()
        deliverAll(inbox, 5, 5, 50)
        runCurrent()
        val mark = inbox.progress.takenSoFar
        val before = inbox.progress.goesOnSince(mark)
        inbox.incoming.first()
        assertAll(
            { assertTrue(!before) },
            { assertTrue(inbox.progress.goesOnSince(mark)) },
        )
    }

    /** A frame that waits for a place among the frames takes no bytes meanwhile. */
    @Test
    fun aFrameThatWaitsForAPlaceTakesNoBytes(): TestResult = test {
        val inbox = inbox(capacity = 2)
        val went = deliverAll(inbox, 1, 1, 2, 8)
        runCurrent()
        val atOnce = went.size
        repeat(2) { inbox.incoming.first() }
        runCurrent()
        assertAll(
            { assertEquals(2, atOnce) },
            { assertEquals(4, went.size) },
        )
    }

    /** Several links wait, and only the first of them is next. */
    @Test
    fun everyLinkThatWaitsHasSigns(): TestResult = test {
        val inbox = inbox()
        repeat(5) { inbox.deliver(PEER, ByteArray(2)) }
        val signs = mutableMapOf<Int, Int>()
        repeat(4) { backgroundScope.launch { inbox.deliver(PeerId("$it"), ByteArray(50)) { signs[it] = (signs[it] ?: 0) + 1 } } }
        runCurrent()
        backgroundScope.launch { inbox.incoming.collect { delay(2_500.milliseconds) } }
        advanceTimeBy(SIGN_EVERY * 3 + 1.milliseconds)
        assertEquals((0..3).associateWith { 3 }, signs)
    }

    /** A reader that goes away takes at most the frame it was given, and its room is free. */
    @Test
    fun whatAReaderWasGivenAsItWentAwayTakesNoRoom(): TestResult = test {
        val inbox = inbox()
        val reader = backgroundScope.launch { inbox.incoming.collect {} }
        runCurrent()
        inbox.deliver(PEER, ByteArray(MOST))
        reader.cancel()
        runCurrent()
        val went = deliverAll(inbox, 1, MOST - 1, 2)
        runCurrent()
        assertEquals(listOf(1, MOST - 1), went)
    }

    @Test
    fun theOldestAreDroppedUntilTheNextFits(): TestResult = test {
        val inbox = inbox(Overflow.DROP_OLDEST)
        for (size in listOf(4, 5, 1, 6)) inbox.deliver(PEER, ByteArray(size))
        inbox.close()
        assertEquals(listOf(1, 6), inbox.incoming.toList().map { it.payloadSize })
    }

    @Test
    fun theLatestIsDroppedIfItDoesNotFit(): TestResult = test {
        val inbox = inbox(Overflow.DROP_LATEST)
        for (size in listOf(4, 5, 6, 1)) inbox.deliver(PEER, ByteArray(size))
        inbox.close()
        assertEquals(listOf(4, 5, 1), inbox.incoming.toList().map { it.payloadSize })
    }

    @Test
    fun aFrameThatDoesNotFitIsRefusedAndTheReasonSaysWhichLimitItWas(): TestResult = test {
        val inbox = inbox(Overflow.FAIL)
        inbox.deliver(PEER, ByteArray(5))
        val bytes = assertFailsWith<FrameOverflow> { inbox.deliver(PEER, ByteArray(6)) }
        inbox.deliver(PEER, ByteArray(5))
        inbox.close()
        val left = inbox.incoming.toList().map { it.payloadSize }
        val full = inbox(Overflow.FAIL, capacity = 1).also { it.deliver(PEER, ByteArray(1)) }
        val frames = assertFailsWith<FrameOverflow> { full.deliver(PEER, ByteArray(1)) }
        assertAll(
            { assertEquals("the app has 5 bytes to read, and 6 more are over the limit of 10", bytes.message) },
            { assertEquals("the app has 1 frames to read, which is the limit", frames.message) },
            { assertEquals(listOf(5, 5), left) },
        )
    }

    /** The app is ready, and has not run since it was given the first. */
    @Test
    fun nothingIsDroppedWhileTheAppWaitsForFrames(): TestResult = test {
        for (overflow in listOf(Overflow.DROP_OLDEST, Overflow.DROP_LATEST, Overflow.FAIL)) {
            val inbox = inbox(overflow)
            val got = mutableListOf<Int>()
            backgroundScope.launch { inbox.incoming.collect { got += it.payloadSize } }
            runCurrent()
            inbox.deliver(PEER, ByteArray(50))
            inbox.deliver(PEER, ByteArray(51))
            runCurrent()
            assertEquals(listOf(50, 51), got, "$overflow")
        }
    }

    @Test
    fun closeLetsGoOfTheFramesThatWaitForBytes(): TestResult = test {
        val inbox = inbox()
        val waits = List(3) { launch { inbox.deliver(PEER, ByteArray(MOST)) } }
        runCurrent()
        inbox.close()
        waits.forEach { it.join() }
        assertEquals(1, inbox.incoming.toList().size)
    }

    /** An app that asks for more frames gets more bytes. */
    @Test
    fun theLimitInBytesGoesByTheFrames() = assertEquals(
        listOf(4L shl 20, 4L shl 20, 64L shl 20, (Int.MAX_VALUE - 1) * 16_384L),
        listOf(1, DeliveryPolicy.DEFAULT_CAPACITY, 4096, Int.MAX_VALUE - 1).map(::unreadBytesFor),
    )

    private fun TestScope.inbox(overflow: Overflow = Overflow.SUSPEND, capacity: Int = DeliveryPolicy.DEFAULT_CAPACITY) =
        AppInbox(DeliveryPolicy(capacity, overflow), MOST.toLong(), AppProgress(backgroundScope, SIGN_EVERY))

    /** One after another, as a link's reader does. Returns those that have gone in, as they do. */
    private fun TestScope.deliverAll(inbox: AppInbox, vararg sizes: Int, onAppGoesOn: () -> Unit = {}): List<Int> = mutableListOf<Int>().also { went ->
        backgroundScope.launch {
            for (size in sizes) {
                inbox.deliver(PEER, ByteArray(size), onAppGoesOn)
                went += size
            }
        }
    }

    private fun test(body: suspend TestScope.() -> Unit): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP, testBody = body)

    private companion object {
        val PEER = PeerId("a")
    }
}
