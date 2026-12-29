@file:OptIn(ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.test.fabric

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.fabric.Connection
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs

/** The end that is asleep must not learn from a send that the link has died, not even from one already under way. */
class OneSidedLinkTest {
    @Test
    fun aSendUnderWayWhenTheLinkDiesLooksSent(): TestResult = runTest {
        val (near, far) = connectionPair()
        val held = HoldableConnection(far)
        val link = OneSidedLink(near, held)
        held.hold()
        val sending = async(start = CoroutineStart.UNDISPATCHED) { runCatchingCancellable { link.asleep.send(FRAME) } }
        val parked = held.parkedSends
        link.die()
        val failure = sending.await().exceptionOrNull()
        assertAll(
            { assertEquals(1, parked, "rig: the send was under way") },
            { assertEquals(null, failure) },
        )
    }

    @Test
    fun aSendThatFailsWhileTheLinkLivesStillFails(): TestResult = runTest {
        val (near, far) = connectionPair()
        val held = HoldableConnection(far)
        val link = OneSidedLink(near, held)
        held.abort()
        assertIs<IllegalStateException>(runCatchingCancellable { link.asleep.send(FRAME) }.exceptionOrNull())
    }

    @Test
    fun aCallerThatIsCancelledOnADeadLinkStops(): TestResult = runTest {
        val (near, far) = connectionPair()
        val link = OneSidedLink(near, NeverTakesAFrame(far))
        var wentOn = false
        val sending = launch(start = CoroutineStart.UNDISPATCHED) {
            link.asleep.send(FRAME)
            wentOn = true
        }
        link.die()
        sending.cancel()
        sending.join()
        assertFalse(wentOn)
    }

    @Test
    fun onlyTheEndThatIsAwakeHearsOfADeath(): TestResult = runTest {
        for (unnoticed in listOf(false, true)) {
            val (near, far) = connectionPair()
            val link = OneSidedLink(near, far)
            val readers = listOf(link.awake, link.asleep).map { end -> backgroundScope.launch { end.incoming.collect { } } }
            runCurrent()
            if (unnoticed) link.dieUnnoticed() else link.die()
            runCurrent()
            val sends = listOf(link.awake, link.asleep).map { runCatchingCancellable { it.send(FRAME) }.isSuccess }
            assertAll(
                { assertEquals(listOf(unnoticed, true), sends, "the send looks good") },
                { assertEquals(listOf(unnoticed, true), readers.map { it.isActive }, "the stream goes on") },
            )
        }
    }

    private class NeverTakesAFrame(private val delegate: Connection) : Connection by delegate {
        override suspend fun send(frame: ByteArray): Unit = awaitCancellation()
    }

    private companion object {
        val FRAME = byteArrayOf(1)
    }
}
