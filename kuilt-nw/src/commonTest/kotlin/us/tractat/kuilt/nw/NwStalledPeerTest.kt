@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class) // testScheduler drives the stall bound by hand

package us.tractat.kuilt.nw

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.FlushOutcome
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.PeerNotConnected
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * What a seam does with a peer that has stopped reading, and what its queues promise (#4368).
 *
 * `docs/architecture/nw-send.md` is the design. A peer that is not reading is a [FakeNwApi.beforeSend] that does
 * not return, which is what every binding's `send` does then. All time here is virtual and driven by hand.
 */
class NwStalledPeerTest {

    private companion object {
        val STALL_BOUND = 10.seconds
        val DRAIN_BOUND = 2.seconds
        val REPLACEMENT_BOUND = 30.seconds
        val TICK = 1.milliseconds
        const val PIECE = NwSeam.MAX_WRITE_BYTES
    }

    private class Device(val name: String, val api: FakeNwApi, val seam: NwSeam) {
        val id: PeerId get() = seam.selfId
        private val payloads = mutableListOf<ByteArray>()
        fun heard(bytes: ByteArray) { payloads += bytes }
        /** The front of each message: a test marks its messages there. */
        fun saw(): List<String> = payloads.map { it.decodeToString(0, minOf(it.size, 8)).trimEnd('.') }
        fun sizes(): List<Int> = payloads.map { it.size }
    }

    /** Mints a smaller nonce for each link, so that the newest of several links to one peer always wins. */
    private class NewestLinkWins : Random() {
        private var next = Byte.MAX_VALUE
        override fun nextBits(bitCount: Int): Int = 0
        override fun nextBytes(array: ByteArray, fromIndex: Int, toIndex: Int): ByteArray =
            array.also { it.fill(next--, fromIndex, toIndex) }
    }

    private fun TestScope.device(
        radio: FakeNwRadio,
        name: String,
        maxQueuedBytes: Int = NwSeam.DEFAULT_MAX_QUEUED_BYTES,
        stallBound: Duration = STALL_BOUND,
    ): Device {
        val api = FakeNwApi(radio, deviceId = name, serviceName = "svc-$name")
        val scope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        val seam = NwSeam(
            PeerId("peer-$name"), api, scope, NewestLinkWins(),
            inboundSilenceProbe = Duration.ZERO, drainBound = DRAIN_BOUND,
            maxQueuedBytes = maxQueuedBytes, stallBound = stallBound, replacementBound = REPLACEMENT_BOUND,
            nowMillis = { testScheduler.currentTime },
        )
        return Device(name, api, seam).also { device ->
            backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { seam.incoming.collect { device.heard(it.toByteArray()) } }
        }
    }

    /** Drain the current virtual instant. Never advances time. */
    private fun TestScope.pump() = repeat(40) { testScheduler.runCurrent() }

    private fun TestScope.advance(by: Duration) {
        testScheduler.advanceTimeBy(by)
        pump()
    }

    private suspend fun TestScope.link(radio: FakeNwRadio, from: Device, to: Device): Link =
        radio.connect(from.name, NwEndpoint(id = "ep-${to.name}", serviceName = "svc-${to.name}")).also { pump() }

    /** A message of [size] bytes with [mark] at its front. */
    private fun message(mark: String, size: Int = mark.length): ByteArray = mark.padEnd(size, '.').encodeToByteArray()

    /** Whatever [device] writes on [connId] never returns, once this is set. Returns how often it has been asked. */
    private fun stopReading(device: Device, connId: NwConnectionId): () -> Int {
        var asked = 0
        device.api.beforeSend = { on, _ -> if (on == connId) { asked++; awaitCancellation() } }
        return { asked }
    }

    // ── letting a stalled peer go ─────────────────────────────────────────────

    @Test
    fun aPeerThatTakesNothingForTheStallBoundIsLetGoAndHoldsNobodyElseUp() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val radio = FakeNwRadio()
            val a = device(radio, "a")
            val b = device(radio, "b")
            val c = device(radio, "c")
            val toC = link(radio, a, c)
            link(radio, a, b)
            val asked = stopReading(a, toC.dialerConnectionId)

            a.seam.broadcast(message("m0"))
            pump()
            repeat(9) {
                advance(STALL_BOUND / 10)
                a.seam.broadcast(message("m${it + 1}"))
                pump()
            }
            advance(STALL_BOUND / 10 - TICK)
            val justBefore = a.seam.peers.value
            val stillLinked = radio.isLive(toC.dialerConnectionId)
            advance(TICK)

            assertAll(
                { assertEquals(1, asked(), "rig: one write to C, and it never returned") },
                { assertEquals(setOf(a.id, b.id, c.id), justBefore) },
                { assertTrue(stillLinked, "not a moment before the bound") },
                { assertEquals(setOf(a.id, b.id), a.seam.peers.value) },
                { assertFalse(radio.isLive(toC.dialerConnectionId), "the binding was told to disconnect") },
                { assertEquals((0..9).map { "m$it" }, b.saw(), "B gets every message meanwhile") },
            )
        }

    /** Progress is a write that returns. The queue is full the whole time, and that is not a stall. */
    @Test
    fun aSlowPeerThatKeepsTakingBytesIsNeverLetGo() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val radio = FakeNwRadio()
            val a = device(radio, "a", maxQueuedBytes = 3_000)
            val c = device(radio, "c")
            val toC = link(radio, a, c)
            a.api.beforeSend = { _, _ -> delay(STALL_BOUND - TICK) }
            var waitedForRoom = Duration.ZERO
            val sending = launch {
                repeat(20) {
                    val from = testScheduler.currentTime
                    a.seam.broadcast(message("m$it", 1_000))
                    waitedForRoom += (testScheduler.currentTime - from).milliseconds
                }
            }
            pump()

            advance(STALL_BOUND * 21)

            assertAll(
                { assertTrue(waitedForRoom > STALL_BOUND * 10, "rig: the queue was full, for $waitedForRoom") },
                { assertTrue(sending.isCompleted) },
                { assertTrue(radio.isLive(toC.dialerConnectionId)) },
                { assertEquals((0 until 20).map { "m$it" }, c.saw()) },
            )
        }

    /** A frame goes out in pieces, and each one taken is progress. */
    @Test
    fun aLargeFrameOnASlowLinkIsProgress() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val radio = FakeNwRadio()
            val a = device(radio, "a")
            val c = device(radio, "c")
            link(radio, a, c)
            val pieces = mutableListOf<Int>()
            a.api.beforeSend = { _, bytes -> pieces += bytes.size; delay(STALL_BOUND - TICK) }

            a.seam.sendTo(c.id, message("large", PIECE * 4))
            advance(STALL_BOUND * 5)

            assertAll(
                { assertEquals(5, pieces.size, "$pieces") },
                { assertTrue(pieces.all { it <= PIECE }, "$pieces") },
                { assertEquals(listOf(PIECE * 4), c.sizes()) },
                { assertTrue(c.id in a.seam.peers.value) },
            )
        }

    /** A binding may throw a cancellation of its own out of `disconnect`. The peer goes all the same. */
    @Test
    fun aStalledPeerIsLetGoEvenIfTheDisconnectFails() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val radio = FakeNwRadio()
            val inner = FakeNwApi(radio, deviceId = "a", serviceName = "svc-a")
            var refused = 0
            val api = object : NwApi by inner {
                override suspend fun disconnect(connectionId: NwConnectionId) {
                    refused++
                    throw kotlin.coroutines.cancellation.CancellationException("minted by the binding")
                }
            }
            val scope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
            val a = NwSeam(PeerId("peer-a"), api, scope, inboundSilenceProbe = Duration.ZERO, stallBound = STALL_BOUND, nowMillis = { testScheduler.currentTime })
            val c = device(radio, "c")
            radio.connect("a", NwEndpoint(id = "ep-c", serviceName = "svc-c"))
            pump()
            val before = a.peers.value
            inner.beforeSend = { _, _ -> awaitCancellation() }

            a.broadcast(message("m"))
            advance(STALL_BOUND)

            assertAll(
                { assertEquals(setOf(a.selfId, c.id), before, "rig") },
                { assertEquals(1, refused, "rig: the disconnect failed") },
                { assertEquals(setOf(a.selfId), a.peers.value) },
            )
        }

    // ── coming back ───────────────────────────────────────────────────────────

    @Test
    fun aStalledPeerIsRefusedUntilItsBackOffIsOverAndForTwiceAsLongTheNextTime() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val radio = FakeNwRadio()
            val a = device(radio, "a")
            val c = device(radio, "c")
            val first = link(radio, a, c)
            stopReading(a, first.dialerConnectionId)
            a.seam.broadcast(message("m"))
            advance(STALL_BOUND)
            val afterTheStall = a.seam.peers.value
            val settledMeanwhile = a.seam.settledEndpoints.value

            advance(STALL_BOUND - TICK)
            val early = link(radio, c, a)
            val earlyLinkLive = radio.isLive(early.dialerConnectionId)
            val refused = a.seam.peers.value
            advance(TICK)
            val settledAfter = a.seam.settledEndpoints.value
            val second = link(radio, c, a)
            val cameBack = a.seam.peers.value

            stopReading(a, second.accepterConnectionId)
            a.seam.broadcast(message("m"))
            advance(STALL_BOUND)
            val goneAgain = a.seam.peers.value
            advance(STALL_BOUND * 2 - TICK)
            link(radio, c, a)
            val refusedForLonger = a.seam.peers.value
            advance(TICK)
            link(radio, c, a)

            assertAll(
                { assertEquals(setOf(a.id), afterTheStall, "rig") },
                { assertEquals(setOf("ep-c"), settledMeanwhile, "our own redial waits as well") },
                { assertEquals(setOf(a.id), refused) },
                { assertFalse(earlyLinkLive, "the link itself is closed") },
                { assertEquals(emptySet(), settledAfter, "our own redial may try again") },
                { assertEquals(setOf(a.id, c.id), cameBack) },
                { assertEquals(setOf(a.id), goneAgain, "rig") },
                { assertEquals(setOf(a.id), refusedForLonger) },
                { assertEquals(setOf(a.id, c.id), a.seam.peers.value) },
            )
        }

    @Test
    fun theBackOffStopsGrowingAndIsForgottenByAPeerThatBehaves() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val radio = FakeNwRadio()
            val a = device(radio, "a")
            val c = device(radio, "c")

            suspend fun refusedFor(): Duration {
                val live = link(radio, c, a)
                assertEquals(setOf(a.id, c.id), a.seam.peers.value, "rig: C is back")
                stopReading(a, live.accepterConnectionId)
                a.seam.broadcast(message("m"))
                advance(STALL_BOUND)
                val from = testScheduler.currentTime
                while (c.id !in a.seam.peers.value) {
                    advance(10.seconds)
                    link(radio, c, a)
                }
                val took = (testScheduler.currentTime - from).milliseconds
                a.api.disconnect(a.seam.formationSnapshot().links.single().let { NwConnectionId(it.connId) })
                pump()
                return took
            }

            val inARow = List(6) { refusedFor() }
            advance(NwSeam.MAX_STALL_BACK_OFF)
            val later = refusedFor()

            assertAll(
                { assertEquals(listOf(10.seconds, 20.seconds, 40.seconds, 80.seconds, 2.minutes, 2.minutes), inARow) },
                { assertEquals(10.seconds, later) },
            )
        }

    // ── waiting for room ──────────────────────────────────────────────────────

    @Test
    fun aFrameLargerThanTheWholeLimitWaitsForAnEmptyQueueAndIsNotOvertaken() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val radio = FakeNwRadio()
            val a = device(radio, "a", maxQueuedBytes = 1_000)
            val c = device(radio, "c")
            link(radio, a, c)
            val gate = CompletableDeferred<Unit>()
            a.api.beforeSend = { _, _ -> gate.await() }

            a.seam.sendTo(c.id, message("small-1", 100))
            val large = launch { a.seam.sendTo(c.id, message("large", 5_000)) }
            pump()
            val small = launch { a.seam.sendTo(c.id, message("small-2", 100)) }
            pump()
            val waiting = large.isActive to small.isActive
            gate.complete(Unit)
            pump()

            assertAll(
                { assertEquals(true to true, waiting, "the small one has room, but the large one came first") },
                { assertEquals(listOf("small-1", "large", "small-2"), c.saw()) },
            )
        }

    @Test
    fun aSenderCancelledWhileItWaitsForRoomLeavesNothingBehind() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val radio = FakeNwRadio()
            val a = device(radio, "a", maxQueuedBytes = 1_000)
            val c = device(radio, "c")
            link(radio, a, c)
            val gate = CompletableDeferred<Unit>()
            a.api.beforeSend = { _, _ -> gate.await() }
            a.seam.sendTo(c.id, message("first", 600))
            val cancelled = launch { a.seam.broadcast(message("never", 600)) }
            pump()
            val behindIt = launch { a.seam.sendTo(c.id, message("second", 100)) }
            pump()
            val waiting = cancelled.isActive && behindIt.isActive

            cancelled.cancel()
            pump()
            val letIn = behindIt.isCompleted
            gate.complete(Unit)
            pump()

            assertAll(
                { assertTrue(waiting, "rig: both were waiting") },
                { assertTrue(letIn, "the one behind it has room now") },
                { assertEquals(listOf("first", "second"), c.saw()) },
            )
        }

    @Test
    fun sendersWaitingForRoomAreLetGoWhenThePeerIs() = sendersAreLetGo { radio, a, toC ->
        val stalled = a.seam
        advance(STALL_BOUND)
        assertFalse(radio.isLive(toC.dialerConnectionId), "rig")
        assertEquals(setOf(stalled.selfId), stalled.peers.value, "rig")
    }

    @Test
    fun sendersWaitingForRoomAreLetGoWhenTheSeamCloses() = sendersAreLetGo(closes = true) { _, a, _ -> a.seam.close() }

    private fun sendersAreLetGo(closes: Boolean = false, end: suspend TestScope.(FakeNwRadio, Device, Link) -> Unit) =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val radio = FakeNwRadio()
            val a = device(radio, "a", maxQueuedBytes = 1_000)
            val c = device(radio, "c")
            val toC = link(radio, a, c)
            stopReading(a, toC.dialerConnectionId)
            a.seam.sendTo(c.id, message("first", 900))
            val sendTo = async { runCatchingCancellable { a.seam.sendTo(c.id, message("waits", 900)) } }
            val broadcast = async { runCatchingCancellable { a.seam.broadcast(message("waits", 900)) } }
            pump()
            val waiting = sendTo.isActive && broadcast.isActive

            end(radio, a, toC)
            pump()

            val failure = sendTo.await().exceptionOrNull()
            val broadcastFailure = broadcast.await().exceptionOrNull()
            assertAll(
                { assertTrue(waiting, "rig") },
                { if (closes) assertIs<IllegalStateException>(failure) else assertIs<PeerNotConnected>(failure) },
                { assertNull(broadcastFailure, "a broadcast is best effort") },
            )
        }

    // ── a flush ───────────────────────────────────────────────────────────────

    @Test
    fun aFlushWaitsForTheQueueAndNeverSaysItDrained() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val radio = FakeNwRadio()
            val a = device(radio, "a")
            val c = device(radio, "c")
            val toC = link(radio, a, c)
            val gate = CompletableDeferred<Unit>()
            a.api.beforeSend = { _, _ -> gate.await() }
            repeat(3) { a.seam.sendTo(c.id, message("m$it")) }

            val tooSoon = a.seam.flush(1.seconds)
            val flushing = async { a.seam.flush(5.seconds) }
            pump()
            val pending = flushing.isActive
            gate.complete(Unit)
            pump()
            val arrived = c.saw()
            val drained = flushing.await()
            stopReading(a, toC.dialerConnectionId)
            a.seam.sendTo(c.id, message("lost"))
            val lost = a.seam.flush(STALL_BOUND * 2)

            assertAll(
                { assertEquals(FlushOutcome.TimedOut, tooSoon) },
                { assertTrue(pending) },
                { assertEquals(listOf("m0", "m1", "m2"), arrived) },
                { assertEquals(FlushOutcome.Unsupported, drained, "the binding cannot say what a disconnect discards") },
                { assertIs<FlushOutcome.Failed>(lost, "the link was let go with the message on it") },
            )
        }

    // ── the queue of a link the dedup has replaced ────────────────────────────

    /** More than the receiver's hold takes, so that a tail left on the old link would come out of order. */
    @Test
    fun aReplacedLinksQueueGoesOutFirstOnTheNewOne() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val radio = FakeNwRadio()
            val a = device(radio, "a")
            val c = device(radio, "c")
            val old = link(radio, a, c)
            val gate = CompletableDeferred<Unit>()
            a.api.beforeSend = { on, _ -> if (on == old.dialerConnectionId) gate.await() }
            val count = NwSeam.DEFAULT_ORDERING_HOLD_CAPACITY * 2
            repeat(count) { a.seam.sendTo(c.id, message("m$it")) }
            pump()

            val new = link(radio, a, c)
            a.seam.sendTo(c.id, message("after"))
            pump()
            val early = c.saw()
            gate.complete(Unit)
            pump()

            assertAll(
                { assertEquals(emptyList(), early, "the new link waits for the frame the old one has begun") },
                { assertEquals((0 until count).map { "m$it" } + "after", c.saw()) },
                { assertEquals(3, radio.sentFrames.count { it.connectionId == old.dialerConnectionId }, "hello, m0, goodbye") },
                { assertFalse(radio.isLive(old.dialerConnectionId)) },
                { assertTrue(radio.isLive(new.dialerConnectionId)) },
            )
        }

    /**
     * The old link takes longer over its frame than the stall bound and the drain bound put together, a piece at
     * a time. It is moving, so neither ends it, and the new link, which is only waiting its turn, has not stalled.
     */
    @Test
    fun aLinkWaitingItsTurnHasNotStalledAndAMovingDrainIsNotCut() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val radio = FakeNwRadio()
            val a = device(radio, "a")
            val c = device(radio, "c")
            val old = link(radio, a, c)
            var pieces = 0
            a.api.beforeSend = { on, _ -> if (on == old.dialerConnectionId && pieces++ > 0) delay(STALL_BOUND - TICK) }
            a.seam.sendTo(c.id, message("large", PIECE * 3))
            a.seam.sendTo(c.id, message("queued"))
            pump()
            val new = link(radio, a, c)

            advance(STALL_BOUND * 2)
            val bothUp = radio.isLive(old.dialerConnectionId) && radio.isLive(new.dialerConnectionId)
            advance(STALL_BOUND * 3)

            assertAll(
                { assertTrue(bothUp) },
                { assertEquals(listOf("large", "queued"), c.saw()) },
                { assertEquals(listOf(PIECE * 3, 6), c.sizes()) },
                { assertFalse(radio.isLive(old.dialerConnectionId), "and the drain does end") },
                { assertTrue(radio.isLive(new.dialerConnectionId)) },
                { assertEquals(setOf(a.id, c.id), a.seam.peers.value) },
            )
        }

    /** The far end threw its part of the frame away with the link, so the whole of it can go again. */
    @Test
    fun aFrameTheOldLinkCouldNotFinishGoesFirstOnTheNewOne() = theOldLinkEndsPartWay { radio, _, c, old ->
        c.api.disconnect(old.accepterConnectionId)
        assertFalse(radio.isLive(old.dialerConnectionId), "rig")
    }

    @Test
    fun aFrameTheOldLinkStalledOnGoesFirstOnTheNewOne() = theOldLinkEndsPartWay { _, _, _, _ -> advance(STALL_BOUND) }

    private fun theOldLinkEndsPartWay(end: suspend TestScope.(FakeNwRadio, Device, Device, Link) -> Unit) =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val radio = FakeNwRadio()
            val a = device(radio, "a")
            val c = device(radio, "c")
            val old = link(radio, a, c)
            var pieces = 0
            a.api.beforeSend = { on, _ -> if (on == old.dialerConnectionId && ++pieces == 3) awaitCancellation() }
            a.seam.sendTo(c.id, message("large", PIECE * 4))
            a.seam.sendTo(c.id, message("queued"))
            pump()
            link(radio, a, c)
            val before = c.saw()

            end(radio, a, c, old)
            pump()

            assertAll(
                { assertEquals(3, pieces, "rig: two pieces of five had gone") },
                { assertEquals(emptyList(), before, "rig") },
                { assertEquals(listOf("large", "queued"), c.saw(), "once, whole, and first") },
                { assertEquals(listOf(PIECE * 4, 6), c.sizes()) },
                { assertEquals(setOf(a.id, c.id), a.seam.peers.value, "the peer is on the other link, and is not refused") },
            )
        }

    /**
     * The one frame a replaced link can lose. Its last piece had been handed over when the link ended, so the far
     * end may have all of it, and nothing says so. Here it did arrive, and sending it again would deliver it twice.
     */
    @Test
    fun aFrameThatMayHaveArrivedIsNotSentAgain() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val radio = FakeNwRadio()
            val a = device(radio, "a")
            val c = device(radio, "c")
            val old = link(radio, a, c)
            var unanswered = 0
            a.api.afterSend = { on, _ -> if (on == old.dialerConnectionId) { unanswered++; awaitCancellation() } }
            a.seam.sendTo(c.id, message("doubtful"))
            a.seam.sendTo(c.id, message("queued"))
            pump()
            link(radio, a, c)

            advance(STALL_BOUND)

            assertAll(
                { assertEquals(1, unanswered, "rig: it was delivered, and the write never returned") },
                { assertEquals(listOf("doubtful", "queued"), c.saw()) },
            )
        }

    // ── how long a replaced link may hold back the one that replaced it ───────

    /**
     * The old link takes a piece just inside each stall bound, so it never stalls. It is cut off all the same once
     * it has held the new link back for [REPLACEMENT_BOUND], and its frame starts again there.
     */
    @Test
    fun anOldLinkThatOnlyJustMovesHoldsTheNewOneBackForNoLongerThanItsBound() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val radio = FakeNwRadio()
            val a = device(radio, "a")
            val c = device(radio, "c")
            val old = link(radio, a, c)
            var pieces = 0
            a.api.beforeSend = { on, _ -> if (on == old.dialerConnectionId && pieces++ > 0) delay(STALL_BOUND - TICK) }
            a.seam.sendTo(c.id, message("before"))
            a.seam.sendTo(c.id, message("large", PIECE * 8))
            a.seam.sendTo(c.id, message("queued"))
            pump()
            advance(STALL_BOUND) // "large" has begun
            val new = link(radio, a, c)

            advance(REPLACEMENT_BOUND - TICK)
            val justBefore = c.saw()
            val oldStillUp = radio.isLive(old.dialerConnectionId)
            advance(TICK)

            assertAll(
                { assertEquals(listOf("before"), justBefore, "not a moment before the bound") },
                { assertTrue(oldStillUp) },
                { assertEquals(listOf("before", "large", "queued"), c.saw(), "once, whole and in order") },
                { assertEquals(listOf(6, PIECE * 8, 6), c.sizes()) },
                { assertFalse(radio.isLive(old.dialerConnectionId), "the binding was told to disconnect") },
                { assertTrue(radio.isLive(new.dialerConnectionId)) },
                { assertEquals(setOf(a.id, c.id), a.seam.peers.value) },
            )
        }

    /**
     * A last piece may not be sent twice, so it is not begun unless it is sure to be over in time. Here the old link
     * reaches it either just in time, and finishes, or too late, and is cut off instead.
     */
    @Test
    fun aLastPieceIsBegunOnlyIfItIsSureToBeOverWithinTheBound() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            for ((size, finishesOnTheOldLink) in listOf(PIECE * 3 to true, PIECE * 4 to false)) {
                val radio = FakeNwRadio()
                val a = device(radio, "a")
                val c = device(radio, "c")
                val old = link(radio, a, c)
                var pieces = 0
                a.api.beforeSend = { on, _ -> if (on == old.dialerConnectionId && pieces++ in 1..size / PIECE) delay(STALL_BOUND - TICK) }
                a.seam.sendTo(c.id, message("large", size))
                a.seam.sendTo(c.id, message("queued"))
                pump()
                val new = link(radio, a, c)

                advance(REPLACEMENT_BOUND)
                val within = c.saw()
                val lastWrites = radio.sentFrames.count { it.connectionId == old.dialerConnectionId }
                advance(REPLACEMENT_BOUND)

                assertAll(
                    { assertEquals(listOf("large", "queued"), within, "$size") },
                    { assertEquals(within, c.saw(), "$size: and nothing twice") },
                    // Hello, then every piece and a goodbye, or every piece but the last.
                    { assertEquals(if (finishesOnTheOldLink) 6 else 5, lastWrites, "$size: writes on the old link") },
                    { assertTrue(radio.isLive(new.dialerConnectionId), "$size") },
                )
                a.seam.close()
                c.seam.close()
            }
        }

    /** The bound falls just before, exactly when, or just after a piece in the middle of the frame is taken. */
    @Test
    fun aPieceTakenAsTheBoundFallsMakesNoDifference() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            for (taken in listOf(REPLACEMENT_BOUND - TICK, REPLACEMENT_BOUND, REPLACEMENT_BOUND + TICK)) {
                val radio = FakeNwRadio()
                val a = device(radio, "a")
                val c = device(radio, "c")
                val old = link(radio, a, c)
                val from = testScheduler.currentTime.milliseconds
                val times = ArrayDeque(listOf(Duration.ZERO, 7.seconds, 14.seconds, 21.seconds, taken, 35.seconds))
                a.api.beforeSend = { on, _ ->
                    if (on == old.dialerConnectionId) delay(times.removeFirst() + from - testScheduler.currentTime.milliseconds)
                }
                a.seam.sendTo(c.id, message("large", PIECE * 8))
                a.seam.sendTo(c.id, message("queued"))
                pump()
                link(radio, a, c)
                advance(REPLACEMENT_BOUND)
                val atTheBound = c.saw()
                advance(STALL_BOUND)

                assertAll(
                    { assertEquals(listOf("large", "queued"), atTheBound, "$taken") },
                    { assertEquals(atTheBound, c.saw(), "$taken: and nothing twice") },
                    { assertFalse(radio.isLive(old.dialerConnectionId), "$taken") },
                    { assertTrue(times.size <= 1, "rig: the piece at $taken was under way") },
                )
                a.seam.close()
                c.seam.close()
            }
        }

    /**
     * The last piece is out already when the bound falls, which takes a stall bound longer than it. The old link is
     * then left to finish, whether it does so just before the bound, at it or just after: the frame may have arrived.
     */
    @Test
    fun aLastPieceThatIsOutWhenTheBoundFallsIsLeftToFinish() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            for (taken in listOf(REPLACEMENT_BOUND - TICK, REPLACEMENT_BOUND, REPLACEMENT_BOUND + TICK)) {
                val radio = FakeNwRadio()
                val a = device(radio, "a", stallBound = REPLACEMENT_BOUND * 2)
                val c = device(radio, "c")
                val old = link(radio, a, c)
                // Delivered at once, and reported as taken only later.
                a.api.afterSend = { on, bytes -> if (on == old.dialerConnectionId && bytes.size > 6) delay(taken) }
                a.seam.sendTo(c.id, message("doubtful"))
                a.seam.sendTo(c.id, message("queued"))
                pump()
                val new = link(radio, a, c)
                advance(REPLACEMENT_BOUND + TICK)

                assertAll(
                    { assertEquals(listOf("doubtful", "queued"), c.saw(), "$taken") },
                    { assertTrue(radio.isLive(new.dialerConnectionId), "$taken") },
                )
                a.seam.close()
                c.seam.close()
            }
        }

    /** The wait is for the old link's frame, so it does not start again when the link that waits is replaced too. */
    @Test
    fun aReplacementThatIsReplacedWhileItWaitsDoesNotStartTheBoundAgain() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val radio = FakeNwRadio()
            val a = device(radio, "a")
            val c = device(radio, "c")
            val old = link(radio, a, c)
            var pieces = 0
            a.api.beforeSend = { on, _ -> if (on == old.dialerConnectionId && pieces++ > 0) delay(STALL_BOUND - TICK) }
            a.seam.sendTo(c.id, message("large", PIECE * 8))
            a.seam.sendTo(c.id, message("queued"))
            pump()
            link(radio, a, c)
            advance(REPLACEMENT_BOUND / 2)
            val newest = link(radio, a, c)

            advance(REPLACEMENT_BOUND / 2 - TICK)
            val justBefore = c.saw()
            advance(TICK)

            assertAll(
                { assertEquals(emptyList(), justBefore) },
                { assertEquals(listOf("large", "queued"), c.saw()) },
                { assertFalse(radio.isLive(old.dialerConnectionId)) },
                { assertTrue(radio.isLive(newest.dialerConnectionId)) },
            )
        }

    /** A link that has had its turn, and is replaced part-way through a frame of its own, has the whole bound. */
    @Test
    fun aReplacementThatIsReplacedPartWayThroughAFrameHasABoundOfItsOwn() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val radio = FakeNwRadio()
            val a = device(radio, "a")
            val c = device(radio, "c")
            val slow = mutableSetOf(link(radio, a, c).dialerConnectionId)
            val begun = mutableSetOf<NwConnectionId>()
            a.api.beforeSend = { on, bytes -> if (on in slow && bytes.size == PIECE && !begun.add(on)) delay(STALL_BOUND - TICK) }
            a.seam.sendTo(c.id, message("large", PIECE * 8))
            a.seam.sendTo(c.id, message("queued"))
            pump()
            slow += link(radio, a, c).dialerConnectionId
            advance(REPLACEMENT_BOUND + 5.seconds) // the second link has begun the frame again
            val last = link(radio, a, c)

            advance(REPLACEMENT_BOUND - TICK)
            val justBefore = c.saw()
            advance(TICK)

            assertAll(
                { assertEquals(emptyList(), justBefore) },
                { assertEquals(listOf("large", "queued"), c.saw()) },
                { assertEquals(2, begun.size, "rig: both began it") },
                { assertEquals(listOf(false, false), slow.map { radio.isLive(it) }) },
                { assertTrue(radio.isLive(last.dialerConnectionId)) },
            )
        }

    /**
     * Neither the wait nor the old link's end counts as a stall. The new link has a whole stall bound for its first
     * write, and when the peer does stall for the first time, it is refused for the shortest back-off.
     */
    @Test
    fun beingHeldBackIsNoStallOfThePeersOrTheNewLinks() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val radio = FakeNwRadio()
            val a = device(radio, "a")
            val c = device(radio, "c")
            val old = link(radio, a, c)
            var onTheOldLink = 0
            var onTheNewLink = 0
            a.api.beforeSend = { on, bytes ->
                when {
                    on == old.dialerConnectionId -> if (onTheOldLink++ > 0) delay(STALL_BOUND - TICK)
                    bytes.size == PIECE && onTheNewLink++ == 0 -> delay(STALL_BOUND - TICK)
                    bytes.size == PIECE -> awaitCancellation()
                }
            }
            a.seam.sendTo(c.id, message("large", PIECE * 8))
            pump()
            link(radio, a, c)
            advance(REPLACEMENT_BOUND + STALL_BOUND - TICK)
            val firstWriteOver = a.seam.peers.value
            advance(STALL_BOUND - TICK)
            val beforeTheStall = a.seam.peers.value
            advance(TICK)
            val afterTheStall = a.seam.peers.value
            advance(STALL_BOUND - TICK)
            link(radio, a, c)
            val stillRefused = a.seam.peers.value
            advance(TICK)
            link(radio, a, c)

            val both = setOf(a.id, c.id)
            assertAll(
                { assertEquals(2, onTheNewLink, "rig: one slow write, and one that never returned") },
                { assertEquals(both, firstWriteOver) },
                { assertEquals(both, beforeTheStall) },
                { assertEquals(setOf(a.id), afterTheStall) },
                { assertEquals(setOf(a.id), stillRefused) },
                { assertEquals(both, a.seam.peers.value, "refused for one stall bound, as for a first stall") },
            )
        }

    /** Senders and frames held back behind the old link are let go when the seam closes, as any others are. */
    @Test
    fun aCloseLetsGoOfALinkThatIsWaitingItsTurn() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val radio = FakeNwRadio()
            val a = device(radio, "a", maxQueuedBytes = 1_000)
            val c = device(radio, "c")
            val old = link(radio, a, c)
            stopReading(a, old.dialerConnectionId)
            a.seam.sendTo(c.id, message("first", 900))
            val waiting = async { runCatchingCancellable { a.seam.sendTo(c.id, message("waits", 900)) } }
            pump()
            link(radio, a, c)
            // The queue is on the new link now, so the sender has room there and returns; the next one waits.
            val next = async { runCatchingCancellable { a.seam.sendTo(c.id, message("next", 900)) } }
            pump()
            val moved = waiting.isCompleted to next.isActive

            a.seam.close()
            pump()
            val failure = next.await().exceptionOrNull()

            assertAll(
                { assertEquals(true to true, moved, "rig") },
                { assertIs<IllegalStateException>(failure) },
                { assertEquals(0, radio.liveLinkCount) },
                { assertTrue(a.seam.tornDown.isCompleted, "every writer has ended") },
            )
        }
}
