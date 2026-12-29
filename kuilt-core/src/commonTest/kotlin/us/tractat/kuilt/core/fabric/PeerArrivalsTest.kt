@file:OptIn(ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.core.fabric

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.Overflow
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** One peer's links in a line, and the frames of the newer ones held. The links here are plain names. */
class PeerArrivalsTest {
    private val peer = PeerId("a")

    /**
     * One window of the smallest frames is still unread on the old link, and the app needs almost four hours for them. The far end hears all
     * the time that the app goes on.
     */
    @Test
    fun theHoldDoesNotGrowHoweverLongTheAppTakes(): TestResult = test {
        val tail = 4_032
        var signs = 0
        val rig = rig(capacity = 256)
        rig.arrivals.joinLast("old")
        rig.arrivals.joinLast("new")
        backgroundScope.launch {
            repeat(tail) { rig.arrivals.take("old", frame(it)) }
            rig.arrivals.leave("old")
        }
        backgroundScope.launch { generateSequence(tail) { it + 1 }.forEach { rig.arrivals.take("new", frame(it)) { signs++ } } }
        runCurrent()
        rig.appTakesOneEvery(3_400.milliseconds)
        var most = 0
        while (rig.got.size <= tail) {
            advanceTimeBy(1.seconds)
            runCurrent()
            most = maxOf(most, rig.arrivals.heldFrames)
        }
        assertAll(
            { assertEquals(256, most) },
            { assertTrue(signs in tail - 5..tail + 5, "$signs signs") },
            { assertEquals((0..tail).toList(), rig.got, "in order") },
        )
    }

    /** Nothing is left for the app to read, since the older link is slow. That is not an app that has stopped. */
    @Test
    fun aFullHoldGivesSignsWhileTheAppHasNothingToRead(): TestResult = test {
        val rig = rig(capacity = 2)
        rig.appTakesOneEvery(Duration.ZERO)
        rig.arrivals.joinLast("old")
        rig.arrivals.joinLast("new")
        var signs = 0
        backgroundScope.launch { repeat(9) { rig.arrivals.take("new", frame(it)) { signs++ } } }
        advanceTimeBy(10.seconds + 10.milliseconds)
        runCurrent()
        assertAll(
            { assertEquals(2, rig.arrivals.heldFrames) },
            { assertEquals(3, signs, "one for each third of the bound") },
            { assertEquals(emptyList(), rig.got) },
        )
    }

    @Test
    fun aFullHoldGivesNoSignsForAnAppThatHasStopped(): TestResult = test {
        val rig = rig(capacity = 2)
        rig.arrivals.joinLast("old")
        rig.arrivals.joinLast("new")
        var signs = 0
        for (link in listOf("old", "new")) backgroundScope.launch { repeat(9) { rig.arrivals.take(link, frame(it)) { signs++ } } }
        advanceTimeBy(60.seconds)
        runCurrent()
        assertAll({ assertEquals(2, rig.arrivals.heldFrames) }, { assertEquals(0, signs) })
    }

    /** Each frame here is 3 bytes with its header (#4897). */
    @Test
    fun theHoldIsLimitedInBytesToo(): TestResult = test {
        val rig = rig(capacity = 256, maxBytes = 10)
        rig.appTakesOneEvery(Duration.ZERO)
        rig.arrivals.joinLast("old")
        rig.arrivals.joinLast("new")
        backgroundScope.launch { repeat(9) { rig.arrivals.take("new", frame(it)) } }
        runCurrent()
        val atOnce = rig.arrivals.heldFrames
        advanceTimeBy(3_400.milliseconds)
        val later = rig.arrivals.heldFrames
        rig.arrivals.leave("old")
        runCurrent()
        assertAll(
            { assertEquals(3, atOnce) },
            { assertEquals(3, later) },
            { assertEquals(3, rig.full.first(), "it is told that the hold is full") },
            { assertEquals((0 until 9).toList(), rig.got) },
        )
    }

    @Test
    fun whatTheAppHasTakesNoRoomInTheHold(): TestResult = test {
        val rig = rig(capacity = 256, maxBytes = 10)
        rig.appTakesOneEvery(Duration.ZERO)
        val held = List(3) { round -> rig.fillsBehindAnOlderLink(round, bytesEach = 3).also { rig.arrivals.leave("old$round") } }
        assertAll({ assertEquals(listOf(3, 3, 3), held) }, { assertEquals(listOf(3, 3, 3), rig.full, "it is told each time that the hold is full") })
    }

    /** The app's own policy refuses the first, and the rest goes with it. */
    @Test
    fun whatTheAppRefusedTakesNoRoomInTheHold(): TestResult = test {
        val rig = rig(DeliveryPolicy(capacity = 1, overflow = Overflow.FAIL), capacity = 256, maxBytes = 10)
        rig.arrivals.joinLast("first")
        rig.arrivals.take("first", frame(0))
        rig.arrivals.leave("first")
        val held = List(3) { round -> rig.fillsBehindAnOlderLink(round, bytesEach = 3).also { rig.arrivals.leave("old$round") } }
        assertEquals(listOf(3, 3, 3), held)
    }

    @Test
    fun aFrameLargerThanTheHoldGoesInAlone(): TestResult = test {
        val rig = rig(capacity = 256, maxBytes = 10)
        assertEquals(1, rig.fillsBehindAnOlderLink(0, bytesEach = 11))
    }

    /** What arrives while the hold empties goes behind it, and a full hold is told of once. */
    @Test
    fun framesThatComeWhileTheHoldEmptiesGoBehindIt(): TestResult = test {
        val rig = rig(capacity = 5)
        rig.arrivals.joinLast("old")
        rig.arrivals.joinLast("new")
        backgroundScope.launch { repeat(20) { rig.arrivals.take("new", frame(it)) } }
        runCurrent()
        rig.appTakesOneEvery(1.seconds)
        rig.arrivals.leave("old")
        advanceTimeBy(30.seconds)
        runCurrent()
        assertAll(
            { assertEquals((0 until 20).toList(), rig.got) },
            { assertEquals(listOf(5), rig.full) },
        )
    }

    /** Three links, and each waits for all that are older. A link that opens late may be older than others that wait. */
    @Test
    fun eachLinkWaitsForEveryOlderOne(): TestResult = test {
        val rig = rig(capacity = 9)
        rig.appTakesOneEvery(Duration.ZERO)
        rig.arrivals.joinLast("2")
        rig.arrivals.joinLast("3")
        rig.arrivals.joinBefore(live = "3", link = "1") { it > "1" }
        for (link in listOf("3", "2", "1")) rig.arrivals.take(link, frame(link.toInt()))
        runCurrent()
        val first = rig.got.toList()
        rig.arrivals.leave("2")
        runCurrent()
        val stillWaiting = rig.got.toList()
        rig.arrivals.leave("1")
        runCurrent()
        assertAll(
            { assertEquals(listOf(1), first) },
            { assertEquals(listOf(1), stillWaiting, "the oldest link is still open") },
            { assertEquals(listOf(1, 2, 3), rig.got) },
        )
    }

    /** A broadcast that had picked link 2 just before the swap: its frame lands behind the goodbye. */
    @Test
    fun aFrameBehindTheGoodbyeKeepsItsPlace(): TestResult = test {
        val rig = rig(capacity = 9)
        rig.appTakesOneEvery(Duration.ZERO)
        for (link in listOf("1", "2", "3")) rig.arrivals.joinLast(link)
        rig.arrivals.take("3", frame(5))
        rig.arrivals.take("2", frame(2))
        rig.arrivals.leave("2")
        rig.arrivals.take("2", frame(3))
        rig.arrivals.take("1", frame(1))
        rig.arrivals.leave("1")
        runCurrent()
        assertEquals(listOf(1, 2, 3, 5), rig.got)
    }

    /** Its link leaves the line while the frame waits for room. */
    @Test
    fun aFrameBehindTheGoodbyeDoesNotWaitForEver(): TestResult = test {
        val rig = rig(capacity = 1)
        for (link in listOf("1", "2", "3")) rig.arrivals.joinLast(link)
        rig.arrivals.take("3", frame(3))
        rig.arrivals.leave("2")
        val late = backgroundScope.launch { rig.arrivals.take("2", frame(2)) }
        runCurrent()
        val before = late.isCompleted
        rig.appTakesOneEvery(Duration.ZERO)
        rig.arrivals.leave("1")
        runCurrent()
        assertAll(
            { assertEquals(false, before, "rig: the hold is full") },
            { assertTrue(late.isCompleted) },
            { assertEquals(setOf(2, 3), rig.got.toSet()) },
        )
    }

    private class Rig(private val scope: TestScope, private val inbox: AppInbox, val arrivals: PeerArrivals<String>, val full: List<Int>) {
        val got = mutableListOf<Int>()

        /** Nine frames come on a new link while an older one is open. Returns how many the hold takes. */
        fun fillsBehindAnOlderLink(round: Int, bytesEach: Int): Int {
            scope.runCurrent()
            arrivals.joinLast("old$round")
            arrivals.joinLast("new$round")
            val sending = scope.backgroundScope.launch { repeat(9) { arrivals.take("new$round", ByteArray(bytesEach)) } }
            scope.runCurrent()
            sending.cancel()
            arrivals.leave("new$round")
            return arrivals.heldFrames
        }

        fun appTakesOneEvery(pause: Duration) = scope.backgroundScope.launch {
            inbox.incoming.collect {
                got += it.toByteArray().let { b -> (b[0].toInt() and 0xFF) or ((b[1].toInt() and 0xFF) shl 8) }
                delay(pause)
            }
        }
    }

    private fun TestScope.rig(
        policy: DeliveryPolicy = DeliveryPolicy(capacity = 1),
        capacity: Int,
        maxBytes: Long = unreadBytesFor(capacity),
    ): Rig {
        val inbox = AppInbox(policy, maxBytes, AppProgress(backgroundScope, 10.seconds / 3), MeshWire.TYPE_BYTES)
        val full = mutableListOf<Int>()
        return Rig(this, inbox, PeerArrivals(peer, capacity, maxBytes, inbox, backgroundScope, onFull = { frames, _ -> full += frames }), full)
    }

    private fun frame(n: Int): ByteArray = MeshWire.encodeData(byteArrayOf(n.toByte(), (n shr 8).toByte()))

    private fun test(body: suspend TestScope.() -> Unit): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP, testBody = body)
}
