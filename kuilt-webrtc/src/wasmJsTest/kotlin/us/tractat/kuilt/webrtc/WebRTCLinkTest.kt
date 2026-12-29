@file:OptIn(ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.webrtc

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import us.tractat.kuilt.core.CloseReason
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PayloadTooLarge
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.Tag
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.webrtc.internal.RtcPeerConnectionFacade
import us.tractat.kuilt.webrtc.internal.RtcPeerConnectionFacadeFactory
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** What becomes of a session over a data channel that opened. */
class WebRTCLinkTest {
    /** #4526: the browser takes every send, so only the far end's silence shows that nobody reads. */
    @Test
    fun aFarEndThatStopsReadingIsLetGo() = pair { ann, bob ->
        backgroundScope.launch { bob.incoming.collect { awaitCancellation() } }
        var sent = 0
        backgroundScope.launch {
            runCatchingCancellable { repeat(2_000) { ann.broadcast(ByteArray(16 * 1024)); sent++ } }
        }
        advanceTimeBy(1.seconds)
        val sentAtOnce = sent
        advanceTimeBy(8.seconds)
        val stateBefore = ann.state.value
        val sentBefore = sent
        advanceTimeBy(2.seconds)
        val torn = assertIs<SeamState.Torn>(ann.state.value)
        assertAll(
            { assertTrue(sentAtOnce > 0 && sentBefore == sentAtOnce, "rig: a frame had to wait, after $sentAtOnce and $sentBefore") },
            { assertEquals(SeamState.Woven, stateBefore, "9 s is not yet a stall") },
            { assertContains(assertIs<CloseReason.Error>(torn.reason).throwable.message.orEmpty(), "Stalled") },
            { assertEquals(setOf(PeerId("ann")), ann.peers.value) },
        )
    }

    /** A frame each 8 s against a limit of 10 s. The frames are more than both ends' queues and a window hold. */
    @Test
    fun aFarEndThatReadsSlowlyIsKept() = pair { ann, bob ->
        val frames = 800
        var got = 0
        backgroundScope.launch { bob.incoming.collect { delay(8.seconds); got++ } }
        val sending = async { repeat(frames) { ann.broadcast(ByteArray(16 * 1024)) } }
        advanceTimeBy(100.seconds)
        val waited = sending.isActive
        advanceTimeBy(8.seconds * frames)
        assertAll(
            { assertTrue(waited, "rig: the sender had to wait") },
            { assertEquals(frames, got) },
            { assertEquals(SeamState.Woven, ann.state.value) },
        )
    }

    /** #2427. Closing the channel makes the browser say that it closed, while the seam's own close still runs. */
    @Test
    fun theReasonOfALocalCloseSurvivesTheChannelCloseItCauses() = runTest {
        val seam = rawFarEnd { facade ->
            object : RtcPeerConnectionFacade by facade {
                override suspend fun close() {
                    facade.close()
                    yield()
                }
            }
        }.greetAsBob()
        seam.close(CloseReason.Normal)
        runCurrent()
        assertEquals<SeamState>(SeamState.Torn(CloseReason.Normal), seam.state.value)
    }

    /** #2427, the other way round: the peer did go away, and a routine close after that does not say otherwise. */
    @Test
    fun theReasonOfARemoteCloseSurvivesALocalOne() = runTest {
        val rig = rawFarEnd()
        val seam = rig.greetAsBob()
        rig.far.close()
        seam.state.first { it is SeamState.Torn }
        seam.close(CloseReason.Normal)
        assertEquals<SeamState>(SeamState.Torn(CloseReason.RemoteRequested), seam.state.value)
    }

    @Test
    fun sendsAfterTheFarEndHasLeftThrow() = runTest {
        val rig = rawFarEnd()
        val seam = rig.greetAsBob()
        rig.far.close()
        seam.state.first { it is SeamState.Torn }
        assertFailsWith<IllegalStateException> { seam.broadcast(byteArrayOf(1)) }
        assertFailsWith<IllegalStateException> { seam.sendTo(PeerId("bob"), byteArrayOf(1)) }
    }

    /** The peer connection holds sockets, and nobody else would close it. */
    @Test
    fun aSeamWhoseFarEndLeftClosesItsOwnConnection() = runTest {
        val closed = CompletableDeferred<Unit>()
        val rig = rawFarEnd { facade ->
            object : RtcPeerConnectionFacade by facade {
                override suspend fun close() {
                    closed.complete(Unit)
                    facade.close()
                }
            }
        }
        val seam = rig.greetAsBob()
        val before = closed.isCompleted
        rig.far.close()
        seam.state.first { it is SeamState.Torn }
        runCurrent()
        assertEquals(listOf(false, true), listOf(before, closed.isCompleted))
    }

    /** What an app that has met its peer reads on the wire. */
    @Test
    fun aFrameGoesOutInOneTaggedPiece() = runTest {
        val rig = rawFarEnd()
        val seam = rig.greetAsBob()
        seam.broadcast("hi".encodeToByteArray())
        runCurrent()
        seam.close()
        assertEquals("126869", rig.far.incomingBytes.toList().last().toHexString())
    }

    /** Before the channel opens nothing else owns the peer connection. */
    @Test
    fun aWeaveThatFailsOrIsCancelledBeforeTheChannelOpensClosesTheConnection() = runTest {
        val failed = NeverOpensFacade(failWith = IllegalStateException("ICE failed"))
        val failure = runCatchingCancellable { hostOver(failed) }.exceptionOrNull()
        val cancelled = NeverOpensFacade()
        val weaving = launch { hostOver(cancelled) }
        runCurrent()
        val waited = weaving.isActive
        weaving.cancel()
        runCurrent()
        assertAll(
            { assertEquals("ICE failed", failure?.message) },
            { assertTrue(failed.closed) },
            { assertTrue(waited, "rig: the weave waited for the channel") },
            { assertTrue(cancelled.closed) },
        )
    }

    /** The far end offers no feature, so nothing counts what it sends. The app never reads. */
    @Test
    fun anUnpacedFarEndThatRunsAheadOfAnAppThatNeverReadsIsCut() = runTest {
        val rig = rawFarEnd()
        rig.far.sendBytes(PLAIN_BOBS_HELLO)
        val seam = rig.weaving.await().getOrThrow()
        val message = ByteArray(256 * 1024)
        var sent = 0
        while (sent < 2_000 && seam.state.value == SeamState.Woven) {
            rig.far.sendBytes(message)
            sent++
            runCurrent()
        }
        val torn = assertIs<SeamState.Torn>(seam.state.value)
        assertAll(
            { assertTrue(sent > 64, "rig: it took $sent messages") },
            { assertContains(assertIs<CloseReason.Error>(torn.reason).throwable.message.orEmpty(), "ahead of this one") },
            { assertEquals(setOf(PeerId("ann")), seam.peers.value) },
        )
        // It ends only because Ann closed the channel.
        rig.far.incomingBytes.toList()
    }

    /** 5 s of a working path, 20 s without one, and the 5 s that are left. */
    @Test
    fun theClockStandsStillWhileThePathIsOut() = overAPath { rig, seam ->
        seam.broadcast(byteArrayOf(1))
        advanceTimeBy(5.seconds)
        rig.ann.emitIceConnectionState(IceConnectionState.Disconnected)
        advanceTimeBy(20.seconds)
        rig.ann.emitIceConnectionState(IceConnectionState.Connected)
        advanceTimeBy(4.seconds)
        val stillThere = seam.state.value
        advanceTimeBy(2.seconds)
        assertEquals(SeamState.Woven, stillThere)
        assertContains(seam.lossMessage(), "Stalled")
    }

    @Test
    fun aFarEndThatAnswersOnceThePathIsBackIsKept() = overAPath { rig, seam ->
        seam.broadcast(byteArrayOf(1))
        advanceTimeBy(5.seconds)
        rig.ann.emitIceConnectionState(IceConnectionState.Disconnected)
        advanceTimeBy(20.seconds)
        rig.ann.emitIceConnectionState(IceConnectionState.Connected)
        rig.far.sendBytes(BOBS_FIRST_REPORT)
        advanceTimeBy(120.seconds)
        assertEquals(SeamState.Woven, seam.state.value)
        seam.close()
    }

    /** The browser should have given up by then. Nothing is on its way here, so the stall clock never ran. */
    @Test
    fun aPathThatStaysOutEndsTheLink() = overAPath { rig, seam ->
        rig.ann.emitIceConnectionState(IceConnectionState.Disconnected)
        advanceTimeBy(29.seconds)
        val stillThere = seam.state.value
        advanceTimeBy(2.seconds)
        assertEquals(SeamState.Woven, stillThere)
        assertContains(seam.lossMessage(), "PathOut")
    }

    @Test
    fun iceThatGivesUpEndsTheLinkAtOnce() = runTest {
        val messages = listOf(IceConnectionState.Failed, IceConnectionState.Closed).map { end ->
            val rig = rawFarEnd()
            val seam = rig.greetAsBob()
            rig.ann.emitIceConnectionState(IceConnectionState.Connected)
            runCurrent()
            assertEquals(SeamState.Woven, seam.state.value)
            rig.ann.emitIceConnectionState(end)
            runCurrent()
            seam.lossMessage()
        }
        assertAll({ assertContains(messages[0], "ICE is Failed") }, { assertContains(messages[1], "ICE is Closed") })
    }

    /**
     * The browser tells each end what it may send, and nobody what the other may. Each `Open` says what its end takes in,
     * so the larger one sends no frame that would cost the link.
     */
    @Test
    fun anEndWithALargerLimitLearnsWhatTheOtherTakesIn() = pair(maxMessageBytes = 20 * MIB, farMaxMessageBytes = 32 * MIB) { ann, bob ->
        val arriving = async { ann.incoming.first() }
        bob.broadcast(ByteArray(20 * MIB))
        val got = arriving.await().payloadSize
        assertFailsWith<PayloadTooLarge> { bob.sendTo(ann.selfId, ByteArray(20 * MIB + 1)) }
        assertAll(
            { assertEquals(20 * MIB, ann.maxPayloadBytes) },
            { assertEquals(20 * MIB, bob.maxPayloadBytes) },
            { assertEquals(20 * MIB, got) },
            { assertEquals(listOf<SeamState>(SeamState.Woven, SeamState.Woven), listOf(ann.state.value, bob.state.value)) },
        )
    }

    /**
     * #3144: Ann's browser takes no more than 16 KiB in one message. That limits her pieces, and neither what she sends
     * whole nor what she takes in.
     */
    @Test
    fun aBrowserWithSmallMessagesSendsLargeFrames() = pair(maxMessageBytes = 16 * 1024, farMaxMessageBytes = 32 * MIB) { ann, bob ->
        // First, since a broadcast over the budget is dropped in silence, and the wait below would then never end.
        assertAll(
            { assertEquals(16 * MIB, ann.maxPayloadBytes, "Ann's budget") },
            { assertEquals(16 * MIB, bob.maxPayloadBytes, "Bob's budget") },
        )
        val toAnn = async { ann.incoming.first() }
        val toBob = async { bob.incoming.first() }
        val large = ByteArray(16 * MIB) { (it % 251).toByte() }
        ann.broadcast(large)
        bob.broadcast(large)
        val got = listOf(toBob.await(), toAnn.await())
        assertAll(
            { assertTrue(got.all { it.toByteArray().contentEquals(large) }, "each frame whole") },
            { assertEquals(listOf<SeamState>(SeamState.Woven, SeamState.Woven), listOf(ann.state.value, bob.state.value)) },
        )
    }

    private fun Seam.lossMessage(): String =
        assertIs<CloseReason.Error>(assertIs<SeamState.Torn>(state.value).reason).throwable.message.orEmpty()

    /** Ann's seam to a Bob who says nothing after his `Open`, on a path that works. */
    private fun overAPath(body: suspend TestScope.(RawFarEnd, Seam) -> Unit): TestResult = runTest {
        val rig = rawFarEnd()
        val seam = rig.greetAsBob()
        rig.ann.emitIceConnectionState(IceConnectionState.Connected)
        runCurrent()
        body(rig, seam)
    }

    private suspend fun hostOver(facade: RtcPeerConnectionFacade): Seam {
        val facades = object : RtcPeerConnectionFacadeFactory {
            override fun create(iceConfig: IceConfig, hostInitiated: Boolean) = facade
        }
        return WebRTCPeerLinkFactory(PairedSignalingChannels.pair().first, "room", IceConfig.NoServers, facades).host(Pattern("ann"))
    }

    private fun pair(
        maxMessageBytes: Int = 256 * 1024,
        farMaxMessageBytes: Int = maxMessageBytes,
        body: suspend TestScope.(ann: Seam, bob: Seam) -> Unit,
    ): TestResult = runTest {
        val (annsFacades, bobsFacades) = PairedFacadeFactory.pair(maxMessageBytes, farMaxMessageBytes)
        val (annsSignals, bobsSignals) = PairedSignalingChannels.pair()
        val ann = async {
            WebRTCPeerLinkFactory(annsSignals, "room", IceConfig.NoServers, annsFacades)
                .weave(HOST_AS_ANN)
        }
        val bob = async {
            WebRTCPeerLinkFactory(bobsSignals, "room", IceConfig.NoServers, bobsFacades).weave(
                Rendezvous.Existing(
                    object : Tag {
                        override val sessionName = "bob"
                        override val peerKey = "room"
                    },
                    selfId = PeerId("bob"),
                ),
            )
        }
        body(ann.await(), bob.await())
        ann.await().close()
        bob.await().close()
    }
}

private const val MIB = 1024 * 1024
