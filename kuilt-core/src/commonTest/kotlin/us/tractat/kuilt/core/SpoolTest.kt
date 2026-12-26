@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.core

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SpoolTest {
    private fun frame(b: Byte) = Swatch(payload = byteArrayOf(b), sender = null, sequence = b.toLong())

    @Test
    fun reliableDeliversInOrder() = runTest {
        val spool = Spool<Swatch>(DeliveryPolicy.Reliable)
        spool.deliver(frame(1)); spool.deliver(frame(2)); spool.deliver(frame(3))
        val got = spool.incoming.take(3).toList().map { it.sequence }
        assertEquals(listOf(1L, 2L, 3L), got)
    }

    @Test
    fun suspendBlocksWhenFull() = runTest {
        val spool = Spool<Swatch>(DeliveryPolicy(capacity = 1, overflow = Overflow.SUSPEND))
        spool.deliver(frame(1))                       // fills the buffer
        var second = false
        val job = backgroundScope.launch { spool.deliver(frame(2)); second = true }
        runCurrent()
        assertTrue(!second, "second deliver must suspend while the buffer is full")
        assertEquals(1L, spool.incoming.first().sequence) // drain one
        runCurrent()
        assertTrue(second, "second deliver completes once space frees")
        job.cancel()
    }

    @Test
    fun dropOldestBoundsAndKeepsNewest() = runTest {
        val spool = Spool<Swatch>(DeliveryPolicy(capacity = 1, overflow = Overflow.DROP_OLDEST))
        spool.deliver(frame(1)); spool.deliver(frame(2)) // 1 dropped, never suspends
        assertEquals(2L, spool.incoming.first().sequence)
    }

    @Test
    fun failThrowsOnOverflow() = runTest {
        val spool = Spool<Swatch>(DeliveryPolicy(capacity = 1, overflow = Overflow.FAIL))
        spool.deliver(frame(1))
        assertFailsWith<FrameOverflow> { spool.deliver(frame(2)) }
    }

    @Test
    fun reliableDeliverToAClosedSpoolIsADropNotAnError() = runTest {
        // A receiver that closed concurrently (left the mesh) must not surface an error to the
        // broadcasting sender — it is a drop, matching a peer that went away.
        val spool = Spool<Swatch>(DeliveryPolicy.Reliable)
        spool.close()
        spool.deliver(frame(1)) // must not throw ClosedSendChannelException
    }

    /** They wait for room that nobody will make. What was in the buffer can still be read (#3101). */
    @Test
    fun closeLetsGoOfWhoeverWaitsForRoomAndKeepsWhatWasDelivered() = runTest {
        val spool = Spool<Swatch>(DeliveryPolicy(capacity = 2, overflow = Overflow.SUSPEND))
        spool.deliver(frame(1)); spool.deliver(frame(2))
        val waiting = List(3) { launch { spool.deliver(frame((3 + it).toByte())) } }
        runCurrent()
        val before = waiting.count { it.isActive }
        spool.close()
        runCurrent()
        val after = waiting.count { it.isActive }
        val kept = spool.incoming.toList().map { it.sequence }
        waiting.forEach { it.cancel() }
        assertAll(
            { assertEquals(3, before, "rig: they wait") },
            { assertEquals(0, after) },
            { assertEquals(listOf(1L, 2L), kept) },
        )
    }

    /** What waits for room is delivered in the order it came, also past the buffer. */
    @Test
    fun whoeverWaitsForRoomGetsItInTurn() = runTest {
        val spool = Spool<Swatch>(DeliveryPolicy(capacity = 1, overflow = Overflow.SUSPEND))
        val waiting = List(5) { launch { spool.deliver(frame((1 + it).toByte())) } }
        runCurrent()
        val got = spool.incoming.take(5).toList().map { it.sequence }
        waiting.forEach { it.join() }
        assertEquals(listOf(1L, 2L, 3L, 4L, 5L), got)
    }

    @Test
    fun failDeliverToAClosedSpoolIsADropNotOverflow() = runTest {
        // A closed channel is "receiver gone", not "buffer full" — FAIL must not conflate them.
        val spool = Spool<Swatch>(DeliveryPolicy(capacity = 1, overflow = Overflow.FAIL))
        spool.close()
        spool.deliver(frame(1)) // must not throw FrameOverflow
    }
}
