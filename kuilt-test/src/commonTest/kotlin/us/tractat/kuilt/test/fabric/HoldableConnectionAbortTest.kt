package us.tractat.kuilt.test.fabric

import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** An abort frees a held send, as a real transport's does. Forwarding it alone would leave the send held. */
class HoldableConnectionAbortTest {
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun anAbortFailsAHeldSend(): TestResult = runTest {
        val link = HoldableConnection(connectionPair().first)
        link.hold()
        val sending = backgroundScope.async { runCatchingCancellable { link.send(byteArrayOf(1)) } }
        runCurrent()
        val held = link.parkedSends
        link.abort()
        val failure = sending.await().exceptionOrNull()
        assertAll(
            { assertEquals(1, held, "rig: the send was held") },
            { assertEquals(0, link.parkedSends) },
            { assertIs<IllegalStateException>(failure) },
        )
    }
}
