package us.tractat.kuilt.webrtc

import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.webrtc.internal.ArrivedMessages
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ArrivedMessagesTest {
    /** A window of the smallest frames, all in before any coroutine runs. The far end waits for a report on each. */
    @Test
    fun aBurstLosesNothing() = runTest {
        val messages = ArrivedMessages()
        repeat(4_096) { messages.arrived(byteArrayOf((it shr 8).toByte(), it.toByte())) }
        assertTrue(messages.end())
        val got = messages.incoming.toList().map { (it[0].toUByte().toInt() shl 8) + it[1].toUByte().toInt() }
        assertContentEquals((0 until 4_096).toList(), got)
    }

    @Test
    fun aFarEndThatNeverWaitsCostsTheLinkAndNotTheMemory() = runTest {
        // Each message counts for its size and 64 bytes.
        val messages = ArrivedMessages(limitBytes = 3 * 65)
        repeat(10) { messages.arrived(byteArrayOf(it.toByte())) }
        messages.end()
        var failure: Throwable? = null
        val got = messages.incoming.catch { failure = it }.toList()
        assertAll(
            { assertEquals(listOf<Byte>(0, 1, 2), got.map { it.single() }, "what was taken in is still given") },
            { assertIs<IllegalStateException>(failure) },
        )
    }

    @Test
    fun whatWasReadMakesRoom() = runTest {
        val messages = ArrivedMessages(limitBytes = 2 * 65)
        var got = 0
        messages.arrived(byteArrayOf(0))
        messages.incoming.collect {
            got++
            if (got < 10) messages.arrived(byteArrayOf(0)) else messages.end()
        }
        assertEquals(10, got)
    }
}
