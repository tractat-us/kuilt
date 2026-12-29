@file:OptIn(CoreInternalApi::class)

package us.tractat.kuilt.core.fabric

import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.CoreInternalApi
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * The slowest network on which a link is kept: *The slowest pace that is kept* in `docs/architecture/link-stall.md`. If one of these numbers
 * changes, so does that page.
 */
class SlowestPaceTest {
    private val ann = PeerId("ann")
    private val bob = PeerId("bob")

    /** One piece has to cross in 10 s: 65,473 bytes, about 6.5 KB a second. */
    @Test
    fun withOneEndSending(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        assertEquals(mapOf(6_500 to false, 6_600 to true), listOf(6_500, 6_600).associateWith { isKept(it, bobSends = false) })
    }

    /** One piece has to cross each way, about 13 KB a second. Bob starts at the worst moment: just before Ann's first piece is in. */
    @Test
    fun withBothEndsSending(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        assertEquals(mapOf(12_900 to false, 13_200 to true), listOf(12_900, 13_200).associateWith { isKept(it, bobSends = true) })
    }

    private suspend fun TestScope.isKept(bytesPerSecond: Int, bobSends: Boolean): Boolean {
        val (left, right) = slowLink(bytesPerSecond)
        val time = StandardTestDispatcher(testScheduler) + LinkTime(testScheduler.timeSource)
        val opening = async { greeted(left, ann, time, emptySet()) }
        val bobsEnd = greeted(right, bob, time, emptySet())
        val annsEnd = opening.await()
        for (end in listOf(annsEnd, bobsEnd)) backgroundScope.launch { end.incoming.collect { } }
        sendsAllTheTime(annsEnd, bob)
        delay((MAX_PIECE_BYTES * 0.99 / bytesPerSecond).seconds)
        if (bobSends) sendsAllTheTime(bobsEnd, ann)
        delay(2.minutes)
        val kept = bob in annsEnd.peers.value && ann in bobsEnd.peers.value
        annsEnd.close()
        bobsEnd.close()
        return kept
    }

    private fun TestScope.sendsAllTheTime(from: Seam, to: PeerId) = backgroundScope.launch {
        runCatchingCancellable { while (true) from.sendTo(to, ByteArray(MAX_PIECE_BYTES)) }
    }
}
