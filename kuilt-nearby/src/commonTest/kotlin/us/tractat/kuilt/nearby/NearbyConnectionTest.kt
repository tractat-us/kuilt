@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.nearby

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import us.tractat.kuilt.core.fabric.Flush
import us.tractat.kuilt.core.fabric.FrameLimit
import us.tractat.kuilt.core.fabric.Path
import us.tractat.kuilt.core.runCatchingCancellable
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
        link.received(numbered(0, byteArrayOf(1)))
        link.received(numbered(1, byteArrayOf(2, 3)))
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
        assertNull(link.received(numbered(0, each)))
        assertNull(link.received(numbered(1, each)))
        val why = link.received(numbered(2, ByteArray(0)))

        assertAll(
            { assertIs<NearbyConnectionLostException>(why, "an empty payload takes room too") },
            { assertNull(link.received(numbered(3, each)), "and it is told once") },
        )
        assertEquals(why, link.awaitLoss())
    }

    @Test
    fun whatHasBeenReadNoLongerCounts() = runTest {
        repeat(20) {
            assertNull(link.received(numbered(it, ByteArray(900))), "payload $it")
            link.incoming.first()
        }
    }

    @Test
    fun aPayloadOverTheLimitLosesTheLink() = runTest {
        val roomy = NearbyConnection(ENDPOINT, api)
        assertNull(roomy.received(numbered(0, ByteArray(MAX_PAYLOAD_BYTES - NUMBER_BYTES))))
        assertIs<NearbyConnectionLostException>(roomy.received(numbered(1, ByteArray(MAX_PAYLOAD_BYTES - NUMBER_BYTES + 1))))
    }

    // ── the number in front of each payload ───────────────────────────────────────────────────────

    @Test
    fun aSendIsOnePayloadWithItsNumberInFront() = runTest {
        link.send(byteArrayOf(9, 8))
        link.send(byteArrayOf(7))
        assertEquals(listOf(listOf<Byte>(0, 0, 0, 0, 9, 8), listOf<Byte>(0, 0, 0, 1, 7)), api.sent.map { it.toList() })
    }

    /** Hand it [payloads], and expect the last to cost the link while nothing of that one is read. */
    private suspend fun assertTheLastCostsTheLink(vararg payloads: ByteArray) {
        val told = payloads.map { link.received(it) }

        assertAll(
            { assertEquals(List(payloads.size - 1) { null }, told.dropLast(1), "rig: only the last is wrong") },
            { assertIs<NearbyConnectionLostException>(told.last()) },
        )
        val read = mutableListOf<Int>()
        val end = assertFailsWith<NearbyConnectionLostException> { link.incoming.collect { read += it.single().toInt() } }
        assertAll(
            { assertEquals(List(payloads.size - 1) { it }, read) },
            { assertEquals(told.last()?.message, end.message) },
        )
    }

    @Test
    fun aHoleCostsTheLink() = runTest { assertTheLastCostsTheLink(numbered(0, byteArrayOf(0)), numbered(2, byteArrayOf(1))) }

    @Test
    fun aRepeatCostsTheLink() = runTest { assertTheLastCostsTheLink(numbered(0, byteArrayOf(0)), numbered(0, byteArrayOf(0))) }

    /** The first payload may be the one that was lost. */
    @Test
    fun aConnectionStartsAtNought() = runTest { assertTheLastCostsTheLink(numbered(1, byteArrayOf(0))) }

    @Test
    fun aPayloadTooShortForANumberCostsTheLink() = runTest { assertTheLastCostsTheLink(byteArrayOf(0, 0, 0)) }

    /** 2^32 payloads are 128 TiB. Still, what comes after them has to be said, and both ends have to mean the same. */
    @Test
    fun afterTheLastNumberComesNoughtAgain() = runTest {
        val far = NearbyConnection("far", api, firstNumber = -2)
        val near = NearbyConnection(ENDPOINT, api, firstNumber = -2)
        repeat(4) { far.send(byteArrayOf(it.toByte())) }

        val told = api.sent.map { near.received(it) }
        near.ended()

        assertAll(
            { assertEquals(listOf(-2, -1, 0, 1), api.sent.map { payload -> payload.take(4).fold(0) { sum, byte -> (sum shl 8) or (byte.toInt() and 0xFF) } }) },
            { assertEquals(listOf(null, null, null, null), told) },
        )
        assertEquals(listOf(0, 1, 2, 3), near.incoming.toList().map { it.single().toInt() })
    }

    /** The radio may have it or not. If not, the next one shows the far end that one is missing. */
    @Test
    fun aSendThatFailsUsesItsNumberUp() = runTest {
        api.onSend = { throw IllegalStateException("no") }
        assertFailsWith<IllegalStateException> { link.send(byteArrayOf(1)) }
        api.onSend = {}
        link.send(byteArrayOf(2))

        assertContentEquals(numbered(1, byteArrayOf(2)), api.sent.single())
    }

    /** The heartbeat and a frame go out from two coroutines, and the radio may take its time with either. */
    @Test
    fun twoSendsAtOnceGoOutInTheOrderOfTheirNumbers() = runTest {
        val slow = CompletableDeferred<Unit>()
        api.onSend = { slow.await() }
        val first = launch { link.send(byteArrayOf(1)) }
        runCurrent()
        api.onSend = {}
        val second = launch { link.send(byteArrayOf(2)) }
        runCurrent()
        slow.complete(Unit)
        listOf(first, second).forEach { it.join() }

        assertEquals(listOf(0, 1), api.sent.map { it[3].toInt() })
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
            { assertEquals(FrameLimit.AtMost(32_764), link.traits.sends, "with its number that is what Nearby takes") },
            { assertIs<FrameLimit.Unknown>(link.traits.receives, "or the far end would take it for a limit on whole frames") },
            { assertIs<Flush.No>(link.traits.flush) },
            { assertIs<Path.No>(link.traits.path) },
            { assertEquals(emptySet(), link.traits.native) },
        )
    }

    /** One waits for the radio, and one behind it for its turn. The radio itself says nothing (#4951). */
    private fun assertEndsTheSendsThatWait(end: suspend (NearbyConnection) -> Unit) = runTest {
        api.onSend = { awaitCancellation() }
        val hungUp = CompletableDeferred<Unit>()
        api.onDisconnect = { hungUp.await() }
        val sends = List(2) { async(start = CoroutineStart.UNDISPATCHED) { runCatchingCancellable { link.send(byteArrayOf(1)) } } }
        assertTrue(sends.none { it.isCompleted }, "rig: both wait")

        val ending = launch { end(link) }
        runCurrent()
        val outcomes = sends.map { if (it.isCompleted) it.await().exceptionOrNull() else null }
        assertTrue(ending.isActive, "rig: the radio is still hanging up")
        hungUp.complete(Unit)
        sends.forEach { it.cancel() }

        outcomes.forEach { assertIs<NearbySendFailedException>(it) }
    }

    @Test
    fun anAbortEndsTheSendsThatWait() = assertEndsTheSendsThatWait { it.abort() }

    @Test
    fun aCloseEndsTheSendsThatWait() = assertEndsTheSendsThatWait { it.close() }

    /** Whichever comes first, and also while the radio is still giving the send up. A caller that is told of a failure instead would carry on. */
    @Test
    fun aCallerCancelledAsTheLinkClosesHearsOfItsOwnCancellation() = runTest {
        suspend fun heard(cancelAndClose: suspend (Job, NearbyConnection) -> Unit): Throwable {
            val givenUp = CompletableDeferred<Unit>()
            val api = OneEndpointApi().apply { onSend = { withContext(NonCancellable) { givenUp.await() } } }
            val link = NearbyConnection(ENDPOINT, api)
            val outcome = CompletableDeferred<Throwable>()
            val sending = launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    link.send(byteArrayOf(1))
                } catch (failure: Throwable) {
                    outcome.complete(failure)
                    throw failure
                }
            }
            cancelAndClose(sending, link)
            givenUp.complete(Unit)
            sending.join()
            return outcome.await()
        }
        val cancelledFirst = heard { sending, link -> sending.cancel(); link.abort() }
        val closedFirst = heard { sending, link -> link.abort(); sending.cancel() }
        val closedAWhileBefore = heard { sending, link -> link.abort(); runCurrent(); sending.cancel() }
        assertAll(
            { assertIs<CancellationException>(cancelledFirst, "cancelled first") },
            { assertIs<CancellationException>(closedFirst, "closed first") },
            { assertIs<CancellationException>(closedAWhileBefore, "closed a while before") },
        )
    }

    /** So sends that are started in order go out in order, with no other coroutine in between. */
    @Test
    fun aSendIsWithTheRadioBeforeItsCallerFirstWaits() = runTest {
        var started = 0
        api.onSend = { started++; awaitCancellation() }
        val sending = launch(start = CoroutineStart.UNDISPATCHED) { link.send(byteArrayOf(1)) }
        val atOnce = started
        sending.cancelAndJoin()
        assertEquals(1, atOnce)
    }

    @Test
    fun aSendAfterTheCloseFailsAndTheRadioHearsNothing() = runTest {
        link.close()
        assertFailsWith<NearbySendFailedException> { link.send(byteArrayOf(1)) }
        assertEquals(emptyList(), api.sent)
    }

    internal class OneEndpointApi : SilentNearbyApi() {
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
