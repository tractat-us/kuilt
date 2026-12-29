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
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

private const val MOST = 10
private val EXTRA_EVERY = 3.seconds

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

    /** It would wait for all five otherwise, and its link would show no progress. */
    @Test
    fun aLargeFrameThatHasWaitedGoesInWhileTheAppReadsOn(): TestResult = test {
        val inbox = inbox()
        val went = deliverAll(inbox, 2, 2, 2, 2, 2, 50, 51)
        runCurrent()
        inbox.incoming.first()
        advanceTimeBy(EXTRA_EVERY)
        val before = went.size
        runCurrent()
        val after = went.size
        advanceTimeBy(1.minutes)
        val muchLater = went.size
        inbox.incoming.first()
        runCurrent()
        assertAll(
            { assertEquals(5, before) },
            { assertEquals(6, after) },
            { assertEquals(6, muchLater, "one for each that the app takes") },
            { assertEquals(7, went.size) },
        )
    }

    @Test
    fun nothingGoesInForAnAppThatHasStopped(): TestResult = test {
        val inbox = inbox()
        backgroundScope.launch { inbox.incoming.collect { delay(Duration.INFINITE) } }
        runCurrent()
        // The app takes the first, and hangs on it.
        inbox.deliver(PEER, ByteArray(1))
        val went = deliverAll(inbox, 5, 5, 50)
        runCurrent()
        val mark = inbox.movesSoFar
        advanceTimeBy(1.minutes)
        val held = went.toList()
        val goesOn = inbox.appGoesOnSince(mark)
        assertAll(
            { assertEquals(listOf(5, 5), held) },
            { assertTrue(!goesOn) },
        )
    }

    /** Nothing has gone in, but the app has taken one. Whoever judges by [AppInbox.appGoesOnSince] sees that at once. */
    @Test
    fun anAppThatReadsWhileALargeFrameWaitsGoesOn(): TestResult = test {
        val inbox = inbox()
        deliverAll(inbox, 5, 5, 50)
        runCurrent()
        val mark = inbox.movesSoFar
        val before = inbox.appGoesOnSince(mark)
        inbox.incoming.first()
        assertAll(
            { assertTrue(!before) },
            { assertTrue(inbox.appGoesOnSince(mark)) },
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

    /** Frames from several links wait. Each has its time from when it came, so they do not add up. */
    @Test
    fun theWaitOfOneFrameIsNotAddedToThatOfTheNext(): TestResult = test {
        val inbox = inbox()
        repeat(5) { inbox.deliver(PEER, ByteArray(2)) }
        val went = mutableListOf<Int>()
        repeat(4) { backgroundScope.launch { inbox.deliver(PeerId("$it"), ByteArray(50 + it)); went += it } }
        runCurrent()
        backgroundScope.launch { inbox.incoming.collect { delay(1.seconds) } }
        advanceTimeBy(EXTRA_EVERY)
        val before = went.toList()
        advanceTimeBy(1.seconds)
        val first = went.size
        advanceTimeBy(1.seconds)
        val second = went.size
        assertAll(
            { assertEquals(emptyList(), before) },
            { assertEquals(1, first) },
            { assertEquals(2, second) },
        )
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
    fun aFrameThatDoesNotFitIsRefused(): TestResult = test {
        val inbox = inbox(Overflow.FAIL)
        inbox.deliver(PEER, ByteArray(5))
        assertFailsWith<FrameOverflow> { inbox.deliver(PEER, ByteArray(6)) }
        inbox.deliver(PEER, ByteArray(5))
        inbox.close()
        assertEquals(listOf(5, 5), inbox.incoming.toList().map { it.payloadSize })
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

    private fun inbox(overflow: Overflow = Overflow.SUSPEND, capacity: Int = DeliveryPolicy.DEFAULT_CAPACITY) =
        AppInbox(DeliveryPolicy(capacity, overflow), MOST, EXTRA_EVERY)

    /** One after another, as a link's reader does. Returns those that have gone in, as they do. */
    private fun TestScope.deliverAll(inbox: AppInbox, vararg sizes: Int): List<Int> = mutableListOf<Int>().also { went ->
        backgroundScope.launch {
            for (size in sizes) {
                inbox.deliver(PEER, ByteArray(size))
                went += size
            }
        }
    }

    private fun test(body: suspend TestScope.() -> Unit): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP, testBody = body)

    private companion object {
        val PEER = PeerId("a")
    }
}
