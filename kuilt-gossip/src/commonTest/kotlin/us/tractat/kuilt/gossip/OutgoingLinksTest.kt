package us.tractat.kuilt.gossip

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What waits for a neighbour that has stopped reading, and what is dropped (#4482). */
@OptIn(ExperimentalCoroutinesApi::class)
class OutgoingLinksTest {
    private val b = PeerId("b")

    @Test
    fun aFullQueueDropsItsOldestFrames() =
        linksTest {
            val rig = rig(maxFrames = 3)
            for (i in 0..6) rig.links.offer(b, frame(i))
            rig.release()
            // 0 was already being sent, so it is not in the queue.
            assertEquals(listOf(0, 4, 5, 6), rig.sent)
        }

    @Test
    fun aQueueIsLimitedInBytesToo() =
        linksTest {
            val rig = rig(maxBytes = 100)
            for (i in 0..4) rig.links.offer(b, frame(i, size = 40))
            rig.release()
            assertEquals(listOf(0, 3, 4), rig.sent)
        }

    /** Otherwise a snapshot over the limit could never be sent to anyone who is a little behind. */
    @Test
    fun aFrameBiggerThanTheWholeLimitIsStillSent() =
        linksTest {
            val rig = rig(maxBytes = 100)
            rig.links.offer(b, frame(0))
            rig.links.offer(b, frame(1))
            rig.links.offer(b, frame(2, size = 500))
            rig.release()
            assertEquals(listOf(0, 2), rig.sent)
        }

    /** Bytes are given back as frames leave, or the limit would shrink with use. */
    @Test
    fun sentFramesNoLongerCount() =
        linksTest {
            val rig = rig(maxFrames = 2, maxBytes = 100)
            repeat(5) { round ->
                rig.hold()
                for (i in 0..2) rig.links.offer(b, frame(10 * round + i, size = 40))
                rig.release()
            }
            assertEquals((0..4).flatMap { listOf(10 * it, 10 * it + 1, 10 * it + 2) }, rig.sent)
        }

    @Test
    fun aNewerEntryTakesTheOlderOnesPlace() =
        linksTest {
            val rig = rig(maxFrames = 2, maxBytes = 100)
            rig.links.offer(b, frame(0))
            rig.links.offer(b, frame(1, size = 40), entry(author = 1, counter = 1))
            rig.links.offer(b, frame(2, size = 40), entry(author = 2, counter = 1))
            for (i in 3..9) rig.links.offer(b, frame(i, size = 40), entry(author = 1, counter = i))
            rig.release()
            assertEquals(listOf(0, 9, 2), rig.sent, "author 1 keeps its turn, and pushes nobody out")
        }

    /** Two broadcasts at once can be numbered in one order and queued in the other. */
    @Test
    fun anOlderEntryDoesNotReplaceANewerOne() =
        linksTest {
            val rig = rig()
            rig.links.offer(b, frame(0))
            rig.links.offer(b, frame(1), entry(author = 1, counter = 5))
            rig.links.offer(b, frame(2), entry(author = 1, counter = 4))
            rig.release()
            assertEquals(listOf(0, 1), rig.sent)
        }

    @Test
    fun aBarrierIsNotDroppedWithTheFramesAheadOfIt() =
        linksTest {
            val rig = rig(maxFrames = 2)
            rig.links.offer(b, frame(0))
            val waiting = backgroundScope.async { rig.links.awaitAllSent() }
            runCurrent()
            for (i in 1..5) rig.links.offer(b, frame(i))
            val early = waiting.isCompleted
            rig.release()
            assertAll(
                { assertFalse(early, "rig: 0 is still being sent") },
                { assertTrue(waiting.isCompleted) },
                { assertEquals(listOf(0, 4, 5), rig.sent) },
            )
        }

    @Test
    fun aBarrierDoesNotWaitForLaterFrames() =
        linksTest {
            val rig = rig()
            rig.links.offer(b, frame(0))
            val waiting = backgroundScope.launch { rig.links.awaitSent(b) }
            runCurrent()
            rig.links.offer(b, frame(1))
            rig.takeOne()
            assertAll(
                { assertEquals(listOf(0), rig.sent, "rig: 1 is still being sent") },
                { assertTrue(waiting.isCompleted) },
            )
        }

    @Test
    fun closingGivesUpWhatWaitsAndTakesNoMore() =
        linksTest {
            val rig = rig()
            for (i in 0..2) rig.links.offer(b, frame(i))
            val waiting = backgroundScope.async { rig.links.awaitAllSent() }
            runCurrent()
            rig.links.close()
            rig.links.offer(b, frame(3))
            rig.release()
            assertTrue(waiting.isCompleted)
            val allSent = waiting.await()
            assertAll(
                { assertFalse(allSent, "given up, not sent") },
                { assertEquals(emptyList(), rig.sent) },
            )
        }

    /** The app's scope can end without a close. */
    @Test
    fun theEndOfItsScopeEndsEverySend() =
        linksTest {
            val rig = rig()
            for (i in 0..2) rig.links.offer(b, frame(i))
            val waiting = async { rig.links.awaitAllSent() }
            runCurrent()
            backgroundScope.cancel()
            val allSent = waiting.await()
            assertAll(
                { assertEquals(1, rig.cancelled) },
                { assertFalse(allSent) },
            )
        }

    /** A fabric can throw a cancellation though nobody cancelled us. What waits behind that frame still goes. */
    @Test
    fun aCancellationOfTheFabricsOwnLosesOneFrame() =
        linksTest {
            val gate = CompletableDeferred<Unit>()
            val sent = mutableListOf<Int>()
            val links = OutgoingLinks { _, bytes ->
                gate.await()
                if (bytes[0].toInt() == 0) throw CancellationException("the fabric's own")
                sent += bytes[0].toInt()
            }
            links.open(backgroundScope)
            for (i in 0..2) links.offer(b, frame(i))
            gate.complete(Unit)
            runCurrent()
            assertEquals(listOf(1, 2), sent)
        }

    /** Here each send makes another broadcast. The caller sends one and is let go. */
    @Test
    fun aCallerIsNotKeptSendingForOthers() =
        linksTest {
            var sent = 0
            lateinit var links: OutgoingLinks
            links = OutgoingLinks { peer, _ -> if (++sent < 100) links.offer(peer, frame(sent)) }
            links.open(backgroundScope)
            links.offer(b, frame(0))
            val inTheCaller = sent
            runCurrent()
            assertAll(
                { assertEquals(1, inTheCaller) },
                { assertEquals(100, sent, "control: the rest go afterwards") },
            )
        }

    private class Rig(private val test: TestScope, maxFrames: Int, maxBytes: Long) {
        val sent = mutableListOf<Int>()
        var cancelled = 0
        private var gate = CompletableDeferred<Unit>()

        val links = OutgoingLinks(maxFrames, maxBytes) { _, bytes ->
            var done = false
            try {
                gate.await()
                done = true
            } finally {
                if (!done) cancelled++
            }
            sent += bytes[0].toInt()
        }.also { it.open(test.backgroundScope) }

        fun hold() {
            gate = CompletableDeferred()
        }

        /** Lets every send through, now and later. */
        fun release() {
            gate.complete(Unit)
            test.runCurrent()
        }

        /** Lets the send in progress through, and holds the next. */
        fun takeOne() {
            val current = gate
            hold()
            current.complete(Unit)
            test.runCurrent()
        }
    }

    private fun TestScope.rig(maxFrames: Int = 100, maxBytes: Long = 100_000) = Rig(this, maxFrames, maxBytes)

    private fun frame(id: Int, size: Int = 1) = ByteArray(size).also { it[0] = id.toByte() }

    private fun entry(author: Int, counter: Int) = RelayEntry(RelayAuthor(byteArrayOf(author.toByte())), counter.toLong())

    private fun linksTest(body: suspend TestScope.() -> Unit) =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) { body() }
}
