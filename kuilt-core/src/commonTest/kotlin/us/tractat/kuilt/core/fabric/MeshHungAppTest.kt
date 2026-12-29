@file:OptIn(ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.core.fabric

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.fabric.connectionPair
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * An app that hangs while its networking runs on (#4572). Its mesh reports what it takes in, and it takes in 256 frames before it waits
 * for the app. So at first it looks alive, for as long as those last.
 */
class MeshHungAppTest {
    private val a = PeerId("a")

    /** 100 frames a second fill the buffer in about 3 s. */
    @Test
    fun withAFreshBufferEachTimeItIsKeptOutFromItsSecondStallOn(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val seen = watch(every = 10.milliseconds, keepsItsSeam = false)
        assertEquals(listOf(0, 10, 20, 40), seen.timesOut.take(4))
    }

    @Test
    fun onOneSeamItIsKeptOutFromItsSecondStallOn(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val seen = watch(every = 10.milliseconds, keepsItsSeam = true)
        assertEquals(listOf(0, 10, 20, 40), seen.timesOut.take(4))
    }

    /**
     * At 10 frames a second the 256 last for 26 s, and then for 26 s more, since a newer link holds as many. After that there is no room
     * left, however slow the traffic.
     */
    @Test
    fun onOneSeamWithLittleTrafficItIsKeptOutFromItsThirdStallOn(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val seen = watch(every = 100.milliseconds, keepsItsSeam = true)
        assertEquals(listOf(0, 0, 10, 20), seen.timesOut.take(4))
    }

    /**
     * **What the rule does not see.** With a new seam at each dial the buffer is empty again. Below about 26 frames a second it lasts for
     * the stall bound, and that is what a healthy peer looks like. A heartbeat finds such an app.
     */
    @Test
    fun withAFreshBufferEachTimeAndLittleTrafficItIsNeverKeptOut(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val seen = watch(every = 100.milliseconds, keepsItsSeam = false)
        assertEquals(listOf(0, 0, 0, 0), seen.timesOut.take(4))
    }

    /** @property timesOut for each stall, how many seconds the host then refused the peer. */
    private class Seen(val timesOut: List<Int>)

    /** Four minutes at a host that broadcasts a small frame [every] so often. The hung app dials each second while it is not in. */
    private suspend fun TestScope.watch(every: Duration, keepsItsSeam: Boolean): Seen {
        val host = testMesh("host", Random(1))
        val timesOut = mutableListOf<Int>()
        backgroundScope.launch { host.incoming.collect {} }
        backgroundScope.launch {
            host.peers.drop(1).collect {
                if (a in it) return@collect
                val from = testScheduler.currentTime
                host.refused.first { a !in it }
                timesOut += ((testScheduler.currentTime - from) / 1_000).toInt()
            }
        }
        backgroundScope.launch {
            while (true) {
                host.broadcast(ByteArray(50))
                delay(every)
            }
        }
        backgroundScope.launch {
            var seam = testMesh("a", Random(2))
            while (true) {
                if (a !in host.peers.value) {
                    if (!keepsItsSeam) seam = testMesh("a", Random(testScheduler.currentTime))
                    val (near, far) = connectionPair()
                    launch { runCatchingCancellable { host.addLink(far) } }
                    runCatchingCancellable { seam.addLink(near) }
                }
                delay(1.seconds)
            }
        }
        advanceTimeBy(4.minutes)
        return Seen(timesOut)
    }
}
