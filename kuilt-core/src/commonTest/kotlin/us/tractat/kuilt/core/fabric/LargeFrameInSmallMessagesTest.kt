@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.core.fabric

import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.steppedConnectionPair
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.ZERO
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private const val KIB = 1024
private const val MESSAGE = 16 * KIB

/**
 * A frame far larger than the transport's messages, on a slow network (#3144). Everybody is kept, small frames the other
 * way are not held up by it, and one behind it waits as it would on a transport with no limit.
 */
class LargeFrameInSmallMessagesTest {

    /** Two minutes for one frame, at the slowest pace that a stall bound of 10 s keeps. */
    @Test
    fun oneMebibyteAtEightKibibytesASecond() = crossesAsItWouldWhole(mebibytes = 1, kibibytesPerSecond = 8)

    @Test
    fun oneMebibyteOnAFastNetwork() = crossesAsItWouldWhole(mebibytes = 1, kibibytesPerSecond = 1024)

    /** The largest frame there is. */
    @Test
    fun sixteenMebibytesAtSixtyFourKibibytesASecond() = crossesAsItWouldWhole(mebibytes = 16, kibibytesPerSecond = 64)

    private fun crossesAsItWouldWhole(mebibytes: Int, kibibytesPerSecond: Int) = runTest {
        val frameBytes = mebibytes * KIB * KIB
        val small = measure(frameBytes, kibibytesPerSecond * KIB, messageBytes = MESSAGE)
        val whole = measure(frameBytes, kibibytesPerSecond * KIB, messageBytes = null)
        val alone = (frameBytes / KIB / kibibytesPerSecond).seconds
        assertAll(
            { assertEquals(emptyList(), small.losses + whole.losses, "everybody is kept") },
            { assertTrue(small.arrivedWhole && whole.arrivedWhole) },
            { assertEquals(MESSAGE, small.largestMessage, "no message is larger than the transport takes") },
            { assertTrue(whole.largestMessage > MESSAGE, "rig: with no limit the pieces are larger") },
            { assertTrue(small.crossed in alone..alone * 1.05, "it took ${small.crossed}, and the bytes alone take $alone") },
            { assertTrue(small.crossed <= whole.crossed * 1.05, "it took ${small.crossed}, and ${whole.crossed} with no limit") },
            { assertTrue(small.behind - small.crossed < 100.milliseconds, "a frame behind it waits for all of it, and no longer") },
            { assertTrue(small.slowestBack < 1.seconds, "a frame the other way took ${small.slowestBack}") },
        )
    }

    private class Measured(
        val losses: List<LinkLoss>,
        val arrivedWhole: Boolean,
        val crossed: Duration,
        val behind: Duration,
        val slowestBack: Duration,
        val largestMessage: Int,
    )


    private suspend fun TestScope.measure(frameBytes: Int, bytesPerSecond: Int, messageBytes: Int?): Measured {
        val (left, nearLeft) = steppedConnectionPair(256 * KIB, maxFrameBytes = messageBytes)
        val (nearRight, right) = steppedConnectionPair(256 * KIB, maxFrameBytes = messageBytes)
        var largest = 0
        fun carry(from: Connection, to: Connection) = backgroundScope.launch {
            from.incoming.collect {
                largest = maxOf(largest, it.size)
                delay(1.seconds * (it.size.toDouble() / bytesPerSecond))
                if (runCatchingCancellable { to.send(it) }.isFailure) from.abort()
            }
        }
        carry(nearLeft, nearRight)
        carry(nearRight, nearLeft)
        val losses = mutableListOf<LinkLoss>()
        fun end(raw: Connection) = PacedConnection(
            delegate = raw,
            far = PacedSettings(LinkWindow.DEFAULT, DEFAULT_PACED_FRAME_BYTES),
            own = PacedSettings(LinkWindow.DEFAULT, DEFAULT_PACED_FRAME_BYTES),
            dispatcher = StandardTestDispatcher(testScheduler),
            stallBound = 10.seconds,
            source = testScheduler.timeSource,
        ) { losses += it }
        val a = end(left)
        val b = end(right)
        val start = currentTime
        fun now() = (currentTime - start).milliseconds
        val sent = ByteArray(frameBytes) { (it % 251).toByte() }
        var arrivedWhole = false
        var crossed = Duration.INFINITE
        var behind = Duration.INFINITE
        var slowestBack = ZERO
        backgroundScope.launch { 
            b.incoming.collect {
                if (it.size == 1) behind = now() else {
                    crossed = now()
                    arrivedWhole = it.contentEquals(sent)
                }
            }
        }
        backgroundScope.launch { a.incoming.collect { slowestBack = maxOf(slowestBack, now() - it.decodeToString().toLong().milliseconds) } }
        val sending = backgroundScope.async { runCatchingCancellable { a.send(sent) } }
        backgroundScope.launch { delay(1); runCatchingCancellable { a.send(ByteArray(1)) } }
        val back = backgroundScope.launch {
            while (true) {
                runCatchingCancellable { b.send("${now().inWholeMilliseconds}".encodeToByteArray()) }
                delay(1.seconds)
            }
        }
        while (behind.isInfinite() && losses.isEmpty()) delay(1.seconds)
        sending.await()
        back.cancel()
        a.abort()
        b.abort()
        return Measured(losses.toList(), arrivedWhole, crossed, behind, slowestBack, largest)
    }
}
