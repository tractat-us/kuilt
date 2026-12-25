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
import kotlin.time.Duration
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
        val STALL_BOUND = 2_000.milliseconds

        /** Seeds under which the dedup keeps the link the host dialled; see `NwPublishSwapWindowTest`. */
        const val HOST_SEED = 0
        const val JOINER_SEED = 0

        /** A goodbye on the wire: the length prefix and the type byte. No other frame here is this small. */
        const val GOODBYE_FRAME_BYTES = Int.SIZE_BYTES + NwWire.TYPE_BYTES
        fun ByteArray.isGoodbye(): Boolean = size == GOODBYE_FRAME_BYTES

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
        val hostEndOfWinner: NwConnectionId = winner.dialerConnectionId
        val joinerEndOfWinner: NwConnectionId = winner.accepterConnectionId

        /** What the host asked the transport to carry on the losing link, in order, its hello left out. */
        fun hostWroteOnLoser(): List<String> = radio.sentFrames
            .filter { it.connectionId == hostEndOfLoser }.drop(1)
            .map { if (it.bytes.isGoodbye()) "goodbye" else it.bytes.decodeToString().takeLast(FIRST.length) }
    }

    private fun TestScope.device(
        radio: FakeNwRadio,
        name: String,
        random: Random = Random(1),
        collect: Boolean = true,
        drainBound: Duration = DRAIN_BOUND,
    ): Device {
        val api = FakeNwApi(radio, deviceId = name, serviceName = "svc-$name")
        val scope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        val seam = NwSeam(PeerId("peer-$name"), api, scope, random, drainBound = drainBound, stallBound = STALL_BOUND)
        val device = Device(api, seam)
        if (collect) {
            backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { seam.incoming.collect { device.received += it } }
        }
        return device
    }

    /** Mints a smaller nonce for each link, so that the newest of several links to one peer always wins. */
    private class NewestLinkWins : Random() {
        private var next = Byte.MAX_VALUE
        override fun nextBits(bitCount: Int): Int = 0
        override fun nextBytes(array: ByteArray, fromIndex: Int, toIndex: Int): ByteArray =
            array.also { it.fill(next--, fromIndex, toIndex) }
    }

    /** Drain the current virtual instant. Never advances time. */
    private fun TestScope.pump() = repeat(40) { testScheduler.runCurrent() }

    private suspend fun FakeNwRadio.dial(from: String, to: String): Link =
        connect(from, NwEndpoint(id = "ep-$to", serviceName = "svc-$to"))

    private suspend fun TestScope.publishedOnTheLoser(
        collectAtHost: Boolean = true,
        joinerDrainBound: Duration = DRAIN_BOUND,
    ): Pair {
        val radio = FakeNwRadio()
        val host = device(radio, "host", Random(HOST_SEED), collectAtHost)
        pump()
        val joiner = device(radio, "joiner", Random(JOINER_SEED), drainBound = joinerDrainBound)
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
        pair.radio.releaseSends(pair.hostEndOfWinner)
        pair.radio.releaseSends(pair.joinerEndOfWinner)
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
                { assertEquals(1, pair.radio.liveLinkCount, "the far end closes the link when it reads our goodbye: no timer has run") },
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

    /** A caller waits only for room in the queue, so one that goes away takes nothing back (#4368). */
    @Test
    fun aMessageWhoseSenderIsCancelledStillArrivesAheadOfTheGoodbye() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val pair = publishedOnTheLoser()
            val gate = FirstSendGate()
            pair.host.api.beforeSend = { _, _ -> gate.pass() }
            val send = launch { pair.host.seam.sendTo(pair.joiner.seam.selfId, FIRST.encodeToByteArray()) }
            pump()
            displace(pair)
            val owed = pair.hostWroteOnLoser()
            val stopped = gate.stopped

            send.cancel()
            gate.open()
            pump()

            assertAll(
                { assertEquals(1, stopped, "rig: the message was being written") },
                { assertEquals(emptyList(), owed, "rig: the goodbye was waiting for it") },
                { assertEquals(listOf(FIRST, "goodbye"), pair.hostWroteOnLoser()) },
                { assertEquals(listOf(FIRST), pair.joiner.saw()) },
                { assertEquals(1, pair.radio.liveLinkCount) },
            )
        }

    /** A send that is refused still owes the goodbye it was holding back. */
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

    /** A write that never returns is a stall, on a link being drained as on any other (#4368). */
    @Test
    fun theStallBoundEndsADrainWhoseSendIsStuck() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            // The far end has heard nothing of the message, so its own drain bound would end the link first.
            val pair = publishedOnTheLoser(joinerDrainBound = STALL_BOUND * 2)
            val gate = FirstSendGate()
            pair.host.api.beforeSend = { _, _ -> gate.pass() }
            val send = launch { pair.host.seam.sendTo(pair.joiner.seam.selfId, FIRST.encodeToByteArray()) }
            pump()
            displace(pair)
            val beforeTheBound = pair.radio.liveLinkCount

            testScheduler.advanceTimeBy(STALL_BOUND - 1.milliseconds)
            pump()
            val justBefore = pair.radio.liveLinkCount
            testScheduler.advanceTimeBy(1.milliseconds)
            pump()

            assertAll(
                { assertEquals(2, beforeTheBound, "rig: the stuck send held the drain open") },
                { assertEquals(2, justBefore, "our own write is the stall timer's to judge, not the drain bound's") },
                { assertEquals(1, pair.radio.liveLinkCount) },
                { assertEquals(2, pair.host.seam.peers.value.size, "the peer is on the other link and stays") },
                { assertTrue(send.isCompleted) },
            )
        }

    // ── what our own unfinished send must not hold up ─────────────────────────

    /**
     * The far end's goodbye says that everything it wrote on the old link is here, so what it writes on the
     * new one can be delivered. Our own send, stuck on the old link, has nothing to do with that.
     */
    @Test
    fun thePeersFramesAreReleasedByItsGoodbyeWhileOurSendIsStillStuck() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val pair = publishedOnTheLoser()
            pair.host.api.beforeSend = FirstSendGate().let { gate -> { _, _ -> gate.pass() } }
            backgroundScope.launch { pair.host.seam.sendTo(pair.joiner.seam.selfId, FIRST.encodeToByteArray()) }
            pump()
            pair.radio.holdSends(pair.joinerEndOfLoser)
            displace(pair)
            pair.joiner.seam.sendTo(pair.host.seam.selfId, AFTER.encodeToByteArray())
            pump()
            val beforeItsGoodbye = pair.host.saw()

            pair.radio.releaseSends(pair.joinerEndOfLoser)
            pump()

            assertAll(
                { assertEquals(emptyList(), beforeItsGoodbye, "rig: the frame was held until the old link's tail was in") },
                { assertEquals(listOf(AFTER), pair.host.saw(), "no timer has run, and our send is still stuck") },
                { assertEquals(2, pair.radio.liveLinkCount, "rig: the old link still waits for our send") },
            )
        }

    /** The same when the far end retired the link before we did, so its goodbye came before our drain began. */
    @Test
    fun thePeersFramesAreNotHeldWhenItsGoodbyeCameBeforeOurDrain() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val pair = publishedOnTheLoser()
            pair.host.api.beforeSend = FirstSendGate().let { gate -> { _, _ -> gate.pass() } }
            backgroundScope.launch { pair.host.seam.sendTo(pair.joiner.seam.selfId, FIRST.encodeToByteArray()) }
            pump()
            pair.radio.releaseSends(pair.hostEndOfWinner)
            pump()
            val goodbyeCame = pair.radio.sentFrames.last { it.connectionId == pair.joinerEndOfLoser }
            val drainingYet = pair.host.seam.formationSnapshot().links.count { it.role == "draining" }
            pair.joiner.seam.sendTo(pair.host.seam.selfId, AFTER.encodeToByteArray())

            pair.radio.releaseSends(pair.joinerEndOfWinner)
            pump()

            assertAll(
                { assertTrue(goodbyeCame.bytes.isGoodbye() && goodbyeCame.fate == SendFate.Delivered, "rig: $goodbyeCame") },
                { assertEquals(0, drainingYet, "rig: the host had not retired the link when the goodbye came") },
                { assertEquals(1, pair.host.seam.formationSnapshot().links.count { it.role == "draining" }, "rig") },
                { assertEquals(listOf(AFTER), pair.host.saw(), "no timer has run, and our send is still stuck") },
            )
        }

    /**
     * Two links to one peer drain at once. The first has had its tail and waits only for our send. When it
     * ends, the second link's tail is still to come, and frames on the live link must go on waiting for it.
     */
    @Test
    fun aDrainThatEndsLateDoesNotReleaseWhatANewerDrainIsHolding() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val radio = FakeNwRadio()
            val host = device(radio, "host", NewestLinkWins())
            val joiner = device(radio, "joiner", NewestLinkWins())
            radio.dial("host", "joiner")
            pump()
            val gate = FirstSendGate()
            host.api.beforeSend = { _, _ -> gate.pass() }
            launch { host.seam.sendTo(joiner.seam.selfId, FIRST.encodeToByteArray()) }
            pump()
            val second = radio.dial("host", "joiner")
            pump()
            radio.holdSends(second.accepterConnectionId)
            radio.holdSends(second.dialerConnectionId) // else the joiner reads our goodbye and closes over its own tail
            joiner.seam.sendTo(host.seam.selfId, "tail".encodeToByteArray())
            radio.dial("host", "joiner")
            pump()
            joiner.seam.sendTo(host.seam.selfId, AFTER.encodeToByteArray())
            pump()
            val drainingAtOnce = radio.liveLinkCount

            gate.open()
            pump()
            val whenTheFirstDrainEnded = host.saw()
            val liveThen = radio.liveLinkCount
            radio.releaseSends(second.accepterConnectionId)
            radio.releaseSends(second.dialerConnectionId)
            pump()

            assertAll(
                { assertEquals(3, drainingAtOnce, "rig: two links were draining beside the live one") },
                { assertEquals(2, liveThen, "rig: the first drain ended") },
                { assertEquals(emptyList(), whenTheFirstDrainEnded, "the second link's tail was still to come") },
                { assertEquals(listOf("tail", AFTER), host.saw()) },
                { assertEquals(1, radio.liveLinkCount) },
            )
        }

    /**
     * The second link is replaced while the first one's tail is still awaited. What came on it before that is being
     * held, so what comes on it afterwards must not go ahead, though the link is now being drained itself (#4368).
     */
    @Test
    fun framesOnALinkReplacedWhileAnOlderOneDrainsStayInOrder() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val radio = FakeNwRadio()
            val host = device(radio, "host", NewestLinkWins())
            val joiner = device(radio, "joiner", NewestLinkWins())
            val first = radio.dial("host", "joiner")
            pump()
            radio.holdSends(first.accepterConnectionId) // the joiner's goodbye on the first link is still to come
            radio.holdSends(first.dialerConnectionId)
            radio.dial("host", "joiner")
            pump()
            joiner.seam.sendTo(host.seam.selfId, "one".encodeToByteArray())
            pump()
            // The host is stopped at its hello on the third link, with the joiner's read. So the joiner is still on the
            // second, and the host reads "two" there just after retiring it.
            val hello = CompletableDeferred<Unit>()
            host.api.beforeSend = { _, _ -> hello.await() }
            radio.dial("joiner", "host")
            pump()
            joiner.seam.sendTo(host.seam.selfId, "two".encodeToByteArray())
            pump()
            val early = host.saw()

            hello.complete(Unit)
            pump()
            radio.releaseSends(first.accepterConnectionId)
            radio.releaseSends(first.dialerConnectionId)
            pump()

            assertAll(
                { assertEquals(emptyList(), early, "the first link's tail was still to come") },
                { assertEquals(listOf("one", "two"), host.saw()) },
            )
        }

    // ── who closes the link ───────────────────────────────────────────────────

    /**
     * The far end has said goodbye and is only reading, so it closes the link when it reaches ours. If we
     * closed it as soon as we had written, the transport could still be carrying the message.
     */
    @Test
    fun theLaterWriterLeavesTheCloseToTheFarEnd() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val pair = publishedOnTheLoser()
            val gate = FirstSendGate()
            pair.host.api.beforeSend = { _, _ -> gate.pass() }
            launch { pair.host.seam.sendTo(pair.joiner.seam.selfId, FIRST.encodeToByteArray()) }
            pump()
            displace(pair)
            pair.radio.holdSends(pair.hostEndOfLoser)
            gate.open()
            pump()
            val liveWhileCarried = pair.radio.liveLinkCount
            val written = pair.hostWroteOnLoser()

            pair.radio.releaseSends(pair.hostEndOfLoser)
            pump()

            assertAll(
                { assertEquals(listOf(FIRST, "goodbye"), written, "rig: both were accepted and neither had arrived") },
                { assertEquals(2, liveWhileCarried, "the link must stay up while it carries them") },
                { assertEquals(listOf(FIRST), pair.joiner.saw(), "sent: ${pair.radio.sentFrames}") },
                { assertEquals(1, pair.radio.liveLinkCount, "the far end closed it: no timer has run") },
            )
        }

    /**
     * Each end reads the other's goodbye before its own write has returned. Neither read the other's before
     * writing, so neither may leave the close to the other.
     */
    @Test
    fun goodbyesThatCrossStillCloseTheLink() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val pair = publishedOnTheLoser()
            val mayWrite = CompletableDeferred<Unit>()
            val mayReturn = CompletableDeferred<Unit>()
            var crossing = 0
            for ((from, to) in listOf(pair.host to pair.joiner, pair.joiner to pair.host)) {
                from.api.beforeSend = { _, _ -> mayWrite.await() }
                from.api.afterSend = { _, bytes ->
                    if (bytes.isGoodbye()) {
                        crossing++
                        mayReturn.await()
                    }
                }
                launch { from.seam.sendTo(to.seam.selfId, FIRST.encodeToByteArray()) }
            }
            pump()
            displace(pair)
            mayWrite.complete(Unit)
            pump()
            val crossed = crossing
            val liveMeanwhile = pair.radio.liveLinkCount

            mayReturn.complete(Unit)
            pump()

            assertAll(
                { assertEquals(2, crossed, "rig: both goodbyes were on the link and neither write had returned") },
                { assertEquals(2, liveMeanwhile, "rig: the link was still up") },
                { assertEquals(listOf(FIRST), pair.joiner.saw()) },
                { assertEquals(listOf(FIRST), pair.host.saw()) },
                { assertEquals(1, pair.radio.liveLinkCount, "no timer has run") },
            )
        }

    // ── what an app's call must not wait for ──────────────────────────────────

    /**
     * Ending a drain hands the peer's held frames to the bounded delivery stage, which may have no room until
     * the app reads. So a send that ends a drain must not wait for it: an app that sends and reads in one
     * coroutine would wait for itself. Here the send is refused, which ends the drain at once.
     */
    @Test
    fun aRefusedSendDoesNotWaitForTheAppToRead() =
        aSendReturnsWhileNobodyReads { gate, _ -> gate.refuse() }

    /** The same when the message went out and the goodbye after it was refused. */
    @Test
    fun aSendWhoseGoodbyeIsRefusedDoesNotWaitForTheAppToRead() =
        aSendReturnsWhileNobodyReads { gate, pair ->
            val passOne = pair.host.api.beforeSend
            pair.host.api.beforeSend = { connId, bytes ->
                if (bytes.isGoodbye()) throw NwSendFailedException("the transport refused the goodbye")
                passOne?.invoke(connId, bytes)
            }
            gate.open()
        }

    private fun aSendReturnsWhileNobodyReads(endTheDrain: (FirstSendGate, Pair) -> Unit) =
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
            pair.radio.holdSends(pair.joinerEndOfLoser)
            displace(pair)
            pair.joiner.seam.sendTo(pair.host.seam.selfId, AFTER.encodeToByteArray())
            pump()

            endTheDrain(gate, pair)
            pump()
            val returnedUnread = send.isCompleted
            val stillDraining = pair.host.seam.formationSnapshot().links.count { it.role == "draining" }
            backgroundScope.launch { pair.host.seam.incoming.collect { pair.host.received += it } }
            pump()

            assertAll(
                { assertEquals(0, stillDraining, "rig: the drain ended, so the held frame was on its way to the app") },
                { assertTrue(returnedUnread, "the send must return while nobody is reading") },
                { assertEquals(fullStage + 1, pair.host.received.size) },
                { assertEquals(AFTER, pair.host.saw().last()) },
            )
        }

    private suspend fun NwSeam.sendOnceConnected(to: Device) {
        peers.first { to.seam.selfId in it }
        sendTo(to.seam.selfId, FIRST.encodeToByteArray())
    }
}
