package us.tractat.kuilt.gossip

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Swatch
import us.tractat.kuilt.test.FakeSeam
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant

/**
 * A roster change whose jitter draw fails is applied without the delay, and the next one is still taken (#1803).
 *
 * The draw is the one step there that runs code the view does not own: the caller's [Random].
 */
@OptIn(ExperimentalCoroutinesApi::class)
class GossipViewRosterPumpTest {
    private val self = PeerId("self")
    private val a = PeerId("a")
    private val b = PeerId("b")

    @Test
    fun aThrowFromOneDrawLosesNeitherThatRosterChangeNorTheNext() = runTest {
        val random = FailingOnce()
        val roster = MutableStateFlow(setOf(self, a))
        val view =
            GossipView(
                selfId = self,
                seam = FakeSeam(self),
                roster = roster,
                rawIncoming = MutableSharedFlow<Swatch>().asSharedFlow(),
                random = random,
                clock = { Instant.fromEpochMilliseconds(testScheduler.currentTime) },
            )
        view.start(backgroundScope)
        settle()
        assertEquals(1, random.failures, "the first draw must have failed")
        assertEquals(setOf(a), view.active.value, "the change whose draw failed was lost")

        roster.value = setOf(self, a, b)
        settle()

        assertEquals(setOf(a, b), view.active.value, "the next roster change was not taken")
    }

    private fun TestScope.settle() {
        advanceTimeBy(GossipView.DEFAULT_JITTER.endInclusive.inWholeMilliseconds + 1)
        runCurrent()
    }

    /** Fails its first draw, then draws the lowest value every time. */
    private class FailingOnce : Random() {
        var failures = 0
            private set

        override fun nextBits(bitCount: Int): Int {
            if (failures == 0) {
                failures++
                error("no entropy")
            }
            return 0
        }
    }
}
