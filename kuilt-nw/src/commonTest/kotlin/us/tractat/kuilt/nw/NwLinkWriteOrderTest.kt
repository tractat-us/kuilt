@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class) // testScheduler.advanceTimeBy drives the drain bound

package us.tractat.kuilt.nw

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Swatch
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/**
 * What goes out on one link, and in what order: our hello, then data, then our goodbye (#4369).
 *
 * Two coroutines of a seam reach a new link, and the app's sends run beside both. Each test here forces one
 * interleaving of them through the fake radio, with [FakeNwApi.holdOpened] and [FakeNwApi.beforeSend]. None
 * of them waits on a clock except where it drives the drain bound by hand.
 */
class NwLinkWriteOrderTest {

    private companion object {
        /** Virtual, and driven by hand. Only its difference from zero matters. */
        val DRAIN_BOUND = 500.milliseconds

        /** Seeds under which the dedup keeps the link the host dialled; see `NwPublishSwapWindowTest`. */
        const val HOST_SEED = 0
        const val JOINER_SEED = 0

        /** A goodbye on the wire: the length prefix and the type byte. No other frame here is this small. */
        const val GOODBYE_FRAME_BYTES = Int.SIZE_BYTES + NwWire.TYPE_BYTES

        const val FIRST = "the-first-message"
        const val AFTER = "written-after-the-swap"
    }

    private class Device(val api: FakeNwApi, val seam: NwSeam) {
        val received = mutableListOf<Swatch>()
        fun saw(): List<String> = received.map { it.decodeToString() }
    }

    /** Stops the first send it sees until [open], and lets every later one past: a preempted writer. */
    private class FirstSendGate {
        private val opened = CompletableDeferred<Unit>()
        var stopped: Int = 0
            private set

        suspend fun pass() {
            if (stopped++ == 0) opened.await()
        }

        fun open() {
            opened.complete(Unit)
        }

        fun refuse() {
            opened.completeExceptionally(NwSendFailedException("the transport refused the frame"))
        }
    }

    /**
     * Two devices holding two links to each other. The peers were published on [loser], the link the dedup
     * is about to discard, because the other link's hellos are held back until [TestScope.displace].
     */
    private class Pair(val radio: FakeNwRadio, val host: Device, val joiner: Device, dial: DoubleDial) {
        val loser: Link = dial.inbound
        val winner: Link = dial.outbound
        val hostEndOfLoser: NwConnectionId = loser.accepterConnectionId
        val joinerEndOfLoser: NwConnectionId = loser.dialerConnectionId

        /** What the host asked the transport to carry on the losing link, in order, its hello left out. */
        fun hostWroteOnLoser(): List<String> = radio.sentFrames
            .filter { it.connectionId == hostEndOfLoser }.drop(1)
            .map { if (it.sizeBytes == GOODBYE_FRAME_BYTES) "goodbye" else it.bytes.decodeToString().takeLast(FIRST.length) }
    }

    private fun TestScope.device(
        radio: FakeNwRadio,
        name: String,
        seed: Int = 1,
        collect: Boolean = true,
    ): Device {
        val api = FakeNwApi(radio, deviceId = name, serviceName = "svc-$name")
        val scope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        val seam = NwSeam(PeerId("peer-$name"), api, scope, Random(seed.toLong()), drainBound = DRAIN_BOUND)
        val device = Device(api, seam)
        if (collect) {
            backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { seam.incoming.collect { device.received += it } }
        }
        return device
    }

    /** Drain the current virtual instant. Never advances time. */
    private fun TestScope.pump() = repeat(40) { testScheduler.runCurrent() }

    private suspend fun FakeNwRadio.dial(from: String, to: String): Link =
        connect(from, NwEndpoint(id = "ep-$to", serviceName = "svc-$to"))

    private suspend fun TestScope.publishedOnTheLoser(collectAtHost: Boolean = true): Pair {
        val radio = FakeNwRadio()
        val host = device(radio, "host", HOST_SEED, collectAtHost)
        val joiner = device(radio, "joiner", JOINER_SEED)
        testScheduler.runCurrent()
        val dial = radio.injectDoubleDial("host", "joiner")
        radio.holdSends(dial.outbound.dialerConnectionId)
        radio.holdSends(dial.outbound.accepterConnectionId)
        pump()
        val pair = Pair(radio, host, joiner, dial)
        assertAll(
            { assertEquals(2, host.seam.peers.value.size, "rig: the host published the joiner") },
            { assertEquals(2, joiner.seam.peers.value.size, "rig: the joiner published the host") },
        )
        return pair
    }

