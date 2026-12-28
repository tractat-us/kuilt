package us.tractat.kuilt.test

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.test.fabric.connectionPair
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/**
 * What a fake recorded or delivered is what was sent, whatever the caller does with its array next. A fake
 * that keeps the caller's array reports a frame nobody sent (#2717).
 *
 * This is about the fakes only. A real fabric may queue the caller's own array, so production code must
 * not reuse a buffer on the strength of these tests.
 */
class FakesCopyWhatTheyAreHandedTest {
    private val alice = PeerId("alice")
    private val bob = PeerId("bob")

    @Test
    fun aRecordedBroadcastIsWhatWasSent() = runTest {
        val seam = FakeSeam()
        reusingItsBuffer { seam.broadcast(it) }
        assertContentEquals(SENT, seam.broadcasts.single())
    }

    @Test
    fun aRecordedSendToIsWhatWasSent() = runTest {
        val seam = FakeSeam(alice, setOf(alice, bob))
        reusingItsBuffer { seam.sendTo(bob, it) }
        assertContentEquals(SENT, seam.directed.single().second)
    }

    @Test
    fun aFrameDeliveredByHandIsWhatWasHandedOver() = runTest {
        val seam = FakeSeam(alice, setOf(alice, bob))
        reusingItsBuffer { seam.deliver(bob, it) }
        assertContentEquals(SENT, seam.incoming.first().toByteArray())
    }

    @Test
    fun aWiredPairDeliversWhatWasSent() = runTest {
        val (host, joiner) = fakeSeamPair(alice, bob)
        reusingItsBuffer { host.broadcast(it) }
        assertContentEquals(SENT, joiner.incoming.first().toByteArray())
    }

    @Test
    fun aHeldControllableFrameIsWhatWasSent() = runTest {
        val loom = ControllableLoom()
        val host = loom.host(Pattern("alice"))
        val joiner = loom.join(InMemoryTag("bob"))
        loom.holdDelivery(joiner.selfId)
        reusingItsBuffer { host.broadcast(it) }
        loom.releaseDelivery(joiner.selfId)
        assertContentEquals(SENT, joiner.incoming.first().toByteArray())
    }

    @Test
    fun aConnectionPairCarriesWhatWasSent() = runTest {
        val (near, far) = connectionPair()
        reusingItsBuffer { near.send(it) }
        assertContentEquals(SENT, far.incoming.first())
    }

    @Test
    fun aReorderedBroadcastIsWhatWasSent() = runTest {
        val inner = FakeSeam(alice, setOf(alice, bob))
        val seam = holding(inner)
        reusingItsBuffer { seam.broadcast(it) }
        release(seam)
        assertContentEquals(SENT, inner.broadcasts.single())
    }

    @Test
    fun aReorderedSendToIsWhatWasSent() = runTest {
        val inner = FakeSeam(alice, setOf(alice, bob))
        val seam = holding(inner)
        reusingItsBuffer { seam.sendTo(bob, it) }
        release(seam)
        assertContentEquals(SENT, inner.directed.single().second)
    }

    /** A seam that holds the next frame sent, until [release]. */
    private fun TestScope.holding(inner: FakeSeam) =
        FaultySeam(inner, backgroundScope, FaultProfile.ReorderWindow(windowSize = 2, seed = 0L, direction = Direction.Outbound))

    private fun TestScope.release(seam: FaultySeam) {
        assertEquals(1L, seam.framesDelayed, "rig: the frame was held")
        seam.heal()
        testScheduler.runCurrent()
    }

    private suspend fun reusingItsBuffer(send: suspend (ByteArray) -> Unit) {
        val buffer = SENT.copyOf()
        send(buffer)
        buffer.fill(9)
    }

    private companion object {
        val SENT = byteArrayOf(1, 2, 3)
    }
}
