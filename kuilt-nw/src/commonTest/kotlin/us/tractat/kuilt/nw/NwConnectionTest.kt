package us.tractat.kuilt.nw

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.FabricAvailability
import us.tractat.kuilt.core.fabric.Flush
import us.tractat.kuilt.core.fabric.FrameLimit
import us.tractat.kuilt.core.fabric.Path
import us.tractat.kuilt.stream.FrameTooLargeException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** One connection of a binding, as the shared mesh sees it. */
class NwConnectionTest {
    private val api = OneConnectionApi()
    private val link = NwConnection(ID, api, api.connectionStates, maxFrameBytes = 100, mostUnread = 50)

    @Test
    fun aFrameSplitOverManyChunksArrivesWhole() = runTest {
        val wire = encodeFrame(byteArrayOf(1, 2, 3)) + encodeFrame(byteArrayOf(4))
        wire.forEach { link.received(byteArrayOf(it)) }
        link.ended(reason = null)

        assertEquals(listOf(listOf<Byte>(1, 2, 3), listOf<Byte>(4)), link.incoming.toList().map { it.toList() })
    }

    @Test
    fun whatArrivedIsReadBeforeTheEndIsHeard() = runTest {
        link.received(encodeFrame(byteArrayOf(7)))
        link.ended("receive:54")

        assertContentEquals(byteArrayOf(7), link.incoming.first())
        val end = assertFailsWith<NwConnectionLostException> { link.incoming.toList() }
        assertTrue("receive:54" in end.message.orEmpty(), end.message)
        assertEquals(end.message, link.awaitLoss().message)
    }

    @Test
    fun aConnectionThatClosesInGoodOrderIsNotLost() = runTest {
        link.ended(reason = null)
        val loss = async(start = CoroutineStart.UNDISPATCHED) { link.awaitLoss() }

        assertEquals(emptyList(), link.incoming.toList())
        assertFalse(loss.isCompleted)
        loss.cancelAndJoin()
    }

    @Test
    fun aConnectionThatClosesInTheMiddleOfAFrameIsLost() = runTest {
        link.received(encodeFrame(byteArrayOf(1, 2, 3)).copyOf(5))
        link.ended(reason = null)

        assertFailsWith<NwConnectionLostException> { link.incoming.toList() }
    }

    @Test
    fun aFarEndThatNeverWaitsIsCutAndHoldsUpNobody() = runTest {
        assertNull(link.received(encodeFrame(ByteArray(30))))
        assertNull(link.received(encodeFrame(ByteArray(20))))
        val why = link.received(encodeFrame(ByteArray(1)))

        assertIs<NwConnectionLostException>(why)
        assertEquals(why, link.awaitLoss())
    }

    @Test
    fun whatHasBeenReadNoLongerCounts() = runTest {
        repeat(20) {
            assertNull(link.received(encodeFrame(ByteArray(40))), "frame $it")
            link.incoming.first()
        }
    }

    @Test
    fun oneFrameThatIsLargerThanAllThatMayWaitIsTakenAlone() = runTest {
        assertNull(link.received(encodeFrame(ByteArray(100))))
        assertEquals(100, link.incoming.first().size)
    }

    @Test
    fun aFrameOverTheLimitLosesTheLink() = runTest {
        assertIs<FrameTooLargeException>(link.received(encodeFrame(ByteArray(101))))
        assertFailsWith<FrameTooLargeException> { link.incoming.toList() }
    }

    @Test
    fun aSendGoesOutFramed() = runTest {
        link.send(byteArrayOf(9, 8))
        assertContentEquals(encodeFrame(byteArrayOf(9, 8)), api.sent.single())
    }

    @Test
    fun aCancellationThatTheBindingMadeUpIsAFailure() = runTest {
        api.onSend = { throw CancellationException("the binding's own") }
        assertFailsWith<NwSendFailedException> { link.send(byteArrayOf(1)) }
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
        assertEquals(listOf(ID), api.disconnected)
    }

    @Test
    fun aCancelledCloseStillHangsUp() = runTest {
        val gate = CompletableDeferred<Unit>()
        api.onDisconnect = { gate.await() }
        val closing = launch(start = CoroutineStart.UNDISPATCHED) { link.close() }
        closing.cancel()
        gate.complete(Unit)
        closing.join()

        assertEquals(listOf(ID), api.disconnected)
    }

    @Test
    fun aBindingThatFailsToHangUpFailsNobody() = runTest {
        api.onDisconnect = { throw CancellationException("the binding's own") }
        link.close()
        assertEquals(emptyList(), link.incoming.toList())
    }

    @Test
    fun itSaysWhatTheTransportCanDo() = runTest {
        assertEquals(FrameLimit.AtMost(100), link.traits.sends)
        assertEquals(FrameLimit.AtMost(100), link.traits.receives)
        assertIs<Flush.No>(link.traits.flush)
        assertEquals(emptySet(), link.traits.native)
    }

    @Test
    fun itsPathFollowsTheBinding() = runTest {
        val path = assertIs<Path.Watched>(link.traits.path).availability
        assertIs<FabricAvailability.Unknown>(path.value)

        api.connectionStates.value = mapOf(ID to NwConnState.Viable)
        assertEquals(FabricAvailability.Available, path.value)
        api.connectionStates.value = mapOf(ID to NwConnState.PathLost)
        assertIs<FabricAvailability.Unavailable>(path.value)
    }

    private companion object {
        val ID = NwConnectionId("c1")
    }
}

/** A binding with one connection, which records what is asked of it. */
internal class OneConnectionApi(private val rest: NwApi = FakeNwApi(FakeNwRadio(), "nobody", "nobody")) : NwApi by rest {
    val sent = mutableListOf<ByteArray>()
    val disconnected = mutableListOf<NwConnectionId>()
    var onSend: suspend () -> Unit = {}
    var onDisconnect: suspend () -> Unit = {}

    override val connectionStates = MutableStateFlow<Map<NwConnectionId, NwConnState>>(emptyMap())
    override val connectionOpened: Flow<NwConnectionOpened> get() = rest.connectionOpened

    override suspend fun send(connectionId: NwConnectionId, bytes: ByteArray) {
        onSend()
        sent += bytes
    }

    override suspend fun disconnect(connectionId: NwConnectionId) {
        onDisconnect()
        disconnected += connectionId // Only now: a hang-up that was cut short is none.
    }
}