    /** Let the winner's hellos through: both ends dedup, and the loser is drained. */
    private suspend fun TestScope.displace(pair: Pair) {
        pair.radio.releaseSends(pair.winner.dialerConnectionId)
        pair.radio.releaseSends(pair.winner.accepterConnectionId)
        pump()
    }

    // ── our hello, then data ──────────────────────────────────────────────────

    /**
     * The far end's hello is read before our opened event is handled. The seam used to publish the peer
     * there, and what the app then sent went out ahead of our hello and cost the link.
     */
    @Test
    fun aMessageSentTheMomentAPeerAppearsArrivesWhenTheOpenedEventIsLate() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val radio = FakeNwRadio()
            val a = device(radio, "a")
            val b = device(radio, "b")
            a.api.holdOpened = { true }
            backgroundScope.launch { a.seam.sendOnceConnected(b) }
            val link = radio.dial("a", "b")
            pump()
            val heldThroughout = a.api.heldOpenedCount

            a.api.releaseOpened()
            pump()

            assertAll(
                { assertEquals(1, heldThroughout, "rig: our opened event was still pending when the message went out") },
                { assertEquals(listOf(FIRST), b.saw(), "the message must arrive: ${radio.sentFrames}") },
                { assertTrue(radio.isLive(link.dialerConnectionId), "the link must survive its own first message") },
                {
                    assertEquals(
                        2,
                        radio.sentFrames.count { it.fromDeviceId == "a" },
                        "our hello and one message: the late opened event must not send a second hello",
                    )
                },
                { assertEquals(setOf("ep-b"), a.seam.settledEndpoints.value) },
            )
        }

    /** The opened loop has our hello in hand but has not written it when the far end's hello is read. */
    @Test
    fun aPeerIsNotPublishedWhileOurHelloIsStillBeingWritten() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val radio = FakeNwRadio()
            val a = device(radio, "a")
            val b = device(radio, "b")
            val gate = FirstSendGate()
            a.api.beforeSend = { _, _ -> gate.pass() }
            backgroundScope.launch { a.seam.sendOnceConnected(b) }
            radio.dial("a", "b")
            pump()
            val publishedEarly = a.seam.peers.value - a.seam.selfId
            val stopped = gate.stopped

            gate.open()
            pump()

            assertAll(
                { assertEquals(emptySet(), publishedEarly, "no peer before our hello is on the link") },
                { assertEquals(1, stopped, "rig: only our hello had been offered to the transport") },
                { assertEquals(listOf(FIRST), b.saw(), "the message must arrive: ${radio.sentFrames}") },
            )
        }

    /**
     * A refused hello must let go of the loop that waits for it, which is the one that reads every link. The
     * link was dead, as a refusal always means.
     */
    @Test
    fun aRefusedHelloDoesNotStopTheSeamReadingItsOtherLinks() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val radio = FakeNwRadio()
            val a = device(radio, "a")
            val b = device(radio, "b")
            val c = device(radio, "c")
            val gate = FirstSendGate()
            a.api.beforeSend = { _, _ -> gate.pass() }
            val dead = radio.dial("a", "b")
            pump()
            val stopped = gate.stopped

            b.api.disconnect(dead.accepterConnectionId)
            gate.refuse()
            pump()
            radio.dial("c", "a")
            pump()
            c.seam.sendTo(a.seam.selfId, FIRST.encodeToByteArray())
            pump()

            assertAll(
                { assertEquals(1, stopped, "rig: our hello was still being written") },
                { assertEquals(listOf(FIRST), a.saw(), "the seam must still be reading its other links") },
                { assertEquals(setOf(a.seam.selfId, c.seam.selfId), a.seam.peers.value) },
            )
        }

    // ── the endpoint a late opened event carries ──────────────────────────────

    /** Without this the loom goes on dialling a peer it is already connected to. */
    @Test
    fun theDialledEndpointIsLearnedFromAnOpenedEventThatArrivesAfterTheLinkResolved() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val radio = FakeNwRadio()
            val a = device(radio, "a")
            device(radio, "b")
            a.api.holdOpened = { true }
            radio.dial("a", "b")
            pump()
            val before = a.seam.settledEndpoints.value
            val resolvedBefore = a.seam.peers.value.size

            a.api.releaseOpened()
            pump()

            assertAll(
                { assertEquals(2, resolvedBefore, "rig: the link resolved first") },
                { assertEquals(emptySet(), before, "rig: the endpoint was not known yet") },
                { assertEquals(setOf("ep-b"), a.seam.settledEndpoints.value) },
            )
        }

    /** The same for a dial that reached ourselves: that link is dropped before its opened event is handled. */
    @Test
    fun aSelfDialSettlesItsEndpointFromALateOpenedEvent() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val radio = FakeNwRadio()
            val a = device(radio, "a")
            a.api.holdOpened = { it.endpoint != null }
            radio.injectDialLandingOnSelf("a", dialledEndpointId = a.seam.selfId.value)
            pump()
            val held = a.api.heldOpenedCount
            val linksBefore = radio.liveLinkCount
            val sentBefore = radio.sentFrames.size

            a.api.releaseOpened()
            pump()

            assertAll(
                { assertEquals(1, held, "rig: the dialled end's opened event was held") },
                { assertEquals(0, linksBefore, "rig: the self-connection was already dropped") },
                { assertEquals(setOf("peer-a"), a.seam.settledEndpoints.value) },
                { assertEquals(sentBefore, radio.sentFrames.size, "nothing may be written on a link we have dropped") },
                { assertEquals(emptyList(), a.seam.formationSnapshot().links, "the dropped link must not come back") },
            )
        }

    // ── data, then our goodbye ────────────────────────────────────────────────

    /**
     * The app's send has chosen its link and not yet written to it when the dedup retires that link. The
     * goodbye used to go out first, the far end took it for the end of the stream and closed, and the
     * message was lost without an error.
     */
    @Test
    fun aMessageRoutedJustBeforeItsLinkIsRetiredArrivesAheadOfTheGoodbye() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val pair = publishedOnTheLoser()
            val gate = FirstSendGate()
            pair.host.api.beforeSend = { _, _ -> gate.pass() }
            val send = launch { pair.host.seam.sendTo(pair.joiner.seam.selfId, FIRST.encodeToByteArray()) }
            pump()
            val stopped = gate.stopped

            displace(pair)
            pair.host.seam.sendTo(pair.joiner.seam.selfId, AFTER.encodeToByteArray())
            pump()
            gate.open()
            pump()

            assertAll(
                { assertEquals(1, stopped, "rig: the send had chosen its link and not written") },
                { assertTrue(send.isCompleted) },
                { assertEquals(listOf(FIRST, AFTER), pair.joiner.saw(), "sent: ${pair.radio.sentFrames}") },
                { assertEquals(listOf(FIRST, "goodbye"), pair.hostWroteOnLoser()) },
                { assertEquals(1, pair.radio.liveLinkCount, "the last writer ends the drain: no timer has run") },
            )
        }

    /** The other order: the last writer says goodbye, and the drain waits for the far end's. */
    @Test
    fun theLastWriterLeavesTheDrainOpenUntilTheFarEndSaysGoodbye() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val pair = publishedOnTheLoser()
            val gate = FirstSendGate()
            pair.host.api.beforeSend = { _, _ -> gate.pass() }
            launch { pair.host.seam.broadcast(FIRST.encodeToByteArray()) }
            pump()
            pair.radio.holdSends(pair.joinerEndOfLoser)
            pair.radio.holdSends(pair.hostEndOfLoser)
            displace(pair)
            gate.open()
            pump()
            val liveMeanwhile = pair.radio.liveLinkCount

            pair.radio.releaseSends(pair.hostEndOfLoser)
            pump()

            assertAll(
                { assertEquals(2, liveMeanwhile, "the drain is still open: the far end has not said goodbye") },
                { assertEquals(listOf(FIRST), pair.joiner.saw()) },
                { assertEquals(listOf(FIRST, "goodbye"), pair.hostWroteOnLoser()) },
                { assertEquals(1, pair.radio.liveLinkCount) },
            )
        }

    /** A send that is cancelled, or refused, still owes the goodbye it was holding back. */
    @Test
    fun aCancelledSendStillSettlesTheDrain() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val pair = publishedOnTheLoser()
            val gate = FirstSendGate()
            pair.host.api.beforeSend = { _, _ -> gate.pass() }
            val send = launch { pair.host.seam.sendTo(pair.joiner.seam.selfId, FIRST.encodeToByteArray()) }
            pump()
            displace(pair)
            val owed = pair.hostWroteOnLoser()

            send.cancel()
            pump()

            assertAll(
                { assertEquals(emptyList(), owed, "rig: the goodbye was waiting for the send") },
                { assertEquals(listOf("goodbye"), pair.hostWroteOnLoser()) },
                { assertEquals(1, pair.radio.liveLinkCount) },
            )
        }

    @Test
    fun aRefusedSendStillSettlesTheDrain() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val pair = publishedOnTheLoser()
            val gate = FirstSendGate()
            pair.host.api.beforeSend = { _, _ -> gate.pass() }
            launch { pair.host.seam.sendTo(pair.joiner.seam.selfId, FIRST.encodeToByteArray()) }
            pump()
            displace(pair)
            pair.joiner.seam.sendTo(pair.host.seam.selfId, AFTER.encodeToByteArray())
            pump()
            gate.refuse()
            pump()

            assertAll(
                { assertEquals(listOf(AFTER), pair.host.saw(), "the ordering hold must have been released") },
                { assertEquals(2, pair.host.seam.peers.value.size, "the peer is on the other link and stays") },
                { assertTrue(pair.host.seam.formationSnapshot().links.none { it.role == "draining" }) },
            )
        }

    /** A send that never returns must not keep the link, or the peer's frames, past the bound. */
    @Test
    fun theDrainBoundStillEndsADrainWhoseSendIsStuck() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val pair = publishedOnTheLoser()
            val gate = FirstSendGate()
            pair.host.api.beforeSend = { _, _ -> gate.pass() }
            val send = launch { pair.host.seam.sendTo(pair.joiner.seam.selfId, FIRST.encodeToByteArray()) }
            pump()
            displace(pair)
            pair.joiner.seam.sendTo(pair.host.seam.selfId, AFTER.encodeToByteArray())
            pump()
            val beforeTheBound = pair.radio.liveLinkCount
            val sawBeforeTheBound = pair.host.saw()

            testScheduler.advanceTimeBy(DRAIN_BOUND)
            pump()
            gate.open()
            pump()

            assertAll(
                { assertEquals(2, beforeTheBound, "rig: the stuck send held the drain open") },
                { assertEquals(emptyList(), sawBeforeTheBound, "rig: the ordering hold was armed") },
                { assertEquals(1, pair.radio.liveLinkCount) },
                { assertEquals(listOf(AFTER), pair.host.saw()) },
                { assertTrue(send.isCompleted) },
            )
        }

    /**
     * Ending a drain hands the peer's held frames to the bounded delivery stage, which may have no room until
     * the app reads. So the send that ends a drain must not wait for it: an app that sends and reads in one
     * coroutine would wait for itself.
     */
    @Test
    fun theSendThatEndsADrainDoesNotWaitForTheAppToRead() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val pair = publishedOnTheLoser(collectAtHost = false)
            // The spool, the frame the delivery loop is holding, and the stage. One more would stop the bytes loop.
            val fullStage = DeliveryPolicy.DEFAULT_CAPACITY + 1 + NwSeam.DELIVERY_STAGING_CAPACITY
            repeat(fullStage) {
                pair.joiner.seam.broadcast("fill-$it".encodeToByteArray())
                testScheduler.runCurrent()
            }
            pump()
            val gate = FirstSendGate()
            pair.host.api.beforeSend = { _, _ -> gate.pass() }
            val send = launch { pair.host.seam.sendTo(pair.joiner.seam.selfId, FIRST.encodeToByteArray()) }
            pump()
            displace(pair)
            pair.joiner.seam.sendTo(pair.host.seam.selfId, AFTER.encodeToByteArray())
            pump()

            gate.open()
            pump()
            val returnedUnread = send.isCompleted
            backgroundScope.launch { pair.host.seam.incoming.collect { pair.host.received += it } }
            pump()

            assertAll(
                { assertTrue(returnedUnread, "the send must return while nobody is reading") },
                { assertEquals(listOf(FIRST), pair.joiner.saw()) },
                { assertEquals(fullStage + 1, pair.host.received.size) },
                { assertEquals(AFTER, pair.host.saw().last()) },
            )
        }

    private suspend fun NwSeam.sendOnceConnected(to: Device) {
        peers.first { to.seam.selfId in it }
        sendTo(to.seam.selfId, FIRST.encodeToByteArray())
    }
}
