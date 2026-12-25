@file:OptIn(ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.core.fabric

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.PeerNotConnected
import us.tractat.kuilt.core.Principal
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.core.withPrincipal
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.connectionPair
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.ZERO
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A mesh sends to every link at once, and drops one that does not take a frame in time (#4402).
 *
 * The hub has two links. Link A comes first, so a mesh that sent to one after another would reach A before B.
 */
class MeshSeamStallTest {
    private val me = PeerId("hub")
    private val a = PeerId("a")
    private val b = PeerId("b")

    @Test
    fun aStalledPeerHoldsUpNobodyElseAndLeavesAtTheLimit(): TestResult = test {
        val rig = rig()
        rig.a.onSend = { NEVER.await() }
        val sending = launch { rig.mesh.broadcast(frame(1)) }
        runCurrent()
        val heardAtOnce = rig.b.sent.toList()
        advanceTimeBy(DEFAULT_MESH_STALL_BOUND - 1.milliseconds)
        runCurrent()
        val before = rig.mesh.peers.value
        val waiting = sending.isActive
        advanceTimeBy(1.milliseconds)
        runCurrent()
        assertAll(
            { assertEquals(listOf(1), heardAtOnce, "the other peer hears it with no wait") },
            { assertTrue(waiting, "a broadcast still ends only once every link has taken the frame, or gone") },
            { assertEquals(setOf(me, a, b), before, "nobody is dropped before the limit") },
            { assertEquals(setOf(me, b), rig.mesh.peers.value, "the stalled peer leaves at the limit") },
            { assertTrue(sending.isCompleted, "and the broadcast ends") },
            { assertEquals(1 to 0, rig.a.aborts to rig.a.closes, "aborts to closes of the stalled link") },
        )
    }

    /** One limit in all, not one for each frame that was waiting behind the stalled one. */
    @Test
    fun framesWaitingBehindAStalledOneAreNotTried(): TestResult = test {
        val rig = rig()
        rig.a.onSend = { NEVER.await() }
        val sending = List(5) { launch { rig.mesh.broadcast(frame(it)) } }
        runCurrent()
        advanceTimeBy(DEFAULT_MESH_STALL_BOUND)
        runCurrent()
        assertAll(
            { assertTrue(sending.all { it.isCompleted }, "every broadcast ended at the first limit") },
            { assertEquals(1, rig.a.attempts, "only the first was tried on the stalled link") },
            { assertEquals(listOf(0, 1, 2, 3, 4), rig.b.sent, "the other peer has them all") },
        )
    }

    /** A link that takes each frame just in time is slow and not stalled, however many are waiting. */
    @Test
    fun aSlowPeerIsKeptAndGetsEveryFrameInOrder(): TestResult = test {
        val rig = rig()
        rig.a.onSend = { delay(DEFAULT_MESH_STALL_BOUND - 1.milliseconds) }
        val sending = List(5) { launch { rig.mesh.broadcast(frame(it)) } }
        sending.forEach { it.join() }
        assertAll(
            { assertEquals(listOf(0, 1, 2, 3, 4), rig.a.sent, "in the order of the calls") },
            { assertEquals(1, rig.a.mostAtOnce, "one at a time on a link") },
            { assertEquals(setOf(me, a, b), rig.mesh.peers.value) },
        )
    }

    /** The caller named this peer, so it is told that the peer never got the frame. So is one waiting behind it. */
    @Test
    fun aSendToAStalledPeerThrowsAtTheLimit(): TestResult = test {
        val rig = rig(stallBound = 3.seconds)
        rig.a.onSend = { NEVER.await() }
        val sending = List(2) { async { runCatchingCancellable { rig.mesh.sendTo(a, frame(it)) }.exceptionOrNull() } }
        advanceTimeBy(3.seconds - 1.milliseconds)
        runCurrent()
        val before = sending.any { it.isCompleted }
        advanceTimeBy(1.milliseconds)
        runCurrent()
        assertAll(
            { assertFalse(before, "not before the limit") },
            { assertTrue(sending.all { it.isCompleted }, "one limit for both") },
            { assertEquals(listOf<PeerId?>(a, a), sending.map { (it.getCompleted() as? PeerNotConnected)?.peer }) },
            { assertEquals(setOf(me, b), rig.mesh.peers.value) },
        )
    }

    @Test
    fun aSendToOnALinkThatFailsThrowsAtOnce(): TestResult = test {
        val rig = rig()
        rig.a.onSend = { error("the link is dead") }
        val failure = assertFailsWith<PeerNotConnected> { rig.mesh.sendTo(a, frame(1)) }
        assertAll(
            { assertEquals(a, failure.peer) },
            { assertEquals(setOf(me, b), rig.mesh.peers.value) },
        )
    }

    /** A transport's own timeout is a cancellation by type. The caller was not cancelled, and must not be told so. */
    @Test
    fun aCancellationTheTransportMadeUpIsAFailedSend(): TestResult = test {
        val rig = rig()
        rig.a.onSend = { throw CancellationException("the transport's own") }
        assertFailsWith<PeerNotConnected> { rig.mesh.sendTo(a, frame(1)) }
    }

    /** Losing the last peer ends a peer mesh. The send still says which peer, and not that the seam is closed. */
    @Test
    fun aFailedSendToTheLastPeerOfAPeerMeshNamesThePeer(): TestResult = test {
        val link = link(a, theirNonce = 0)
        val mesh = async { peerMesh(me, listOf(link), StandardTestDispatcher(testScheduler), Random(1)) }.await()
        link.recording = true
        link.onSend = { error("the link is dead") }
        assertFailsWith<PeerNotConnected> { mesh.sendTo(a, frame(1)) }
        assertIs<SeamState.Torn>(mesh.state.value)
    }

    /** Closing the seam is about the seam and not about the peer (#2448). */
    @Test
    fun aSendToCutOffByOurOwnCloseSaysTheSeamIsClosed(): TestResult = test {
        val rig = rig()
        rig.a.onSend = {
            rig.a.untilClosed()
            error("closed under the frame")
        }
        val sending = async { runCatchingCancellable { rig.mesh.sendTo(a, frame(1)) }.exceptionOrNull() }
        runCurrent()
        rig.mesh.close()
        runCurrent()
        val failure = assertIs<IllegalStateException>(sending.await())
        assertFalse(failure is PeerNotConnected, "said the peer was gone: $failure")
    }

    /** Whether the write can be withdrawn, or outlives the caller's cancellation until the limit cuts the link. */
    @Test
    fun aCancelledSendToEndsAsACancellation(): TestResult = test {
        for (stuck in listOf<suspend (Link) -> Unit>({ NEVER.await() }, { withContext(NonCancellable) { it.untilAborted() } })) {
            val rig = rig()
            rig.a.onSend = { stuck(rig.a) }
            var ended: Throwable? = null
            val sending = launch {
                try {
                    rig.mesh.sendTo(a, frame(1))
                } catch (failure: Throwable) {
                    ended = failure
                    throw failure
                }
            }
            runCurrent()
            sending.cancel()
            advanceTimeBy(DEFAULT_MESH_STALL_BOUND)
            runCurrent()
            assertIs<CancellationException>(ended)
        }
    }

    @Test
    fun aLargeFrameHasLonger(): TestResult = test {
        val rig = rig()
        rig.a.onSend = { NEVER.await() }
        launch { rig.mesh.broadcast(ByteArray(1024 * 1024)) }
        advanceTimeBy(39.seconds)
        runCurrent()
        val before = rig.mesh.peers.value
        advanceTimeBy(2.seconds)
        runCurrent()
        assertAll(
            { assertEquals(setOf(me, a, b), before, "1 MiB is allowed 40 s") },
            { assertEquals(setOf(me, b), rig.mesh.peers.value, "and no more") },
        )
    }

    @Test
    fun theLimitForAFrameSize() = assertAll(
        { assertEquals(10.seconds, stallLimit(0, 10.seconds)) },
        { assertEquals(10.seconds, stallLimit(64 * 1024, 10.seconds)) },
        { assertEquals(11.seconds, stallLimit(96 * 1024, 10.seconds)) },
        { assertEquals(3.seconds + 510.seconds, stallLimit(16 * 1024 * 1024, 3.seconds)) },
        { assertEquals(Duration.INFINITE, stallLimit(1024 * 1024, Duration.INFINITE)) },
    )

    /**
     * What cancelling a broadcast does: a link that took the frame keeps it, one that had not is not sent it,
     * and nobody leaves.
     */
    @Test
    fun cancellingABroadcastWithdrawsWhatIsStillWaitingAndDropsNobody(): TestResult = test {
        val rig = rig()
        rig.a.onSend = { NEVER.await() }
        val sending = launch { rig.mesh.broadcast(frame(1)) }
        val behind = launch { rig.mesh.broadcast(frame(2)) }
        runCurrent()
        sending.cancel()
        behind.cancel()
        runCurrent()
        val ended = sending.isCompleted && behind.isCompleted
        advanceTimeBy(DEFAULT_MESH_STALL_BOUND * 2)
        rig.a.onSend = {}
        rig.mesh.broadcast(frame(3))
        assertAll(
            { assertTrue(ended, "a cancelled broadcast ends at once") },
            { assertEquals(listOf(3), rig.a.sent, "the link that was waiting never gets them, and still works") },
            { assertEquals(listOf(1, 2, 3), rig.b.sent, "the other link keeps them") },
            { assertEquals(setOf(me, a, b), rig.mesh.peers.value) },
            { assertEquals(0, rig.a.aborts) },
        )
    }

    /** As over TCP, where only cutting the link ends a write. The limit has to outlive the caller's cancellation. */
    @Test
    fun aCancelledBroadcastWhoseWriteCannotBeWithdrawnEndsAtTheLimit(): TestResult = test {
        val rig = rig()
        rig.a.onSend = { withContext(NonCancellable) { rig.a.untilAborted() } }
        val sending = launch { rig.mesh.broadcast(frame(1)) }
        runCurrent()
        sending.cancel()
        advanceTimeBy(DEFAULT_MESH_STALL_BOUND - 1.milliseconds)
        runCurrent()
        val before = sending.isCompleted
        advanceTimeBy(1.milliseconds)
        runCurrent()
        assertAll(
            { assertFalse(before) },
            { assertTrue(sending.isCompleted) },
            { assertEquals(setOf(me, b), rig.mesh.peers.value) },
        )
    }

    /** The timer outlives the seam too, so a `close` stuck behind the same write is freed. */
    @Test
    fun aStalledSendEndsAtTheLimitAfterTheSeamHasClosed(): TestResult = test {
        val rig = rig()
        rig.a.onSend = { withContext(NonCancellable) { rig.a.untilAborted() } }
        rig.a.onClose = { rig.a.untilAborted() }
        val sending = launch { rig.mesh.broadcast(frame(1)) }
        runCurrent()
        val closing = launch { rig.mesh.close() }
        advanceTimeBy(DEFAULT_MESH_STALL_BOUND)
        runCurrent()
        assertAll({ assertTrue(sending.isCompleted) }, { assertTrue(closing.isCompleted) })
    }

    /** A link being replaced is told goodbye in its turn: a transport is never given two frames at once. */
    @Test
    fun theGoodbyeToAReplacedLinkWaitsForTheFrameBeforeIt(): TestResult = test {
        val rig = rig(theirNonce = 0xFF.toByte())
        val reading = CompletableDeferred<Unit>()
        rig.a.onSend = { reading.await() }
        backgroundScope.launch { rig.mesh.broadcast(frame(1)) }
        runCurrent()
        // The lower nonce wins, so this link replaces the one that is still sending.
        rig.mesh.addLink(link(a, theirNonce = 0))
        runCurrent()
        val attemptsWhileStuck = rig.a.attempts
        reading.complete(Unit)
        runCurrent()
        assertAll(
            { assertEquals(1, attemptsWhileStuck, "the goodbye is waiting") },
            { assertEquals(listOf(1, MeshWire.encodeGoodbye().last().toInt()), rig.a.sent) },
            { assertEquals(1, rig.a.mostAtOnce) },
        )
    }

    /** A link that fails outright still loses its peer at once, and takes nobody with it. */
    @Test
    fun aFailedSendStillDropsOnlyItsOwnPeer(): TestResult = test {
        val rig = rig()
        rig.a.onSend = { error("the link is dead") }
        rig.mesh.broadcast(frame(1))
        assertAll(
            { assertEquals(setOf(me, b), rig.mesh.peers.value) },
            { assertEquals(listOf(1), rig.b.sent) },
        )
    }

    /** `withPrincipal` and the mesh's own `singleCollection` both sit between the mesh and the transport. */
    @Test
    fun anAbortReachesTheTransportThroughEveryWrapper(): TestResult = test {
        val (mine, _) = connectionPair()
        val raw = Link(mine)
        raw.withPrincipal(Principal("alice")).singleCollection(StandardTestDispatcher(testScheduler)).abort()
        assertEquals(1 to 0, raw.aborts to raw.closes)
    }

    @Test
    fun aLimitOfNothingIsRefused(): TestResult = test {
        assertFailsWith<IllegalArgumentException> { hubMesh(me, emptyList(), testScheduler, stallBound = ZERO) }
    }

    private fun test(body: suspend TestScope.() -> Unit): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) { body() }

    private class Rig(val mesh: Mesh, val a: Link, val b: Link)

    private suspend fun TestScope.rig(stallBound: Duration = DEFAULT_MESH_STALL_BOUND, theirNonce: Byte = 0): Rig {
        val links = listOf(a, b).map { link(it, theirNonce) }
        val dispatcher = StandardTestDispatcher(testScheduler)
        val mesh = async { hubMesh(me, links, dispatcher, Random(1), stallBound = stallBound) }.await()
        links.forEach { it.recording = true }
        return Rig(mesh, links[0], links[1])
    }

    /** Our end of a link to [peer], whose own end answers the handshake. */
    private fun TestScope.link(peer: PeerId, theirNonce: Byte): Link {
        val (mine, theirs) = connectionPair()
        backgroundScope.launch {
            theirs.incoming.first()
            theirs.send(MeshWire.encodeHello(peer, ByteArray(16) { theirNonce }))
        }
        return Link(mine)
    }

    private fun frame(n: Int) = byteArrayOf(n.toByte())

    /** A link whose sends do [onSend] first, and which counts what is done to it. */
    private class Link(private val delegate: Connection) : Connection by delegate {
        private val closed = CompletableDeferred<Unit>()
        var recording = false
        var onSend: suspend () -> Unit = {}
        var onClose: suspend () -> Unit = {}
        val sent = mutableListOf<Int>()
        private val aborted = CompletableDeferred<Unit>()
        var attempts = 0
        var aborts = 0
        var closes = 0
        var mostAtOnce = 0
        private var now = 0

        /** Gives up in the end, so a mesh that never aborts fails its test and does not hang the run. */
        suspend fun untilAborted() {
            withTimeoutOrNull(1.hours) { aborted.await() }
        }

        suspend fun untilClosed() {
            withTimeoutOrNull(1.hours) { closed.await() }
        }

        override suspend fun send(frame: ByteArray) {
            if (!recording) return delegate.send(frame)
            attempts++
            mostAtOnce = maxOf(mostAtOnce, ++now)
            try {
                onSend()
            } finally {
                now--
            }
            sent += frame.last().toInt()
        }

        override suspend fun close() {
            closes++
            closed.complete(Unit)
            onClose()
            delegate.close()
        }

        override suspend fun abort() {
            aborts++
            aborted.complete(Unit)
            delegate.close()
        }
    }

    private companion object {
        val NEVER = CompletableDeferred<Unit>()
    }
}
