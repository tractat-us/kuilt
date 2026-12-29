@file:OptIn(ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.core.fabric

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.FlushOutcome
import us.tractat.kuilt.core.PayloadTooLarge
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.PeerNotConnected
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.connectionPair
import us.tractat.kuilt.test.fabric.testLinkTraits
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * A mesh queues what it sends for each peer, and not for each link (#4572). `docs/architecture/nw-send.md`, part 1, has the
 * rules. The far ends are played by hand, so that a test decides which link takes a frame, and how far.
 */
class MeshPeerQueueTest {
    private val a = PeerId("a")
    private val b = PeerId("b")

    // ── a full queue ──

    /** Room for three frames of [ONE_KIB], the one in hand included. */
    @Test
    fun aBroadcastWaitsOnlyOnceAPeersQueueIsFull(): TestResult = test {
        val hub = testMesh("hub", maxQueuedBytes = 3 * ONE_KIB)
        val stopped = join(hub, a)
        val reader = join(hub, b)
        stopped.stop()
        val returned = mutableListOf<Int>()
        backgroundScope.launch {
            for (n in 1..5) {
                hub.broadcast(kib(n))
                returned += n
            }
        }
        runCurrent()
        val before = returned.toList()
        val heardBefore = reader.heard.toList()
        advanceTimeBy(DEFAULT_MESH_STALL_BOUND)
        runCurrent()
        assertAll(
            { assertEquals(listOf(1, 2, 3), before, "the fourth has no room") },
            { assertEquals(listOf(1, 2, 3, 4), heardBefore, "the other peer has room for it, and does not wait") },
            { assertEquals((1..5).toList(), returned, "the peer that has stopped is let go, and nobody waits any more") },
            { assertEquals(setOf(hub.selfId, b), hub.peers.value) },
            { assertEquals((1..5).toList(), reader.heard) },
        )
    }

    @Test
    fun aFrameLargerThanTheWholeQueueGoesInAlone(): TestResult = test {
        val hub = testMesh("hub", maxQueuedBytes = ONE_KIB / 2)
        val far = join(hub, a)
        far.stop()
        val second = async { hub.broadcast(kib(1)); hub.broadcast(kib(2)) }
        runCurrent()
        val waited = second.isActive
        far.goOn()
        runCurrent()
        assertAll({ assertTrue(waited) }, { assertEquals(listOf(1, 2), far.heard) }, { assertTrue(second.isCompleted) })
    }

    /** The large one came first. If small ones could pass it, a stream of them would keep it out for ever. */
    @Test
    fun aSmallFrameDoesNotPassALargeOneThatWaitsForRoom(): TestResult = test {
        val hub = testMesh("hub", maxQueuedBytes = 3 * ONE_KIB)
        val far = join(hub, a)
        far.stop()
        for (n in 1..2) hub.broadcast(kib(n))
        val large = async { hub.broadcast(ByteArray(2 * ONE_KIB - MeshWire.TYPE_BYTES) { 3 }) }
        val small = async { hub.broadcast(byteArrayOf(4)) }
        runCurrent()
        val waiting = large.isActive to small.isActive
        far.goOn()
        runCurrent()
        assertAll({ assertEquals(true to true, waiting) }, { assertEquals(listOf(1, 2, 3, 4), far.heard) })
    }

    // ── another link replaces the peer's ──

    /** The first link takes no more, but it is there. So the frame in hand stays, and nothing may pass it. */
    @Test
    fun theFrameInHandIsFinishedOnTheOldLinkAndTheRestFollowsOnTheNew(): TestResult = test {
        val hub = testMesh("hub")
        val old = join(hub, a, nonce = 0xFF)
        old.stop()
        for (n in 1..3) hub.broadcast(byteArrayOf(n.toByte()))
        runCurrent()
        val new = join(hub, a, nonce = 0)
        val early = new.heard.toList()
        old.goOn()
        runCurrent()
        assertAll(
            { assertEquals(emptyList(), early, "rig: the first is still on the old link") },
            { assertEquals(listOf(1), old.heard) },
            { assertEquals(listOf(2, 3), new.heard) },
            { assertTrue(old.saidGoodbye, "behind the frame, and nothing follows it") },
        )
    }

    /** Its third piece was never offered, so the far end cannot have all of it. */
    @Test
    fun aFrameThatItsLinkDidNotFinishIsSentAgainOnTheNewOne(): TestResult = test {
        val hub = testMesh("hub")
        val old = join(hub, a, nonce = 0xFF)
        old.stopAfter(1)
        val sending = async { hub.sendTo(a, threePieces(1)) }
        runCurrent()
        hub.broadcast(byteArrayOf(2))
        val new = join(hub, a, nonce = 0)
        val early = new.heard.toList()
        old.fail()
        runCurrent()
        sending.await()
        assertAll(
            { assertEquals(emptyList(), early) },
            { assertEquals(listOf(1, 2), new.heard, "whole, and ahead of what is behind it") },
            { assertEquals(setOf(hub.selfId, a), hub.peers.value) },
        )
    }

    /** The transport was given all of it. Sent again it could come twice, so its sender is told. */
    @Test
    fun aFrameWhoseLastPieceWasOfferedIsNotSentAgain(): TestResult = test {
        val hub = testMesh("hub")
        val old = join(hub, a, nonce = 0xFF)
        old.stop()
        val sending = async { runCatchingCancellable { hub.sendTo(a, byteArrayOf(1)) }.exceptionOrNull() }
        runCurrent()
        hub.broadcast(byteArrayOf(2))
        val new = join(hub, a, nonce = 0)
        old.fail()
        val told = sending.await()
        runCurrent()
        assertAll(
            { assertIs<PeerNotConnected>(told) },
            { assertEquals(listOf(2), new.heard) },
            { assertEquals(setOf(hub.selfId, a), hub.peers.value, "she is still there") },
        )
    }

    /** The new link carries less than the one that was live when the frame was queued. That is no fault of the peer. */
    @Test
    fun aFrameThatTheNewLinkCannotCarryCostsNobodyAPlace(): TestResult = test {
        val hub = testMesh("hub")
        val old = join(hub, a, nonce = 0xFF)
        old.stop()
        hub.broadcast(byteArrayOf(1))
        runCurrent()
        hub.broadcast(kib(2))
        val sending = async { runCatchingCancellable { hub.sendTo(a, kib(3)) }.exceptionOrNull() }
        runCurrent()
        val new = join(hub, a, nonce = 0, carries = 200)
        hub.broadcast(byteArrayOf(4))
        old.goOn()
        val told = sending.await()
        runCurrent()
        assertAll(
            { assertEquals(kib(3).size, assertIs<PayloadTooLarge>(told).payloadBytes) },
            { assertEquals(listOf(4), new.heard) },
            { assertEquals(setOf(hub.selfId, a), hub.peers.value) },
        )
    }

    // ── the peer goes ──

    @Test
    fun aPeerThatComesBackGetsNoneOfWhatWasQueuedForIt(): TestResult = test {
        val hub = testMesh("hub")
        val first = join(hub, a)
        first.stop()
        for (n in 1..3) hub.broadcast(byteArrayOf(n.toByte()))
        runCurrent()
        first.fail()
        runCurrent()
        val gone = hub.peers.value
        val again = join(hub, a)
        hub.broadcast(byteArrayOf(4))
        runCurrent()
        assertAll({ assertEquals(setOf(hub.selfId), gone) }, { assertEquals(listOf(4), again.heard) })
    }

    // ── cancelling ──

    @Test
    fun aCancelledSendToTakesItsFrameOutOfTheQueue(): TestResult = test {
        val hub = testMesh("hub", maxQueuedBytes = 2 * ONE_KIB)
        val far = join(hub, a)
        far.stop()
        hub.broadcast(kib(1))
        runCurrent()
        val queued = launch { hub.sendTo(a, kib(2)) }
        val waitsForRoom = launch { hub.sendTo(a, kib(3)) }
        val behind = async { hub.broadcast(kib(4)) }
        runCurrent()
        val before = behind.isActive
        queued.cancel()
        waitsForRoom.cancel()
        runCurrent()
        val after = behind.isCompleted
        far.goOn()
        runCurrent()
        assertAll(
            { assertTrue(before && after, "the room that they leave goes to the next: $before, $after") },
            { assertEquals(listOf(1, 4), far.heard) },
        )
    }

    /** Its first piece is out, and its link breaks. Another could take it, but nobody waits for it any more. */
    @Test
    fun aCancelledSendToIsNotSentAgainOnANewLink(): TestResult = test {
        val hub = testMesh("hub")
        val old = join(hub, a, nonce = 0xFF)
        old.stopAfter(1)
        val sending = launch { hub.sendTo(a, threePieces(1)) }
        runCurrent()
        sending.cancel()
        val new = join(hub, a, nonce = 0)
        old.fail()
        hub.broadcast(byteArrayOf(2))
        runCurrent()
        assertEquals(listOf(2), new.heard)
    }

    /** The peer that had room keeps it. The other one never gets it, and neither leaves. */
    @Test
    fun aCancelledBroadcastIsTakenBackOnlyWhereItWaitsForRoom(): TestResult = test {
        val hub = testMesh("hub", maxQueuedBytes = ONE_KIB + ONE_KIB / 2)
        val stopped = join(hub, a)
        val reader = join(hub, b)
        stopped.stop()
        hub.broadcast(kib(1))
        runCurrent()
        var ended: Throwable? = null
        val sending = launch {
            try {
                hub.broadcast(kib(2))
            } catch (failure: Throwable) {
                ended = failure
                throw failure
            }
        }
        runCurrent()
        sending.cancel()
        runCurrent()
        val told = ended
        stopped.goOn()
        runCurrent()
        assertAll(
            { assertIs<CancellationException>(told) },
            { assertEquals(listOf(1), stopped.heard) },
            { assertEquals(listOf(1, 2), reader.heard) },
            { assertEquals(setOf(hub.selfId, a, b), hub.peers.value) },
        )
    }

    // ── flush and close ──

    @Test
    fun aFlushWaitsForTheQueuesAndACloseThenLosesNothing(): TestResult = test {
        val hub = testMesh("hub")
        val slow = join(hub, a)
        val quick = join(hub, b)
        slow.stop()
        for (n in 1..3) hub.broadcast(byteArrayOf(n.toByte()))
        val flushing = async { hub.flush(Duration.INFINITE) }
        runCurrent()
        val early = flushing.isCompleted
        slow.goOn()
        val outcome = flushing.await()
        hub.close()
        runCurrent()
        assertAll(
            { assertFalse(early, "one peer has still to take them") },
            { assertEquals(FlushOutcome.Drained, outcome) },
            { assertEquals(listOf(1, 2, 3), slow.heard) },
            { assertEquals(listOf(1, 2, 3), quick.heard) },
        )
    }

    /** [Seam.close][us.tractat.kuilt.core.Seam.close] waits for nobody. */
    @Test
    fun aCloseThrowsTheQueuesAwayAndTellsWhoeverWaits(): TestResult = test {
        val hub = testMesh("hub", maxQueuedBytes = ONE_KIB)
        val far = join(hub, a)
        far.stop()
        hub.broadcast(kib(1))
        runCurrent()
        val broadcast = async { hub.broadcast(kib(2)) }
        val sending = async { runCatchingCancellable { hub.sendTo(a, kib(3)) }.exceptionOrNull() }
        val flushing = async { hub.flush(Duration.INFINITE) }
        runCurrent()
        val from = currentTime
        hub.close()
        runCurrent()
        val told = sending.await()
        val flushed = flushing.await()
        assertAll(
            { assertEquals(from, currentTime) },
            { assertTrue(broadcast.isCompleted) },
            { assertFalse(assertIs<IllegalStateException>(told) is PeerNotConnected, "it is about the seam") },
            { assertIs<FlushOutcome.Failed>(flushed) },
            { assertEquals(emptyList(), far.heard) },
        )
    }

    /** It keeps nobody from closing, and says what is so. */
    @Test
    fun aFlushPastAPeerThatHasStoppedEndsWithItsTime(): TestResult = test {
        val hub = testMesh("hub")
        val far = join(hub, a)
        far.stop()
        hub.broadcast(byteArrayOf(1))
        assertEquals(FlushOutcome.TimedOut, hub.flush(1.seconds))
        advanceTimeBy(DEFAULT_MESH_STALL_BOUND)
        runCurrent()
        // With nobody there, it cannot say what a close would do.
        assertEquals(FlushOutcome.Unsupported, hub.flush(1.seconds))
    }

    /** What went with the peer is not what a close could lose. */
    @Test
    fun aPeerThatGoesEndsNoFlushOfTheOthers(): TestResult = test {
        val hub = testMesh("hub")
        val dying = join(hub, a)
        val reader = join(hub, b)
        dying.stop()
        for (n in 1..3) hub.broadcast(byteArrayOf(n.toByte()))
        val flushing = async { hub.flush(Duration.INFINITE) }
        runCurrent()
        dying.fail()
        val outcome = flushing.await()
        assertAll({ assertEquals(FlushOutcome.Drained, outcome) }, { assertEquals(listOf(1, 2, 3), reader.heard) })
    }

    @Test
    fun aQueueOfNothingIsRefused(): TestResult = test {
        assertFailsWith<IllegalArgumentException> { testMesh("hub", maxQueuedBytes = 0) }
    }

    // ── the rig ──

    /** Our end of a link, which takes frames or does not, and the far end, which reads and reports all that came. */
    private class FarEnd(private val ours: Connection, carries: Int?) : Connection by ours {
        override val traits: LinkTraits = if (carries == null) ours.traits else testLinkTraits(sends = FrameLimit.AtMost(carries))

        /** The first byte of each payload. */
        val heard = mutableListOf<Int>()
        var saidGoodbye = false

        private var gate = CompletableDeferred(Unit)
        private var free = 0
        private var dead = false

        /** From here on the transport takes no frame, and says nothing. */
        fun stop() = stopAfter(0)

        /** As [stop], but it takes [count] more. */
        fun stopAfter(count: Int) {
            free = count
            gate = CompletableDeferred()
        }

        fun goOn() {
            gate.complete(Unit)
        }

        /** The transport gives up on the frame that it has in hand, and on all that follow. */
        fun fail() {
            dead = true
            gate.complete(Unit)
        }

        override suspend fun send(frame: ByteArray) {
            if (free > 0) free-- else gate.await()
            check(!dead) { "the link is dead" }
            ours.send(frame)
        }
    }

    /** Links [peer] to [hub]. Of two links the one with the lower [nonce] wins. */
    private suspend fun TestScope.join(hub: Mesh, peer: PeerId, nonce: Int = 0, carries: Int? = null): FarEnd {
        val (mine, theirs) = connectionPair()
        val far = FarEnd(mine, carries)
        val link = async {
            val settings = LinkSettings(offers = setOf(Paced, Replaceable), needs = setOf(Paced, Replaceable))
            val always = Always(ByteArray(ReplaceableSettings.NONCE_BYTES) { nonce.toByte() })
            FormedLink.greet(theirs, LinkMemory(peer), settings, LinkAdmission.AcceptAll, StandardTestDispatcher(testScheduler), always).connection
        }
        hub.addLink(far)
        backgroundScope.launch {
            val read = runCatchingCancellable {
                link.await().incoming.collect { frame ->
                    when (MeshWire.decode(frame)) {
                        MeshWireFrame.Data -> far.heard += frame[MeshWire.TYPE_BYTES].toInt()
                        MeshWireFrame.Goodbye -> far.saidGoodbye = true
                    }
                }
            }
            // A link that the test broke ends with a failure.
            read.exceptionOrNull()?.let { assertNull(it as? AssertionError) }
        }
        runCurrent()
        return far
    }

    /** Takes [ONE_KIB] of a queue. */
    private fun kib(first: Int) = ByteArray(ONE_KIB - MeshWire.TYPE_BYTES) { first.toByte() }

    private fun threePieces(first: Int) = ByteArray(2 * MAX_PIECE_BYTES + 1) { first.toByte() }

    private fun test(body: suspend TestScope.() -> Unit): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP, testBody = body)

    private companion object {
        const val ONE_KIB = 1_024
    }
}
