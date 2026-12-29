@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.nearby

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.fabric.Flush
import us.tractat.kuilt.core.fabric.FrameLimit
import us.tractat.kuilt.core.fabric.Path
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** One endpoint of a radio, as the shared mesh sees it. */
class NearbyConnectionTest {
    private val api = OneEndpointApi()
    private val link = NearbyConnection(ENDPOINT, api, mostUnread = 1_000)

    @Test
    fun whatArrivedIsReadBeforeTheEnd() = runTest {
        link.received(byteArrayOf(1))
        link.received(byteArrayOf(2, 3))
        link.gone()
        link.ended()

        assertEquals(listOf(listOf<Byte>(1), listOf<Byte>(2, 3)), link.incoming.toList().map { it.toList() })
    }

    @Test
    fun anEndpointThatIsGoneIsNotLost() = runTest {
        link.gone()
        link.ended()
        val loss = async(start = CoroutineStart.UNDISPATCHED) { link.awaitLoss() }

        assertEquals(emptyList(), link.incoming.toList())
        assertFalse(loss.isCompleted)
        loss.cancelAndJoin()
    }

    /** Whoever hands it the payloads never waits, so there has to be an end to what it holds. */
    @Test
    fun aFarEndThatNeverWaitsIsCutAndHoldsUpNobody() = runTest {
        val each = ByteArray(436) // 500 with what every payload counts for
        assertNull(link.received(each))
        assertNull(link.received(each))
        val why = link.received(ByteArray(0))

        assertAll(
            { assertIs<NearbyConnectionLostException>(why, "an empty payload takes room too") },
            { assertNull(link.received(each), "and it is told once") },
        )
        assertEquals(why, link.awaitLoss())
    }

    @Test
    fun whatHasBeenReadNoLongerCounts() = runTest {
        repeat(20) {
            assertNull(link.received(ByteArray(900)), "payload $it")
            link.incoming.first()
        }
    }

    @Test
    fun aPayloadOverTheLimitLosesTheLink() = runTest {
        val roomy = NearbyConnection(ENDPOINT, api)
        assertNull(roomy.received(ByteArray(MAX_PAYLOAD_BYTES)))
        assertIs<NearbyConnectionLostException>(roomy.received(ByteArray(MAX_PAYLOAD_BYTES + 1)))
    }

    @Test
    fun aSendIsOnePayload() = runTest {
        link.send(byteArrayOf(9, 8))
        assertContentEquals(byteArrayOf(9, 8), api.sent.single())
    }

    @Test
    fun aSendToAnEndpointThatIsGoneFails() = runTest {
        link.gone()
        assertFailsWith<NearbySendFailedException> { link.send(byteArrayOf(1)) }
        assertEquals(emptyList(), api.sent)
    }

    @Test
    fun aCancellationThatTheRadioMadeUpIsAFailure() = runTest {
        api.onSend = { throw CancellationException("the radio's own") }
        assertFailsWith<NearbySendFailedException> { link.send(byteArrayOf(1)) }
    }

    @Test
    fun theCallersOwnCancellationStaysOne() = runTest {
        api.onSend = { awaitCancellation() }
        val outcome = CompletableDeferred<Throwable>()
        val sending = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                link.send(byteArrayOf(1))
            } catch (failure: Throwable) {
                outcome.complete(failure)
                throw failure
            }
        }
        sending.cancelAndJoin()
        assertIs<CancellationException>(outcome.await())
    }

    @Test
    fun everyCallerOfCloseWaitsForTheOneHangUp() = runTest {
        val gate = CompletableDeferred<Unit>()
        api.onDisconnect = { gate.await() }
        val first = launch { link.close() }
        val second = launch { link.abort() }
        runCurrent()
        assertTrue(first.isActive && second.isActive)

        gate.complete(Unit)
        runCurrent()
        assertTrue(first.isCompleted && second.isCompleted)
        assertEquals(listOf(ENDPOINT), api.disconnected)
    }

    @Test
    fun aCancelledCloseStillHangsUp() = runTest {
        val gate = CompletableDeferred<Unit>()
        api.onDisconnect = { gate.await() }
        val closing = launch(start = CoroutineStart.UNDISPATCHED) { link.close() }
        closing.cancel()
        gate.complete(Unit)
        closing.join()

        assertEquals(listOf(ENDPOINT), api.disconnected)
    }

    /** The radio may have given its id to another connection by now. */
    @Test
    fun nobodyHangsUpOnAnEndpointThatIsGone() = runTest {
        link.gone()
        link.close()
        assertEquals(emptyList(), api.disconnected)
    }

    @Test
    fun aRadioThatFailsToHangUpFailsNobody() = runTest {
        api.onDisconnect = { throw CancellationException("the radio's own") }
        link.close()
        assertEquals(emptyList(), link.incoming.toList())
    }

    @Test
    fun itSaysWhatTheRadioCanDo() {
        assertAll(
            { assertEquals(FrameLimit.AtMost(32_768), link.traits.sends) },
            { assertIs<FrameLimit.Unknown>(link.traits.receives, "or the far end would take it for a limit on whole frames") },
            { assertIs<Flush.No>(link.traits.flush) },
            { assertIs<Path.No>(link.traits.path) },
            { assertEquals(emptySet(), link.traits.native) },
        )
    }

    private class OneEndpointApi : SilentNearbyApi() {
        val sent = mutableListOf<ByteArray>()
        val disconnected = mutableListOf<String>()
        var onSend: suspend () -> Unit = {}
        var onDisconnect: suspend () -> Unit = {}

        override suspend fun sendBytesPayload(endpointId: String, bytes: ByteArray) {
            onSend()
            sent += bytes
        }

        override suspend fun disconnect(endpointId: String) {
            onDisconnect()
            disconnected += endpointId
        }
    }

    private companion object {
        const val ENDPOINT = "ep"
    }
}
