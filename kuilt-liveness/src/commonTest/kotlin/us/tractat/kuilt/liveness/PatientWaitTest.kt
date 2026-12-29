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

    /** A sixth of 2 s is no whole number of milliseconds, and a delay rounds up. */
    @Test
    fun aTimeoutThatDoesNotDivideEvenlyIsKeptToTheMillisecond() = runTest {
        assertNull(wait(timeout = 2.seconds).orNull { awaitCancellation() })
        assertEquals(2_000, currentTime)
    }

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
    fun theTimeStandsStillWhileTheQuestionIsStillHere() = runTest {
        arrived[a] = 0
        flush = { delay(42.seconds) }
        runsOutAt(70.seconds, asksAt = listOf(0.seconds))
    }

    /** As on a mesh, where a send returns once the link has taken the frame. */
    @Test
    fun soItDoesWhileTheSendItselfWaits() = runTest {
        arrived[a] = 0
        runsOutAt(70.seconds, asksAt = listOf(0.seconds)) { delay(42.seconds) }
    }

    /** This end goes on sending, so its queue is never empty. The question has gone after 12 s. */
    @Test
    fun whatIsSentAfterTheQuestionIsNoExcuse() = runTest {
        arrived[a] = 0
        var flushes = 0
        flush = {
            flushes++
            delay(12.seconds)
        }
        runsOutAt(40.seconds, asksAt = listOf(0.seconds))
        assertEquals(1, flushes, "one flush for one question")
    }

    /** A joiner says Hello, and later answers the challenge. */
    @Test
    fun theTimeStandsStillForEachQuestion() = runTest {
        arrived[a] = 0
        flush = { delay(12.seconds) }
        runsOutAt(50.seconds, asksAt = listOf(0.seconds, 21.seconds))
    }

    /** On real threads the coroutine that asks can be ahead of the one that waits. */
    @Test
    fun aQuestionAskedBeforeTheWaitBeginsHoldsTheTimeToo() = runTest {
        arrived[a] = 0
        flush = { delay(42.seconds) }
        val wait = wait()
        assertEquals("sent", wait.asking { "sent" })
        assertEquals(0, currentTime, "asking does not wait for the flush")
        runsOutAt(70.seconds, wait = wait)
    }

    @Test
    fun aQuestionAskedAfterTheWaitIsOnlySent() = runTest {
        arrived[a] = 0
        var flushes = 0
        flush = { flushes++ }
        val wait = wait()
        assertEquals("yes", wait.orNull { "yes" })
        assertEquals("sent", wait.asking { "sent" })
        assertEquals(0, flushes)
    }

    @Test
    fun aQuestionThatIsStillHereExcusesNothingWhereTheSeamCannotTellWhatArrives() = runTest {
        flush = { awaitCancellation() }
        runsOutAt(30.seconds, asksAt = listOf(0.seconds))
    }

    /** [a] is not in the list yet when the wait begins, and has sent 40 MiB before. */
    @Test
    fun whatAPeerSentBeforeItIsSeenDoesNotCount() = runTest {
        backgroundScope.launch {
            delay(2.seconds)
            comes(a, 200 * KIB, until = 60.seconds, before = 40 * MIB)
        }
        runsOutAt(90.seconds)
    }

    /** Five guests say 700 B/s each, less than a frame on its way would, and none of them is the host. */
    @Test
    fun manyWhoSayALittleAreNotOneWhoSends() = runTest {
        val guests = List(5) { PeerId("guest-$it") }
        guests.forEach { comes(it, 700, until = 1000.seconds) }
        runsOutAt(30.seconds, wait = wait(peers = guests.toSet() + a))
    }

    @Test
    fun anAnswerAtTheVeryEndIsTaken() = runTest {
        assertEquals("yes", wait().orNull { delay(30.seconds).let { "yes" } })
    }

    /** With a longer timeout it doesn't look less often, or it would say late how much time is left. */
    @Test
    fun itLooksEvery5SecondsAtLeast() = runTest {
        comes(a, 4 * KIB, until = 21.seconds)
        val looks = mutableListOf<Long>()
        wait(timeout = 90.seconds).orNull(onMoreTime = { looks += currentTime / 1000 }) { awaitCancellation() }
        assertEquals(listOf(5L, 10L, 15L, 20L), looks)
    }

    @Test
    fun itEndsAfterTheLongestWhateverArrives() = runTest {
        comes(a, 4 * KIB, until = 1000.seconds)
        runsOutAt(5.minutes)
    }

    @Test
    fun itEndsAfterTheLongestThoughTheQuestionIsStillHere() = runTest {
        arrived[a] = 0
        flush = { awaitCancellation() }
        runsOutAt(5.minutes, asksAt = listOf(0.seconds))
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

    private suspend fun TestScope.runsOutAt(
        end: Duration,
        asksAt: List<Duration> = emptyList(),
        wait: PatientWait = wait(),
        send: suspend () -> Unit = {},
    ) {
        val asking = asksAt.map { at ->
            launch {
                delay(at)
                wait.asking(send)
            }
        }
        assertNull(wait.orNull { awaitCancellation() })
        assertEquals(end.inWholeMilliseconds, currentTime)
        asking.forEach { it.join() }
    }

    private fun wait(timeout: Duration = 30.seconds, peers: Set<PeerId> = setOf(a, b)) =
        PatientWait(timeout, 5.minutes, { peers }, { arrived[it] }) { flush() }

    /** From now on [bytes] more come from [peer] every second. Half a second beside the looks, so that no look coincides with it. */
    private fun TestScope.comes(peer: PeerId, bytes: Long, until: Duration, before: Long = 0) {
        arrived[peer] = before
        backgroundScope.launch {
            delay(0.5.seconds)
            while (currentTime < until.inWholeMilliseconds) {
                arrived[peer] = arrived.getValue(peer) + bytes
                delay(1.seconds)
            }
        }
    }
}
