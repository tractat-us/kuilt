package us.tractat.kuilt.test.fabric

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SteppedConnectionTest {
    /** The reader takes a frame each second. The send that found the room full waits for five of them. */
    @Test
    fun aSendWaitsUntilHalfTheRoomIsFree(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val (a, b) = steppedConnectionPair(roomBytes = 100)
        repeat(10) { a.send(ByteArray(10)) }
        var sentAt = -1L
        launch { a.send(ByteArray(10)); sentAt = currentTime }
        runCurrent()
        val waited = a.isSendWaiting
        backgroundScope.launch { b.incoming.collect { delay(1_000) } }
        advanceTimeBy(10_000)
        assertAll({ assertTrue(waited) }, { assertEquals(4_000, sentAt) })
    }

    @Test
    fun aFrameLargerThanTheRoomCrossesWhole(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val (a, b) = steppedConnectionPair(roomBytes = 100)
        val frame = ByteArray(1_234) { it.toByte() }
        val sending = backgroundScope.launch { a.send(frame) }
        runCurrent()
        val waited = a.isSendWaiting
        val got = b.incoming.first()
        sending.join()
        assertAll({ assertTrue(waited) }, { assertContentEquals(frame, got) }, { assertEquals(0, a.unreadBytes) })
    }

    @Test
    fun aCloseLetsTheFarEndReadWhatWasSentAndAnAbortDoesNot(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val closed = steppedConnectionPair(roomBytes = 100)
        val aborted = steppedConnectionPair(roomBytes = 100)
        listOf(closed, aborted).forEach { it.first.send(ByteArray(3)) }
        closed.first.close()
        aborted.first.abort()
        val afterClose = closed.second.incoming.toList().map { it.size }
        val afterAbort = aborted.second.incoming.toList().map { it.size }
        val late = runCatchingCancellable { closed.second.send(ByteArray(1)) }.exceptionOrNull()
        assertAll(
            { assertEquals(listOf(3), afterClose) },
            { assertEquals(emptyList(), afterAbort) },
            { assertIs<IllegalStateException>(late) },
        )
    }

    @Test
    fun anAbortFailsAWaitingSend(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val (a, _) = steppedConnectionPair(roomBytes = 10)
        val sending = backgroundScope.async { runCatchingCancellable { a.send(ByteArray(11)) } }
        runCurrent()
        val waited = a.isSendWaiting
        a.abort()
        val failure = sending.await().exceptionOrNull()
        assertAll({ assertTrue(waited) }, { assertIs<IllegalStateException>(failure) })
    }
}
