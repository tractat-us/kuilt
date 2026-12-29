@file:OptIn(ExperimentalCoroutinesApi::class, CoreInternalApi::class)

package us.tractat.kuilt.liveness

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.CoreInternalApi
import us.tractat.kuilt.core.PeerId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

private const val KIB = 1024L
private const val MIB = KIB * KIB

/** A wait of 30 s, and of 5 minutes at most. */
class PatientWaitTest {
    private val a = PeerId("a")
    private val b = PeerId("b")
    private val arrived = mutableMapOf<PeerId, Long>()
    private var flush: suspend () -> Unit = {}

    @Test
    fun withNothingToSeeItIsThePlainTimeout() = runTest { runsOutAt(30.seconds) }

    @Test
    fun withACountThatStandsStillItIsThePlainTimeout() = runTest {
        arrived[a] = 7 * MIB
        runsOutAt(30.seconds)
    }

    @Test
    fun itReturnsTheAnswer() = runTest {
        val answer = wait().orNull {
            delay(29.seconds)
            "yes"
        }
        assertEquals("yes", answer)
        assertEquals(29_000, currentTime)
    }

    @Test
    fun theTimeStartsAgainWhenMoreBytesCome() = runTest {
        comes(a, 4 * KIB, until = 60.seconds)
        runsOutAt(90.seconds)
    }

    /** Another channel says something now and then, or all the time but little. */
    @Test
    fun aTrickleIsNoSignThatTheAnswerIsOnItsWay() = runTest {
        comes(a, 2 * KIB, until = 1000.seconds)
        runsOutAt(30.seconds)
    }

    /** A link can stand still for a while, and what it did before is no part of the average. */
    @Test
    fun aLinkThatStandsStillFor20SecondsAndGoesOnIsWaitedFor() = runTest {
        arrived[a] = 0
        backgroundScope.launch {
            delay(24.5.seconds)
            comes(a, 4 * KIB, until = 60.seconds)
        }
        runsOutAt(90.seconds)
    }

    @Test
    fun aCountThatStartsAgainFromZeroHasGrown() = runTest {
        arrived[a] = 7 * MIB
        backgroundScope.launch {
            delay(18.seconds)
            arrived[a] = 20 * KIB
        }
        runsOutAt(50.seconds)
    }

    @Test
    fun theTimeStandsStillWhileTheOwnQueueWaits() = runTest {
        arrived[a] = 0
        flush = { delay((42.seconds.inWholeMilliseconds - currentTime).coerceAtLeast(0)) }
        runsOutAt(70.seconds)
    }

    @Test
    fun theOwnQueueExcusesNothingWhereTheSeamCannotTellWhatArrives() = runTest {
        flush = { awaitCancellation() }
        runsOutAt(30.seconds)
    }

    @Test
    fun itEndsAfterTheLongestWhateverArrives() = runTest {
        comes(a, 4 * KIB, until = 1000.seconds)
        runsOutAt(5.minutes)
    }

    @Test
    fun itEndsAfterTheLongestThoughTheOwnQueueStillWaits() = runTest {
        arrived[a] = 0
        flush = { awaitCancellation() }
        runsOutAt(5.minutes)
    }

    /** 1 MiB a second from two peers together: the 32 MiB are there after 32 s, so the look at 30 s is the last that counts. */
    @Test
    fun allPeersTogetherCountForNoMoreThan32MiB() = runTest {
        comes(a, MIB / 2, until = 1000.seconds)
        comes(b, MIB / 2, until = 1000.seconds)
        runsOutAt(60.seconds)
    }

    @Test
    fun itSaysHowMuchTimeIsLeftAndNeverMoreThanTheLongest() = runTest {
        comes(a, 4 * KIB, until = 1000.seconds)
        val left = mutableListOf<Pair<Long, Duration>>()
        wait().orNull(onMoreTime = { left += currentTime / 1000 to it }) { awaitCancellation() }
        assertEquals((5L..295L step 5).map { it to minOf(30.seconds, 300.seconds - it.seconds) }, left)
    }

    @Test
    fun theAnswerIsCancelledWhenTheTimeRunsOut() = runTest {
        val cancelled = CompletableDeferred<Long>()
        wait().orNull {
            try {
                awaitCancellation()
            } finally {
                cancelled.complete(currentTime)
            }
        }
        assertEquals(30_000, cancelled.await())
    }

    private suspend fun TestScope.runsOutAt(end: Duration) {
        assertNull(wait().orNull { awaitCancellation() })
        assertEquals(end.inWholeMilliseconds, currentTime)
    }

    private fun wait() = PatientWait(30.seconds, 5.minutes, { setOf(a, b) }, { arrived[it] }) { flush() }

    /** From now on [bytes] more come from [peer] every second. Half a second beside the looks, so that no look coincides with it. */
    private fun TestScope.comes(peer: PeerId, bytes: Long, until: Duration) {
        arrived[peer] = 0
        backgroundScope.launch {
            delay(0.5.seconds)
            while (currentTime < until.inWholeMilliseconds) {
                arrived[peer] = arrived.getValue(peer) + bytes
                delay(1.seconds)
            }
        }
    }
}
