@file:OptIn(ExperimentalCoroutinesApi::class, CoreInternalApi::class)

package us.tractat.kuilt.core.fabric

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.CoreInternalApi
import us.tractat.kuilt.core.FlushOutcome
import us.tractat.kuilt.core.PayloadTooLarge
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.PeerNotConnected
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.SeamTorn
import us.tractat.kuilt.core.flushFromThisDevice
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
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
        val hub = testMesh("hub", limits = MeshLimits(maxQueuedBytes = 3 * ONE_KIB))
        val stopped = joinByHand(hub, a)
        val reader = joinByHand(hub, b)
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
        val hub = testMesh("hub", limits = MeshLimits(maxQueuedBytes = ONE_KIB / 2))
        val far = joinByHand(hub, a)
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
        val hub = testMesh("hub", limits = MeshLimits(maxQueuedBytes = 3 * ONE_KIB))
        val far = joinByHand(hub, a)
        far.stop()
        for (n in 1..2) hub.broadcast(kib(n))
        val large = async { hub.broadcast(ByteArray(2 * ONE_KIB - NOT_PAYLOAD) { 3 }) }
        val small = async { hub.broadcast(byteArrayOf(4)) }
        runCurrent()
        val waiting = large.isActive to small.isActive
        far.goOn()
        runCurrent()
        assertAll({ assertEquals(true to true, waiting) }, { assertEquals(listOf(1, 2, 3, 4), far.heard) })
    }

    /** A tiny frame costs far more memory than its bytes. Each counts for 128 more, so 4 MiB of them is about that much memory. */
    @Test
    fun aFloodOfTinyFramesHasALimitToo(): TestResult = test {
        val hub = testMesh("hub", limits = MeshLimits(maxQueuedBytes = ONE_KIB))
        val far = joinByHand(hub, a)
        far.stop()
        var returned = 0
        backgroundScope.launch { while (returned < 100) { hub.broadcast(ByteArray(3)); returned++ } }
        runCurrent()
        assertEquals(ONE_KIB / (3 + NOT_PAYLOAD), returned)
    }

    // ── another link replaces the peer's ──

    /** The first link takes no more, but it is there. So the frame in hand stays, and nothing may pass it. */
    @Test
    fun theFrameInHandIsFinishedOnTheOldLinkAndTheRestFollowsOnTheNew(): TestResult = test {
        val hub = testMesh("hub")
        val old = joinByHand(hub, a, nonce = 0xFF)
        old.stop()
        for (n in 1..3) hub.broadcast(byteArrayOf(n.toByte()))
        runCurrent()
        val new = joinByHand(hub, a, nonce = 0)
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
        val old = joinByHand(hub, a, nonce = 0xFF)
        old.stopAfter(1)
        val sending = async { hub.sendTo(a, threePieces(1)) }
        runCurrent()
        hub.broadcast(byteArrayOf(2))
        val new = joinByHand(hub, a, nonce = 0)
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
        val old = joinByHand(hub, a, nonce = 0xFF)
        old.stop()
        val sending = async { runCatchingCancellable { hub.sendTo(a, byteArrayOf(1)) }.exceptionOrNull() }
        runCurrent()
        hub.broadcast(byteArrayOf(2))
        val new = joinByHand(hub, a, nonce = 0)
        old.fail()
        val told = sending.await()
        runCurrent()
        assertAll(
            { assertIs<PeerNotConnected>(told) },
            { assertEquals(listOf(2), new.heard) },
            { assertEquals(setOf(hub.selfId, a), hub.peers.value, "she is still there") },
        )
    }

    /** The far end takes in less on the new link than on the one that was live when the frame was queued. That is no fault of the peer. */
    @Test
    fun aFrameTooLargeForTheNewLinkCostsNobodyAPlace(): TestResult = test {
        val hub = testMesh("hub")
        val old = joinByHand(hub, a, nonce = 0xFF)
        old.stop()
        hub.broadcast(byteArrayOf(1))
        runCurrent()
        hub.broadcast(kib(2))
        val sending = async { runCatchingCancellable { hub.sendTo(a, kib(3)) }.exceptionOrNull() }
        runCurrent()
        val new = joinByHand(hub, a, nonce = 0, carries = 200)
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

    // ── a transport that paces by itself, and takes one frame at a time ──

    @Test
    fun aGoodbyeWaitsForTheFrameThatSuchALinkHasInHand(): TestResult = test {
        val hub = testMesh("hub")
        val old = joinByHand(hub, a, nonce = 0xFF, pacesItself = true)
        old.stop()
        for (n in 1..2) hub.broadcast(byteArrayOf(n.toByte()))
        runCurrent()
        val new = joinByHand(hub, a, nonce = 0, pacesItself = true)
        val underWay = old.atOnce
        old.goOn()
        runCurrent()
        assertAll(
            { assertEquals(1, underWay, "the goodbye is not given to the transport beside the frame") },
            { assertEquals(listOf(1) to listOf(2), old.heard to new.heard) },
            { assertTrue(old.saidGoodbye) },
        )
    }

    /** It does not say how far it got, so the frame may have arrived. */
    @Test
    fun aFrameThatSuchALinkFailedIsNotSentAgain(): TestResult = test {
        val hub = testMesh("hub")
        val old = joinByHand(hub, a, nonce = 0xFF, pacesItself = true)
        old.stop()
        val sending = async { runCatchingCancellable { hub.sendTo(a, threePieces(1)) }.exceptionOrNull() }
        runCurrent()
        hub.broadcast(byteArrayOf(2))
        val new = joinByHand(hub, a, nonce = 0, pacesItself = true)
        old.fail()
        val told = sending.await()
        runCurrent()
        assertAll({ assertIs<PeerNotConnected>(told) }, { assertEquals(listOf(2), new.heard) })
    }

    // ── the peer goes ──

    @Test
    fun aPeerThatComesBackGetsNoneOfWhatWasQueuedForIt(): TestResult = test {
        val hub = testMesh("hub")
        val first = joinByHand(hub, a)
        first.stop()
        for (n in 1..3) hub.broadcast(byteArrayOf(n.toByte()))
        runCurrent()
        first.fail()
        runCurrent()
        val gone = hub.peers.value
        val again = joinByHand(hub, a)
        hub.broadcast(byteArrayOf(4))
        runCurrent()
        assertAll({ assertEquals(setOf(hub.selfId), gone) }, { assertEquals(listOf(4), again.heard) })
    }

    // ── cancelling ──

    @Test
    fun aCancelledSendToTakesItsFrameOutOfTheQueue(): TestResult = test {
        val hub = testMesh("hub", limits = MeshLimits(maxQueuedBytes = 2 * ONE_KIB))
        val far = joinByHand(hub, a)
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

    /** The writer has given it to the link, and the link has no room for it yet. */
    @Test
    fun aCancelledSendToIsTakenBackFromALinkThatHasNoRoom(): TestResult = test {
        val hub = testMesh("hub")
        val far = joinByHand(hub, a)
        far.reportsStop()
        hub.broadcast(ByteArray(4 * MAX_PIECE_BYTES - MeshWire.TYPE_BYTES) { 1 })
        val sending = launch { hub.sendTo(a, byteArrayOf(2)) }
        runCurrent()
        val early = far.heard.toList()
        sending.cancel()
        runCurrent()
        far.reportsGoOn()
        hub.broadcast(byteArrayOf(3))
        runCurrent()
        assertAll({ assertEquals(listOf(1), early, "rig: the window is full") }, { assertEquals(listOf(1, 3), far.heard) })
    }

    /** Its first piece is out, and its link breaks. Another could take it, but nobody waits for it any more. */
    @Test
    fun aCancelledSendToIsNotSentAgainOnANewLink(): TestResult = test {
        val hub = testMesh("hub")
        val old = joinByHand(hub, a, nonce = 0xFF)
        old.stopAfter(1)
        val sending = launch { hub.sendTo(a, threePieces(1)) }
        runCurrent()
        sending.cancel()
        val new = joinByHand(hub, a, nonce = 0)
        old.fail()
        hub.broadcast(byteArrayOf(2))
        runCurrent()
        assertEquals(listOf(2), new.heard)
    }

    /** The peer that had room keeps it. The other one never gets it, and neither leaves. */
    @Test
    fun aCancelledBroadcastIsTakenBackOnlyWhereItWaitsForRoom(): TestResult = test {
        val hub = testMesh("hub", limits = MeshLimits(maxQueuedBytes = ONE_KIB + ONE_KIB / 2))
        val stopped = joinByHand(hub, a)
        val reader = joinByHand(hub, b)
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
        val slow = joinByHand(hub, a)
        val quick = joinByHand(hub, b)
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
        val hub = testMesh("hub", limits = MeshLimits(maxQueuedBytes = ONE_KIB))
        val far = joinByHand(hub, a)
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
        val far = joinByHand(hub, a)
        far.stop()
        hub.broadcast(byteArrayOf(1))
        assertEquals(FlushOutcome.TimedOut, hub.flush(1.seconds))
        advanceTimeBy(DEFAULT_MESH_STALL_BOUND)
        runCurrent()
        assertEquals(FlushOutcome.Drained, hub.flush(1.seconds), "nobody is there, so a close can lose nothing")
    }

    /** The last peer of a hub leaves it there. A peer mesh ends with it, and says so. */
    @Test
    fun aFlushWhoseLastPeerLeavesSaysWhetherTheSeamIsStillThere(): TestResult = test {
        for (ends in listOf(false, true)) {
            val mesh = testMesh("mesh", endsWithItsLastPeer = ends)
            val far = joinByHand(mesh, a)
            far.stop()
            for (n in 1..3) mesh.broadcast(byteArrayOf(n.toByte()))
            val flushing = async { mesh.flush(Duration.INFINITE) }
            runCurrent()
            far.fail()
            val outcomes = listOf(flushing.await(), mesh.flush(Duration.INFINITE))
            if (ends) {
                for (outcome in outcomes) assertIs<SeamTorn>(assertIs<FlushOutcome.Failed>(outcome).cause)
            } else {
                assertEquals(listOf<FlushOutcome>(FlushOutcome.Drained, FlushOutcome.Drained), outcomes)
            }
        }
    }

    /** A close would close the replaced link too, so what its transport still holds counts. */
    @Test
    fun aFlushAsksALinkThatIsBeingReplaced(): TestResult = test {
        val hub = testMesh("hub")
        val old = joinByHand(hub, a, nonce = 0xFF)
        old.flush = CompletableDeferred()
        hub.broadcast(byteArrayOf(1))
        runCurrent()
        // Its goodbye does not get out, so the link stays.
        old.stop()
        joinByHand(hub, a, nonce = 0)
        val flushing = async { hub.flush(Duration.INFINITE) }
        runCurrent()
        val early = flushing.isCompleted
        old.flush.complete(FlushOutcome.Unsupported)
        val outcome = flushing.await()
        assertAll({ assertFalse(early) }, { assertEquals(FlushOutcome.Unsupported, outcome) })
    }

    /** Its transport cannot tell, so the far end's reports do, on the link that the frame went on. */
    @Test
    fun aFlushWaitsForTheReportsOfALinkThatIsBeingReplaced(): TestResult = test {
        val hub = testMesh("hub")
        val old = joinByHand(hub, a, nonce = 0xFF, tells = false)
        old.reportsStop()
        hub.broadcast(byteArrayOf(1))
        runCurrent()
        joinByHand(hub, a, nonce = 0, tells = false)
        val flushing = async { hub.flush(Duration.INFINITE) }
        advanceTimeBy(1.seconds)
        val early = flushing.isCompleted
        old.reportsGoOn()
        val outcome = flushing.await()
        assertAll(
            { assertFalse(early) },
            { assertEquals(FlushOutcome.Drained, outcome) },
            { assertEquals<Claim>(Claim.Yes, hub.capability.value.confirmsFlush) },
        )
    }

    /** The old link gives up on the frame in its hand, so that goes again on the new one, and it is the new one's report that counts. */
    @Test
    fun aFlushWaitsForAFrameThatGoesAgainOnANewLink(): TestResult = test {
        val hub = testMesh("hub")
        val old = joinByHand(hub, a, nonce = 0xFF, tells = false)
        old.stop()
        hub.broadcast(byteArrayOf(1))
        hub.broadcast(byteArrayOf(2))
        runCurrent()
        val new = joinByHand(hub, a, nonce = 0, tells = false)
        new.reportsStop()
        val flushing = async { hub.flush(Duration.INFINITE) }
        runCurrent()
        old.fail()
        advanceTimeBy(1.seconds)
        val early = flushing.isCompleted
        val heard = new.heard.toList()
        new.reportsGoOn()
        val outcome = flushing.await()
        assertAll(
            { assertTrue(heard.isNotEmpty(), "rig: a frame went on the new link: ${old.heard}, $heard") },
            { assertFalse(early) },
            { assertEquals(FlushOutcome.Drained, outcome) },
        )
    }

    /** One app has stopped reading. A flush waits for it, and one that asks only about this device doesn't. */
    @Test
    fun anAppThatHasStoppedHoldsUpAFlushAndNotOneFromThisDevice(): TestResult = test {
        val hub = testMesh("hub")
        val slow = joinByHand(hub, a, tells = false)
        val well = joinByHand(hub, b, tells = false)
        slow.reportsStop()
        hub.broadcast(byteArrayOf(1))
        val asked = currentTime
        val fromHere = hub.flushFromThisDevice(Duration.INFINITE)
        val answeredAt = currentTime
        val whole = hub.flush(2.seconds)
        assertAll(
            { assertEquals(FlushOutcome.Unsupported, fromHere) },
            { assertEquals(asked, answeredAt) },
            { assertEquals(FlushOutcome.TimedOut, whole) },
            { assertEquals(listOf(1), well.heard) },
        )
    }

    /** It took its frames with it, and the roster may be the later one to know. */
    @Test
    fun aPeerThatLeavesWithFramesUnreportedDoesNotCount(): TestResult = test {
        val hub = testMesh("hub")
        val far = joinByHand(hub, a, tells = false)
        far.reportsStop()
        hub.broadcast(byteArrayOf(1))
        val flushing = async { hub.flush(Duration.INFINITE) }
        runCurrent()
        far.breakWith(IllegalStateException("gone"))
        assertEquals(FlushOutcome.Drained, flushing.await())
    }

    /**
     * A guest's only link breaks. The flush is unconfined, so it hears of that inside the link, before the mesh does. On real threads that is
     * the usual order: `Drained` came out there, from a seam that was `Torn` a moment later.
     */
    @Test
    fun aFlushThatHearsFirstThatTheLastLinkIsGoneDoesNotSayThatAllIsWell(): TestResult = test {
        val guest = testMesh("guest", endsWithItsLastPeer = true)
        val far = joinByHand(guest, a, tells = false)
        far.reportsStop()
        guest.broadcast(byteArrayOf(1))
        var peersAsItAnswered: Set<PeerId>? = null
        val flushing = async(UnconfinedTestDispatcher(testScheduler)) { guest.flush(Duration.INFINITE).also { peersAsItAnswered = guest.peers.value } }
        runCurrent()
        val waits = flushing.isActive
        far.breakWith(IllegalStateException("gone"))
        val outcome = flushing.await()
        runCurrent()
        assertAll(
            { assertTrue(waits, "rig: it waits for the report") },
            { assertIs<FlushOutcome.Failed>(outcome) },
            { assertEquals(setOf(guest.selfId), peersAsItAnswered) },
            { assertIs<SeamState.Torn>(guest.state.value) },
        )
    }

    /** The far end has all that the app sent. The goodbye that the mesh says on the old link is of no concern to the app. */
    @Test
    fun aFlushDoesNotWaitForTheGoodbyeOnADeadLinkThatWasReplaced(): TestResult = test {
        val hub = testMesh("hub")
        val old = joinByHand(hub, a, nonce = 0xFF, tells = false)
        hub.broadcast(byteArrayOf(1))
        assertEquals(FlushOutcome.Drained, hub.flush(5.seconds), "rig: it was reported")
        old.reportsStop()
        joinByHand(hub, a, nonce = 0, tells = false)
        runCurrent()
        val isDraining = hub.links().size == 2
        val began = currentTime
        val outcome = hub.flush(1.minutes)
        assertAll(
            { assertTrue(isDraining, "rig: the old link is still there") },
            { assertEquals(FlushOutcome.Drained, outcome) },
            { assertEquals(began, currentTime) },
        )
    }

    /** The link goes while its transport is being asked. Whatever that says is about a peer that has left. */
    @Test
    fun whatTheTransportOfAPeerThatHasLeftSaysDoesNotCount(): TestResult = test {
        for (says in listOf(FlushOutcome.Failed(IllegalStateException("the link is dead")), FlushOutcome.Unsupported)) {
            val hub = testMesh("hub")
            val far = joinByHand(hub, a)
            joinByHand(hub, b)
            far.flush = CompletableDeferred()
            val flushing = async { hub.flush(Duration.INFINITE) }
            runCurrent()
            far.fail()
            hub.broadcast(byteArrayOf(1))
            runCurrent()
            val left = hub.peers.value
            far.flush.complete(says)
            val outcome = flushing.await()
            assertAll({ assertEquals(setOf(hub.selfId, b), left) }, { assertEquals(FlushOutcome.Drained, outcome, "$says") })
        }
    }

    /** It is woken inside the close, before that goes on. By then the seam has to say why. */
    @Test
    fun aSendToThatACloseWakesIsToldThatTheSeamIsClosed(): TestResult = test {
        val hub = testMesh("hub")
        joinByHand(hub, a).stop()
        var told: Throwable? = null
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            told = runCatchingCancellable { hub.sendTo(a, byteArrayOf(1)) }.exceptionOrNull()
        }
        runCurrent()
        hub.close()
        assertIs<SeamTorn>(told)
    }

    /** What went with the peer is not what a close could lose. */
    @Test
    fun aPeerThatGoesEndsNoFlushOfTheOthers(): TestResult = test {
        val hub = testMesh("hub")
        val dying = joinByHand(hub, a)
        val reader = joinByHand(hub, b)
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
        assertFailsWith<IllegalArgumentException> { testMesh("hub", limits = MeshLimits(maxQueuedBytes = 0)) }
    }

    /**
     * Two flushes at the same place in the queue share a barrier. The first gives up, the frame in hand goes back into the queue, and a
     * sender finds room behind the barrier. The second still waits for what was accepted before it, and for no more.
     */
    @Test
    fun aFlushThatSharesItsPlaceWithOneThatGaveUpStillWaitsForWhatWasAccepted(): TestResult = test {
        val hub = testMesh("hub", limits = MeshLimits(maxQueuedBytes = 2 * MAX_PIECE_BYTES + 3 * ONE_KIB))
        val old = joinByHand(hub, a, nonce = 0xFF)
        old.stopAfter(1)
        val sending = async { hub.sendTo(a, threePieces(1)) }
        runCurrent()
        hub.broadcast(kib(2))
        val gaveUp = hub.flush(1.seconds)
        val flushing = async { hub.flush(Duration.INFINITE) }
        val late = async { hub.broadcast(threePieces(3)) }
        runCurrent()
        val waits = flushing.isActive to late.isActive
        val new = joinByHand(hub, a, nonce = 0)
        new.stopAfter(3)
        old.fail()
        runCurrent()
        val oneToGo = flushing.isActive
        val heardByThen = new.heard.toList()
        new.goOn()
        runCurrent()
        assertAll(
            { assertEquals(FlushOutcome.TimedOut, gaveUp) },
            { assertEquals(true to true, waits, "rig: the flush waits, and the last sender has no room") },
            { assertTrue(oneToGo, "the second frame has not gone: $heardByThen") },
            { assertTrue(flushing.isCompleted, "it does not wait for ever") },
            { assertEquals(listOf(1, 2, 3), new.heard) },
        )
        assertEquals(FlushOutcome.Drained, flushing.await())
        sending.await()
        late.await()
    }

    // ── the rig ──

    /** Takes [ONE_KIB] of a queue. */
    private fun kib(first: Int) = ByteArray(ONE_KIB - NOT_PAYLOAD) { first.toByte() }

    private fun threePieces(first: Int) = ByteArray(2 * MAX_PIECE_BYTES + 1) { first.toByte() }

    private fun test(body: suspend TestScope.() -> Unit): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP, testBody = body)

    private companion object {
        const val ONE_KIB = 1_024

        /** What a frame takes of a queue beyond its payload. */
        const val NOT_PAYLOAD = MeshWire.TYPE_BYTES + QUEUED_FRAME_OVERHEAD_BYTES
    }
}
