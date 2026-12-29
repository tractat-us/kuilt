@file:OptIn(ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.core.fabric

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.Overflow
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.HoldableConnection
import us.tractat.kuilt.test.fabric.connectionPair
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** What a mesh tells its app, which has the only log (#4572). The far ends are played by hand. */
class MeshEventTest {
    private val a = PeerId("a")
    private val b = PeerId("b")
    private val events = mutableListOf<MeshEvent>()

    // ── a peer that goes ──

    @Test
    fun aStallIsToldWithTheTimeThatThePeerIsKeptOut(): TestResult = test {
        val hub = hub()
        repeat(2) {
            joinByHand(hub, a).stop()
            hub.broadcast(ByteArray(7))
            advanceTimeBy(DEFAULT_MESH_STALL_BOUND)
            runCurrent()
        }
        val lost = MeshEvent.FramesLost(a, frames = 1, bytes = 7)
        assertEquals(listOf(MeshEvent.Stalled(a, Duration.ZERO), lost, MeshEvent.Stalled(a, 10.seconds), lost), events)
    }

    /** Nothing was on its way. The transport's own reason is what a log line needs. */
    @Test
    fun aLinkThatBreaksIsToldWithItsReason(): TestResult = test {
        val hub = hub()
        val why = IllegalStateException("the radio is off")
        joinByHand(hub, a).breakWith(why)
        runCurrent()
        assertAll(
            { assertEquals(setOf(hub.selfId), hub.peers.value) },
            { assertEquals(listOf(a to why.message), events.map { assertIs<MeshEvent.LinkLost>(it).let { lost -> lost.peer to lost.why.message } }) },
        )
    }

    /** The app has no room for what came before the break, so the link's reader is not there yet (#4913). */
    @Test
    fun aLinkThatBreaksWhileItsFramesWaitIsToldWithItsReason(): TestResult = test {
        val hub = testMesh("hub", policy = DeliveryPolicy(capacity = 1), onEvent = { events += it })
        val why = IllegalStateException("the radio is off")
        val (mine, theirs) = connectionPair()
        val link = HandPlayedLink(mine, carries = null, pacesItself = false)
        backgroundScope.launch { hub.addLink(link) }
        val far = testMesh("a", connections = listOf(theirs))
        repeat(3) { far.broadcast(ByteArray(1)) }
        runCurrent()
        val before = hub.peers.value
        link.breakWith(why)
        runCurrent()
        assertAll(
            { assertEquals(setOf(hub.selfId, a), before, "rig: it was there") },
            { assertEquals(setOf(hub.selfId), hub.peers.value) },
            { assertEquals(listOf(a to why.message), events.map { assertIs<MeshEvent.LinkLost>(it).let { lost -> lost.peer to lost.why.message } }) },
        )
    }

    /** Its last frames wait here, and that it left in good order is no loss (#4913). */
    @Test
    fun aPeerThatLeavesInGoodOrderWhileItsFramesWaitIsNoLostLink(): TestResult = test {
        val hub = testMesh("hub", policy = DeliveryPolicy(capacity = 1), onEvent = { events += it })
        val (mine, theirs) = connectionPair()
        backgroundScope.launch { hub.addLink(mine) }
        val far = testMesh("a", connections = listOf(theirs))
        repeat(3) { far.broadcast(ByteArray(1)) }
        runCurrent()
        val before = hub.peers.value
        far.close()
        runCurrent()
        assertAll(
            { assertEquals(setOf(hub.selfId, a), before, "rig: it was there") },
            { assertEquals(setOf(hub.selfId), hub.peers.value) },
            { assertEquals(emptyList(), events) },
        )
    }

    @Test
    fun aLinkThatRefusesAFrameIsLostWithIt(): TestResult = test {
        val hub = hub()
        val far = joinByHand(hub, a)
        far.stop()
        hub.broadcast(ByteArray(7))
        far.fail()
        runCurrent()
        assertAll(
            { assertTrue("the link is dead" in assertIs<MeshEvent.LinkLost>(events.first()).why.message.orEmpty(), "$events") },
            { assertEquals(listOf<MeshEvent>(MeshEvent.FramesLost(a, frames = 1, bytes = 7)), events.drop(1)) },
        )
    }

    /** The app's own policy let its queue run over, and that costs the peer its place. */
    @Test
    fun aPeerThatTheAppsOwnPolicyDropsIsToldToo(): TestResult = test {
        val hub = testMesh("hub", policy = DeliveryPolicy(capacity = 1, overflow = Overflow.FAIL), onEvent = { events += it })
        val (mine, theirs) = connectionPair()
        backgroundScope.launch { hub.addLink(mine) }
        val far = testMesh("a", connections = listOf(theirs))
        repeat(3) { far.broadcast(ByteArray(1)) }
        runCurrent()
        assertAll(
            { assertEquals(setOf(hub.selfId), hub.peers.value, "rig: it was dropped") },
            { assertEquals(listOf(a), events.map { assertIs<MeshEvent.LinkLost>(it).peer }) },
        )
    }

    @Test
    fun aPeerThatLeavesInGoodOrderIsNoEvent(): TestResult = test {
        val hub = hub()
        val (mine, theirs) = connectionPair()
        backgroundScope.launch { hub.addLink(mine) }
        val far = testMesh("a", connections = listOf(theirs))
        runCurrent()
        val before = hub.peers.value
        far.close()
        runCurrent()
        hub.broadcast(ByteArray(1))
        runCurrent()
        assertAll(
            { assertEquals(setOf(hub.selfId, a), before, "rig: it was there") },
            { assertEquals(setOf(hub.selfId), hub.peers.value) },
            { assertEquals(emptyList(), events) },
        )
    }

    /** It has gone, and this end has still to see that as a frame for it finds nobody. That frame is what is told. */
    @Test
    fun aSendToAPeerThatHasLeftInGoodOrderDoesNotMakeItALostLink(): TestResult = test {
        val hub = testMesh("hub", policy = DeliveryPolicy(capacity = 1), onEvent = { events += it })
        val (mine, theirs) = connectionPair()
        backgroundScope.launch { hub.addLink(mine) }
        val far = testMesh("a", connections = listOf(theirs))
        repeat(3) { far.broadcast(ByteArray(1)) }
        far.flush(1.seconds)
        far.close()
        // Before the hub has seen that.
        val before = hub.peers.value
        hub.broadcast(ByteArray(7))
        runCurrent()
        assertAll(
            { assertEquals(setOf(hub.selfId, a), before, "rig: it is still listed") },
            { assertEquals(setOf(hub.selfId), hub.peers.value) },
            { assertEquals(listOf<MeshEvent>(MeshEvent.FramesLost(a, frames = 1, bytes = 7)), events) },
        )
    }

    /** The same for a frame that had waited until an older link was through. */
    @Test
    fun aPeerDroppedForAFrameThatWasHeldIsToldToo(): TestResult = test {
        val hub = testMesh("hub", policy = DeliveryPolicy(capacity = 1, overflow = Overflow.FAIL), onEvent = { events += it })
        val far = testMesh("a")
        val (mine, theirs) = connectionPair()
        val old = HoldableConnection(theirs)
        backgroundScope.launch { hub.addLink(mine) }
        far.addLink(old)
        runCurrent()
        // The far end's goodbye does not get out, so the hub goes on reading the old link first.
        old.hold()
        val (next, theirNext) = connectionPair()
        backgroundScope.launch { hub.addLink(next) }
        far.addLink(theirNext, redialOf = hub.selfId)
        repeat(3) { far.broadcast(ByteArray(1)) }
        runCurrent()
        val before = events.toList()
        old.releaseAll()
        runCurrent()
        assertAll(
            { assertEquals(emptyList(), before, "rig: the frames are held") },
            { assertEquals(listOf(a), events.filterIsInstance<MeshEvent.LinkLost>().map { it.peer }, "$events") },
        )
    }

    // ── what was not sent ──

    /** A full queue of small frames would be thousands of calls. */
    @Test
    fun allThatAPeerLostAtOneTimeIsOneEvent(): TestResult = test {
        val hub = hub(MeshLimits(maxQueuedBytes = 1_000))
        val far = joinByHand(hub, a)
        far.stop()
        // The last of them wait for room.
        for (size in 1..10) backgroundScope.launch { hub.broadcast(ByteArray(size)) }
        runCurrent()
        far.fail()
        runCurrent()
        assertEquals(listOf(MeshEvent.FramesLost(a, frames = 10, bytes = 55)), events.filterIsInstance<MeshEvent.FramesLost>())
    }

    /** Its sender knows, and wanted it so. The first one is with the link already, and the second still in the queue. */
    @Test
    fun aFrameWhoseSenderHasGivenUpIsNotCounted(): TestResult = test {
        val hub = hub()
        val far = joinByHand(hub, a)
        far.stop()
        val given = List(2) { backgroundScope.launch { hub.sendTo(a, ByteArray(100)) }.also { runCurrent() } }
        hub.broadcast(ByteArray(7))
        given.forEach { it.cancel() }
        runCurrent()
        far.fail()
        runCurrent()
        assertEquals(listOf(MeshEvent.FramesLost(a, frames = 1, bytes = 7)), events.filterIsInstance<MeshEvent.FramesLost>())
    }

    /** As above, where the peer is on another link by now and stays. */
    @Test
    fun aFrameWhoseSenderHasGivenUpIsNotCountedWhenItsLinkBreaksEither(): TestResult = test {
        val hub = hub()
        val old = joinByHand(hub, a, nonce = 0xFF)
        old.stop()
        val given = backgroundScope.launch { hub.sendTo(a, ByteArray(100)) }
        runCurrent()
        joinByHand(hub, a, nonce = 0)
        given.cancel()
        runCurrent()
        old.fail()
        runCurrent()
        assertEquals(emptyList(), events.filterIsInstance<MeshEvent.FramesLost>())
    }

    /** The peer is on another link by now and stays. The frame may have been through, so it is not sent again. */
    @Test
    fun aFrameWhoseLinkBrokeUnderItIsToldThoughItsPeerStays(): TestResult = test {
        val hub = hub()
        val old = joinByHand(hub, a, nonce = 0xFF)
        old.stop()
        hub.broadcast(ByteArray(7))
        runCurrent()
        joinByHand(hub, a, nonce = 0)
        old.fail()
        runCurrent()
        assertAll(
            { assertEquals(setOf(hub.selfId, a), hub.peers.value) },
            { assertEquals(listOf<MeshEvent>(MeshEvent.FramesLost(a, frames = 1, bytes = 7)), events.filterNot { it is MeshDisplacement }) },
        )
    }

    /** It fitted the link that was there when it was sent, and not the one that has taken its place. */
    @Test
    fun aFrameThatNoLongerFitsIsTold(): TestResult = test {
        val hub = hub()
        val old = joinByHand(hub, a, nonce = 0xFF, pacesItself = true)
        old.stop()
        repeat(2) { hub.broadcast(ByteArray(100)) }
        runCurrent()
        joinByHand(hub, a, nonce = 0, carries = 50, pacesItself = true)
        old.goOn()
        runCurrent()
        assertEquals(listOf(MeshEvent.FramesLost(a, frames = 1, bytes = 100)), events.filterIsInstance<MeshEvent.FramesLost>())
    }

    @Test
    fun aCloseTellsWhatEachPeerHadNotBeenSent(): TestResult = test {
        val hub = hub()
        joinByHand(hub, a).stop()
        joinByHand(hub, b)
        for (size in 1..3) hub.broadcast(ByteArray(size))
        runCurrent()
        hub.close()
        assertEquals(listOf<MeshEvent>(MeshEvent.FramesLost(a, frames = 3, bytes = 6)), events)
    }

    // ── the callback ──

    /** Whoever logs has a bug. The mesh still has its other links to look after, and to close. */
    @Test
    fun aCallbackThatThrowsCostsNobodyElseAnything(): TestResult = test {
        val hub = testMesh("hub", onEvent = { error("the app's own bug: $it") })
        val far = joinByHand(hub, a)
        val other = joinByHand(hub, b)
        far.stop()
        hub.broadcast(byteArrayOf(1))
        far.fail()
        runCurrent()
        val left = hub.peers.value
        other.stop()
        hub.broadcast(byteArrayOf(2))
        runCurrent()
        val closed = runCatchingCancellable { hub.close() }
        assertAll(
            { assertEquals(setOf(hub.selfId, b), left) },
            { assertTrue(closed.isSuccess, "$closed") },
            { assertTrue(other.isClosed, "the other link is closed all the same") },
        )
    }

    /** A cancellation is only what the app threw. It must not end the mesh's own work. */
    @Test
    fun aCallbackThatThrowsACancellationCostsNobodyElseAnything(): TestResult = test {
        val hub = testMesh("hub", onEvent = { throw CancellationException("the app's own scope is over") })
        joinByHand(hub, a).stop()
        val other = joinByHand(hub, b)
        hub.broadcast(byteArrayOf(1))
        advanceTimeBy(DEFAULT_MESH_STALL_BOUND)
        runCurrent()
        hub.broadcast(byteArrayOf(2))
        runCurrent()
        val left = hub.peers.value
        other.stop()
        hub.broadcast(byteArrayOf(3))
        runCurrent()
        hub.close()
        assertAll(
            { assertEquals(setOf(hub.selfId, b), left) },
            { assertEquals(listOf(1, 2), other.heard) },
            { assertTrue(other.isClosed) },
        )
    }

    /** An [Error] is the app's to see, but only once the mesh is through: every link closed, every sender and every peer's event told. */
    @Test
    fun anErrorFromTheCallbackLeavesNothingHalfClosed(): TestResult = test {
        val hub = testMesh("hub", onEvent = { events += it; if (events.size == 1) throw NotImplementedError("log this") })
        val links = listOf(a, b).map { peer -> joinByHand(hub, peer).also { it.stop() } }
        hub.broadcast(byteArrayOf(1))
        runCurrent()
        val sender = backgroundScope.launch { runCatchingCancellable { hub.sendTo(b, byteArrayOf(2)) } }
        runCurrent()
        assertFailsWith<NotImplementedError> { hub.close() }
        runCurrent()
        assertAll(
            { assertEquals(listOf(true, true), links.map { it.isClosed }) },
            { assertEquals(listOf(a, b), events.map { it.peer }) },
            { assertTrue(sender.isCompleted) },
        )
    }

    /** Here no caller is there to get the [Error], so it goes where an app's uncaught ones go. */
    @Test
    fun anErrorFromTheCallbackLeavesNoStalledLinkOpenAndNoSenderWaiting(): TestResult = test {
        val uncaught = mutableListOf<Throwable>()
        val hub = testMesh(
            "hub",
            onEvent = { events += it; if (events.size == 1) throw NotImplementedError("log this") },
            context = CoroutineExceptionHandler { _, error -> uncaught += error },
        )
        val link = joinByHand(hub, a).also { it.stop() }
        val sender = backgroundScope.launch { runCatchingCancellable { hub.sendTo(a, ByteArray(7)) } }
        runCurrent()
        advanceTimeBy(DEFAULT_MESH_STALL_BOUND)
        runCurrent()
        assertAll(
            { assertEquals(listOf(MeshEvent.Stalled(a, Duration.ZERO), MeshEvent.FramesLost(a, frames = 1, bytes = 7)), events) },
            { assertTrue(link.isCut) },
            { assertTrue(sender.isCompleted) },
            { assertEquals(listOf("log this"), uncaught.map { it.message }) },
        )
    }

    /** A stalled link is cut by its own pacing as well. This one has only the mesh to close it. */
    @Test
    fun anErrorFromTheCallbackLeavesNoBrokenLinkOpen(): TestResult = test {
        val hub = testMesh("hub", onEvent = { throw NotImplementedError("log this") }, context = CoroutineExceptionHandler { _, _ -> })
        val link = joinByHand(hub, a, pacesItself = true)
        link.breakWith(IllegalStateException("the radio is off"))
        runCurrent()
        assertTrue(link.isClosed || link.isCut)
    }

    /** It may be slow. Neither a sender nor a link waits for it. */
    @Test
    fun theAppIsToldAfterTheSendersAreAndTheLinksAreClosing(): TestResult = test {
        val order = mutableListOf<String>()
        lateinit var links: List<HandPlayedLink>
        val hub = testMesh("hub", onEvent = { order += "event, links closed: ${links.map { it.isClosed }}" })
        links = listOf(a, b).map { peer -> joinByHand(hub, peer).also { it.stop() } }
        listOf(a, b).forEach { peer ->
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                runCatchingCancellable { hub.sendTo(peer, byteArrayOf(1)) }
                order += "sender"
            }
        }
        runCurrent()
        hub.close()
        assertEquals(List(2) { "sender" } + List(2) { "event, links closed: [true, true]" }, order)
    }

    @Test
    fun aLinkThatIsSlowToCloseHoldsUpNeitherTheOthersNorTheApp(): TestResult = test {
        val hub = hub()
        val slow = CompletableDeferred<Unit>()
        val links = listOf(a, b).map { peer -> joinByHand(hub, peer).also { it.stop(); it.closing = slow } }
        hub.broadcast(byteArrayOf(1))
        runCurrent()
        val close = backgroundScope.launch { hub.close() }
        runCurrent()
        assertAll(
            { assertFalse(close.isCompleted, "rig: a close waits for its links") },
            { assertEquals(listOf(true, true), links.map { it.isClosed }) },
            { assertEquals(listOf(a, b), events.map { it.peer }) },
        )
        slow.complete(Unit)
        runCurrent()
        assertTrue(close.isCompleted)
    }

    // ── what a log line gets ──

    /** A transport may end its stream with a cancellation, as Ktor's do. Nobody here was cancelled, so it is a link that broke. */
    @Test
    fun aStreamThatEndsWithACancellationOfItsOwnIsALostLink(): TestResult = test {
        for (pacesItself in listOf(false, true)) {
            events.clear()
            val hub = hub()
            joinByHand(hub, a, pacesItself = pacesItself).breakWith(CancellationException("connection reset"))
            runCurrent()
            val lost = assertIs<MeshEvent.LinkLost>(events.single(), "pacesItself=$pacesItself")
            assertTrue("connection reset" in "$lost", "$lost")
        }
    }

    /** The far end may have had a hand in the text. */
    @Test
    fun aReasonIsCutAndEscapedInALogLine() {
        val line = MeshEvent.LinkLost(a, IllegalStateException("closed: \nERROR a forged line" + "x".repeat(5_000))).toString()
        assertAll(
            { assertTrue("closed: \\u000aERROR" in line, line) },
            { assertTrue(line.length < 300, "${line.length} characters") },
        )
    }

    private suspend fun TestScope.hub(limits: MeshLimits = MeshLimits()): Mesh = testMesh("hub", limits = limits, onEvent = { events += it })

    private fun test(body: suspend TestScope.() -> Unit): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) { body() }
}
