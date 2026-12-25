package us.tractat.kuilt.nw

import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: real Network.framework sockets on loopback, which no virtual clock can drive
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.test.assertAll
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * [RealNwApi.send] waits until Network.framework has taken the bytes, so a peer that stops reading is
 * something its sender can see (#4368).
 *
 * Two [RealNwApi]s over a real TLS-PSK link on `127.0.0.1`. Nothing collects the host's `bytesReceived`, so
 * it takes one chunk off its socket and asks for no more: that is the peer that has stopped reading. It
 * reads again once [Rig.hostReads] is called. What Network.framework takes before it holds a send was
 * 832 KiB on the Mac this was measured on, and [FRAMES] offers nearly ten times that.
 */
class NwSendWaitsForTheTransportTest {

    private companion object {
        const val SERVICE_TYPE = "_kuilt._tcp"
        const val FRAME_BYTES = 64 * 1024
        const val FRAMES = 128

        /** What [RealNwApi] calls the one peer that loopback browsing finds. */
        val HOST = NwEndpoint(id = "loopback-peer", serviceName = "loopback-peer")

        /** Passed only by a wait that is failing. */
        val CEILING = 20.seconds
        val POLL = 10.milliseconds

        /** With no send returning for this long, the next one is being held. */
        val QUIET = 1.seconds
    }

    private val apis = mutableListOf<RealNwApi>()

    @AfterTest
    fun tearDown() = runBlocking {
        apis.forEach {
            it.stopListening()
            it.stopBrowsing()
            it.cancelPathMonitor()
        }
    }

    private suspend fun eventually(condition: () -> Boolean): Boolean =
        withTimeoutOrNull(CEILING) { while (!condition()) delay(POLL) } != null

    private inner class Rig(private val scope: CoroutineScope) {
        private val rendezvous = NwLoopbackRendezvous()
        val host = api(dial = false)
        val sender = api(dial = true)
        val taken = atomic(0)
        private val heard = atomic(0L)
        val bytesHeard: Long get() = heard.value

        private fun api(dial: Boolean) =
            RealNwApi(NwPsk.derive("room", SERVICE_TYPE), NwLoopbackConfig(dial, rendezvous)).also { apis += it }

        suspend fun link(): NwConnectionId {
            host.startListening("host", SERVICE_TYPE)
            sender.startBrowsing(SERVICE_TYPE)
            sender.connect(HOST)
            check(eventually { host.viable() != null && sender.viable() != null }) { "rig: the link never opened" }
            return checkNotNull(sender.viable())
        }

        /** Sends [FRAMES] frames one after another. Completes with what ended it, or `null` if all were taken. */
        fun fill(link: NwConnectionId): Deferred<Throwable?> = scope.async {
            val frame = ByteArray(FRAME_BYTES)
            try {
                repeat(FRAMES) {
                    sender.send(link, frame)
                    taken.incrementAndGet()
                }
                null
            } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                failure
            }
        }

        /** Waits until a send of [filling] is held, and says whether one was. */
        suspend fun isHeld(filling: Job): Boolean {
            while (true) {
                val before = taken.value
                delay(QUIET)
                if (!filling.isActive) return false
                if (taken.value == before && before > 0) return true
            }
        }

        fun hostReads(): Job = scope.launch { host.bytesReceived.collect { heard.addAndGet(it.bytes.size.toLong()) } }
    }

    private fun RealNwApi.viable(): NwConnectionId? =
        connectionStates.value.entries.firstOrNull { it.value is NwConnState.Viable }?.key

    @Test
    fun aSendToAPeerThatStoppedReadingWaitsUntilItReads() = runBlocking(Dispatchers.Default) {
        val rig = Rig(this)
        val filling = rig.fill(rig.link())

        val held = withTimeoutOrNull(CEILING) { rig.isHeld(filling) }
        val takenWhileStalled = rig.taken.value
        val reading = rig.hostReads()
        val finished = withTimeoutOrNull(CEILING) { filling.join() } != null
        val allHeard = eventually { rig.bytesHeard == FRAMES.toLong() * FRAME_BYTES }
        reading.cancelAndJoin()
        filling.cancelAndJoin()

        assertAll(
            { assertEquals(true, held, "a send must be held; $takenWhileStalled of $FRAMES returned while nobody read") },
            { assertTrue(takenWhileStalled < FRAMES, "all $FRAMES sends returned while nobody read") },
            { assertTrue(finished, "every send must return once the peer reads; ${rig.taken.value} of $FRAMES did") },
            { assertEquals(FRAMES, rig.taken.value) },
            { assertTrue(allHeard, "the peer must hear every byte; it heard ${rig.bytesHeard}") },
        )
    }

    @Test
    fun aDisconnectEndsASendInFlight() = runBlocking(Dispatchers.Default) {
        val rig = Rig(this)
        val link = rig.link()
        val filling = rig.fill(link)
        val held = withTimeoutOrNull(CEILING) { rig.isHeld(filling) }

        rig.sender.disconnect(link)
        val outcome = withTimeoutOrNull(CEILING) { Ended(filling.await()) }
        filling.cancelAndJoin()

        assertAll(
            { assertEquals(true, held, "rig: a send was in flight") },
            { assertNotNull(outcome, "the send must end with the link") },
            { assertTrue(outcome?.with is NwSendFailedException, "and must say so: ${outcome?.with}") },
        )
    }

    @Test
    fun aSendInFlightFailsWhenTheFarEndCloses() = runBlocking(Dispatchers.Default) {
        val rig = Rig(this)
        val filling = rig.fill(rig.link())
        val held = withTimeoutOrNull(CEILING) { rig.isHeld(filling) }

        rig.host.disconnect(checkNotNull(rig.host.viable()))
        val outcome = withTimeoutOrNull(CEILING) { Ended(filling.await()) }
        filling.cancelAndJoin()

        assertAll(
            { assertEquals(true, held, "rig: a send was in flight") },
            { assertNotNull(outcome, "the send must end with the link") },
            { assertTrue(outcome?.with is NwSendFailedException, "and must say so: ${outcome?.with}") },
        )
    }

    /** The bytes were handed over before the wait began, so they still arrive. Only the caller stops waiting. */
    @Test
    fun aCancelledSendStopsWaitingAndLeavesTheLinkInOrder() = runBlocking(Dispatchers.Default) {
        val rig = Rig(this)
        val link = rig.link()
        val filling = rig.fill(link)
        val held = withTimeoutOrNull(CEILING) { rig.isHeld(filling) }

        val stopped = withTimeoutOrNull(CEILING) { filling.cancelAndJoin() } != null
        val handedOver = (rig.taken.value + 1).toLong() * FRAME_BYTES
        val waitingAfterCancel = rig.sender.sendsInFlight()
        val reading = rig.hostReads()
        val sentAgain = withTimeoutOrNull(CEILING) { rig.sender.send(link, ByteArray(FRAME_BYTES)) } != null
        val allHeard = eventually { rig.bytesHeard == handedOver + FRAME_BYTES }
        val settled = eventually { rig.sender.sendsInFlight() == 0 }
        reading.cancelAndJoin()

        assertAll(
            { assertEquals(true, held, "rig: a send was in flight") },
            { assertTrue(stopped, "a cancelled caller must not wait for the peer") },
            { assertEquals(1, waitingAfterCancel, "rig: the transport still had the cancelled send") },
            { assertTrue(sentAgain, "the link must still carry a send") },
            { assertTrue(allHeard, "expected ${handedOver + FRAME_BYTES} bytes, heard ${rig.bytesHeard}") },
            { assertTrue(settled, "nothing may be left behind: ${rig.sender.sendsInFlight()}") },
        )
    }

    private class Ended(val with: Throwable?)
}
