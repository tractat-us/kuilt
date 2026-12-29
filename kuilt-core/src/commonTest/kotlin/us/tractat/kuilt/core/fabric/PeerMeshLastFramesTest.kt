@file:OptIn(ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.core.fabric

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.CloseReason
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.connectionPair
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A [peerMesh] ends with its last peer. If that peer left in good order, the app still gets all that it had sent, a replaced link's tail
 * and the frames held behind it included (#4572).
 */
class PeerMeshLastFramesTest {

    /** 10 frames, a new link, 20 more, and then the far end closes, at three moments of the app's reading. */
    @Test
    fun theAppGetsAllThatAPeerSentBeforeItLeft(): TestResult = test {
        for (closesAfter in listOf(0, 300, 700)) {
            val rig = rig()
            rig.appReads()
            rig.sendOnTwoLinks()
            delay(closesAfter.milliseconds)
            rig.far.close()
            advanceTimeBy(20.seconds)
            runCurrent()
            assertAll(
                { assertEquals((1..30).toList(), rig.got, "closed after $closesAfter ms") },
                { assertEquals(SeamState.Torn(CloseReason.RemoteRequested), rig.us.state.value) },
                { assertEquals(true, rig.incomingEnded) },
            )
        }
    }

    /** The peer has gone, so nobody is told that it is still there. The seam goes on until the app has its frames. */
    @Test
    fun thePeerIsGoneAtOnceAndTheSeamEndsWithItsLastFrame(): TestResult = test {
        val rig = rig()
        rig.appReads()
        rig.sendOnTwoLinks()
        rig.far.close()
        runCurrent()
        val peers = rig.us.peers.value
        val state = rig.us.state.value
        advanceTimeBy(20.seconds)
        runCurrent()
        assertAll(
            { assertEquals(setOf(rig.us.selfId), peers) },
            { assertEquals(SeamState.Woven, state) },
            // The app takes the 29th then, so there is room for the last.
            { assertEquals(28 * 50L, rig.tornAt) },
        )
    }

    /** One link, and an app that has no room for what came on it. So the link's reader has not got as far as the end (#4913). */
    @Test
    fun aPeerIsGoneAtOnceAlthoughTheAppHasNoRoomForItsFrames(): TestResult = test {
        val rig = rig()
        for (n in 1..30) rig.far.broadcast(byteArrayOf(n.toByte()))
        runCurrent()
        val before = rig.us.peers.value
        rig.far.close()
        runCurrent()
        val after = rig.us.peers.value
        val state = rig.us.state.value
        rig.appReads()
        advanceTimeBy(20.seconds)
        runCurrent()
        assertAll(
            { assertEquals(setOf(rig.us.selfId, rig.far.selfId), before, "rig: it was there") },
            { assertEquals(setOf(rig.us.selfId), after) },
            { assertEquals(SeamState.Woven, state) },
            { assertEquals((1..30).toList(), rig.got) },
            { assertEquals(SeamState.Torn(CloseReason.RemoteRequested), rig.us.state.value) },
        )
    }

    /** Its new link is taken at once, and the app gets the old one's frames first. */
    @Test
    fun aPeerWhoseFramesTheAppHasNoRoomForMayComeBack(): TestResult = test {
        val rig = rig()
        for (n in 1..20) rig.far.broadcast(byteArrayOf(n.toByte()))
        runCurrent()
        rig.far.close()
        runCurrent()
        val between = rig.us.peers.value
        val back = testMesh("far", Random(9))
        join(rig.us, back)
        for (n in 21..30) back.broadcast(byteArrayOf(n.toByte()))
        runCurrent()
        val peers = rig.us.peers.value
        rig.appReads()
        advanceTimeBy(20.seconds)
        runCurrent()
        assertAll(
            { assertEquals(setOf(rig.us.selfId), between, "rig: it had left") },
            { assertEquals(setOf(rig.us.selfId, back.selfId), peers) },
            { assertEquals((1..30).toList(), rig.got) },
            { assertEquals(SeamState.Woven, rig.us.state.value) },
        )
    }

    /** With nothing left to read, nobody ever sees a live seam that has no peer. */
    @Test
    fun aPeerThatLeavesNothingBehindEndsTheSeamInOneStep(): TestResult = test {
        val rig = rig()
        rig.appReads()
        rig.far.broadcast(byteArrayOf(1))
        runCurrent()
        val seen = mutableListOf<SeamState>()
        // Unconfined, so that it runs inside each change.
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { rig.us.peers.collect { if (it.size == 1) seen += rig.us.state.value } }
        rig.far.close()
        runCurrent()
        assertEquals(listOf<SeamState>(SeamState.Torn(CloseReason.RemoteRequested)), seen)
    }

    @Test
    fun anAppThatStopsDoesNotKeepTheSeam(): TestResult = test {
        val rig = rig()
        val app = rig.appReads()
        rig.sendOnTwoLinks()
        rig.far.close()
        delay(200.milliseconds)
        app.cancel()
        val from = currentTime
        advanceTimeBy(60.seconds)
        runCurrent()
        val torn = assertIs<SeamState.Torn>(rig.us.state.value)
        assertAll(
            { assertIs<CloseReason.Error>(torn.reason) },
            // Counted in ten parts from when the peer left, 200 ms before the app stopped.
            { assertEquals(10_800L, rig.tornAt?.minus(from)) },
        )
    }

    /** The last frame waits for an older link whose far end never says goodbye, and not for the app. That takes longer than the app would have. */
    @Test
    fun anAppWithNothingToReadHasNotStopped(): TestResult = test {
        val us = testMesh("us", Random(1), endsWithItsLastPeer = true, limits = MeshLimits(drainBound = 20.seconds))
        val far = testMesh("far", Random(7))
        val rig = Rig(this, us, far)
        rig.appReads()
        val (mine, theirs) = connectionPair()
        val silent = Silent(theirs)
        backgroundScope.launch { us.addLink(mine) }
        backgroundScope.launch { far.addLink(silent) }
        runCurrent()
        silent.saysNothing = true
        join(us, far)
        far.broadcast(byteArrayOf(1))
        // It has read our goodbye. So only its own is missing.
        theirs.send(PacedFrame.report(1))
        runCurrent()
        far.close()
        advanceTimeBy(15.seconds)
        runCurrent()
        val before = rig.got.toList()
        val state = us.state.value
        advanceTimeBy(15.seconds)
        runCurrent()
        assertAll(
            { assertEquals(emptyList(), before, "rig: the frame waits") },
            { assertEquals(SeamState.Woven, state) },
            { assertEquals(listOf(1), rig.got) },
            { assertEquals(SeamState.Torn(CloseReason.RemoteRequested), us.state.value) },
        )
    }

    @Test
    fun ourOwnCloseDoesNotWaitForTheApp(): TestResult = test {
        val rig = rig()
        rig.sendOnTwoLinks()
        rig.far.close()
        runCurrent()
        val before = rig.us.state.value
        rig.us.close()
        runCurrent()
        assertAll(
            { assertEquals(SeamState.Woven, before, "rig: it was waiting") },
            { assertEquals(SeamState.Torn(CloseReason.Normal), rig.us.state.value) },
        )
    }

    /** As at any other time before the end. */
    @Test
    fun aPeerThatComesMeanwhileKeepsTheSeam(): TestResult = test {
        val rig = rig()
        rig.appReads()
        rig.sendOnTwoLinks()
        rig.far.close()
        runCurrent()
        val other = testMesh("other", Random(3))
        join(rig.us, other)
        advanceTimeBy(20.seconds)
        runCurrent()
        val between = rig.us.state.value
        other.close()
        runCurrent()
        assertAll(
            { assertEquals((1..30).toList(), rig.got) },
            { assertEquals(SeamState.Woven, between) },
            { assertIs<SeamState.Torn>(rig.us.state.value) },
        )
    }

    /** The app's time starts again when the peer that came has left as well. */
    @Test
    fun aPeerThatCameAndLeftGivesTheAppItsTimeAgain(): TestResult = test {
        val rig = rig()
        rig.sendOnTwoLinks()
        rig.far.close()
        delay(5.seconds)
        val other = testMesh("other", Random(3))
        join(rig.us, other)
        delay(2.seconds)
        other.close()
        val from = currentTime
        advanceTimeBy(60.seconds)
        runCurrent()
        assertEquals(10_000L, rig.tornAt?.minus(from))
    }

    /** The first of two peers to leave had frames held. The second one's leaving must not cost them. */
    @Test
    fun aPeerThatLeftBeforeTheLastOneIsHeardToo(): TestResult = test {
        val rig = rig()
        val other = testMesh("other", Random(3))
        join(rig.us, other)
        rig.appReads()
        rig.sendOnTwoLinks()
        rig.far.close()
        runCurrent()
        other.close()
        advanceTimeBy(20.seconds)
        runCurrent()
        assertAll(
            { assertEquals((1..30).toList(), rig.got) },
            { assertIs<SeamState.Torn>(rig.us.state.value) },
        )
    }

    /** The first of two peers to go left in good order, with frames held. The second is idle, and its link is lost. */
    @Test
    fun aPeerThatLeftIsHeardAlthoughTheLastOneIsLost(): TestResult = test {
        val rig = rig()
        val other = testMesh("other", Random(3))
        val othersLink = join(rig.us, other)
        rig.appReads()
        rig.sendOnTwoLinks()
        rig.far.close()
        runCurrent()
        rig.lose(othersLink)
        val peers = rig.us.peers.value
        advanceTimeBy(20.seconds)
        runCurrent()
        assertAll(
            { assertEquals(setOf(rig.us.selfId), peers, "the lost peer is gone at once") },
            { assertEquals((1..30).toList(), rig.got) },
            // As for a lost last peer that nobody waits behind.
            { assertEquals(SeamState.Torn(CloseReason.RemoteRequested), rig.us.state.value) },
            { assertEquals(28 * 50L, rig.tornAt) },
        )
    }

    /** The other order: the lost peer goes first, and the one that leaves in good order goes last. */
    @Test
    fun aPeerThatWasLostBeforeTheLastOneLeftIsHeardToo(): TestResult = test {
        val rig = rig()
        val other = testMesh("other", Random(3))
        join(rig.us, other)
        rig.appReads()
        rig.sendOnTwoLinks()
        rig.lose(rig.newest)
        other.close()
        advanceTimeBy(20.seconds)
        runCurrent()
        assertAll(
            { assertEquals((1..30).toList(), rig.got) },
            { assertEquals(SeamState.Torn(CloseReason.RemoteRequested), rig.us.state.value) },
        )
    }

    /** What it sent on its first visit is owed to the app, whatever becomes of the second. */
    @Test
    fun aPeerThatLeftAndCameBackIsHeardAlthoughItsNewLinkIsLost(): TestResult = test {
        val rig = rig()
        rig.appReads()
        rig.sendOnTwoLinks()
        rig.far.close()
        runCurrent()
        val back = testMesh("far", Random(9))
        val itsLink = join(rig.us, back)
        back.broadcast(byteArrayOf(31))
        runCurrent()
        val between = rig.us.peers.value
        rig.lose(itsLink)
        val after = rig.us.peers.value
        advanceTimeBy(20.seconds)
        runCurrent()
        assertAll(
            { assertEquals(setOf(rig.us.selfId, back.selfId), between, "rig: it is back") },
            { assertEquals(setOf(rig.us.selfId), after) },
            { assertEquals((1..31).toList(), rig.got) },
            { assertEquals(SeamState.Torn(CloseReason.RemoteRequested), rig.us.state.value) },
        )
    }

    /** With the first visit read, only the lost link's own tail is left. That is not waited for. */
    @Test
    fun aPeerThatCameBackAndIsLostLaterEndsTheSeamAtOnce(): TestResult = test {
        val rig = rig()
        val app = rig.appReads()
        rig.sendOnTwoLinks()
        val other = testMesh("other", Random(3))
        val othersLink = join(rig.us, other)
        rig.far.close()
        advanceTimeBy(5.seconds)
        runCurrent()
        val heard = rig.got.toList()
        app.cancel()
        val back = testMesh("far", Random(9))
        val itsLink = join(rig.us, back)
        for (n in 31..40) back.broadcast(byteArrayOf(n.toByte()))
        runCurrent()
        rig.lose(othersLink)
        val between = rig.us.state.value
        rig.lose(itsLink)
        assertAll(
            { assertEquals((1..30).toList(), heard) },
            { assertEquals(SeamState.Woven, between) },
            { assertEquals(SeamState.Torn(CloseReason.RemoteRequested), rig.us.state.value) },
        )
    }

    /** The mesh is still being built: another link has yet to open, and never does. */
    @Test
    fun aPeerThatLeftWhileTheMeshWasBuiltIsHeard(): TestResult = test {
        val far = testMesh("far", Random(7))
        val links = List(2) { connectionPair() }
        val (silent, _) = connectionPair()
        backgroundScope.launch {
            // The first ones on the older link. So the peer has left, and its last frames wait behind that link's.
            far.addLink(links[0].second)
            for (n in 1..10) far.broadcast(byteArrayOf(n.toByte()))
            far.flush(Duration.INFINITE)
            far.addLink(links[1].second)
            for (n in 11..30) far.broadcast(byteArrayOf(n.toByte()))
            far.flush(Duration.INFINITE)
            far.close()
        }
        val us = testMesh(
            "us", Random(1), endsWithItsLastPeer = true, DeliveryPolicy(capacity = 1), connections = links.map { it.first } + silent,
        )
        val rig = Rig(this, us, far)
        val state = us.state.value
        val peers = us.peers.value
        rig.appReads()
        advanceTimeBy(20.seconds)
        runCurrent()
        assertAll(
            { assertEquals(setOf(us.selfId), peers, "rig: the peer has left") },
            { assertEquals(SeamState.Woven, state) },
            { assertEquals((1..30).toList(), rig.got) },
            { assertEquals(SeamState.Torn(CloseReason.RemoteRequested), us.state.value) },
        )
    }

    /** A link that is lost says nothing in good order. Its seam ends at once, as it always has. */
    @Test
    fun aLastPeerThatIsLostEndsTheSeamAtOnce(): TestResult = test {
        val rig = rig()
        rig.sendOnTwoLinks()
        rig.lose(rig.newest)
        assertIs<SeamState.Torn>(rig.us.state.value)
    }

    internal class Breakable(private val inner: Connection) : Connection by inner {
        var broken = false
        override suspend fun send(frame: ByteArray) = if (broken) throw IllegalStateException("reset") else inner.send(frame)
    }

    /** Once it [saysNothing], the other end hears neither a frame nor a close. */
    private class Silent(private val inner: Connection) : Connection by inner {
        var saysNothing = false
        override suspend fun send(frame: ByteArray) {
            if (!saysNothing) inner.send(frame)
        }

        override suspend fun close() {
            if (!saysNothing) inner.close()
        }

        override suspend fun abort() = close()
    }

    /** [us] is the peer mesh, whose app has room for one frame. [far] is the peer. */
    private class Rig(private val scope: TestScope, val us: Mesh, val far: Mesh) {
        val got = mutableListOf<Int>()
        var tornAt: Long? = null
        var incomingEnded = false
        lateinit var newest: Breakable

        init {
            scope.backgroundScope.launch {
                us.state.collect { if (it is SeamState.Torn) tornAt = scope.currentTime }
            }
        }

        /** One frame each 50 ms. */
        fun appReads(): Job = scope.backgroundScope.launch {
            us.incoming.collect {
                got += it.toByteArray()[0].toInt()
                delay(50.milliseconds)
            }
            incomingEnded = true
        }

        /** [link] breaks, and [us] finds out as it writes. */
        fun lose(link: Breakable) {
            link.broken = true
            scope.backgroundScope.launch { us.broadcast(byteArrayOf(1)) }
            scope.runCurrent()
        }

        suspend fun sendOnTwoLinks() {
            for (n in 1..10) far.broadcast(byteArrayOf(n.toByte()))
            scope.runCurrent()
            newest = scope.join(us, far)
            for (n in 11..30) far.broadcast(byteArrayOf(n.toByte()))
            scope.runCurrent()
        }
    }

    private suspend fun TestScope.rig(): Rig {
        val us = testMesh("us", Random(1), endsWithItsLastPeer = true, DeliveryPolicy(capacity = 1))
        val far = testMesh("far", Random(7))
        join(us, far)
        return Rig(this, us, far).also { runCurrent() }
    }

    private fun test(body: suspend TestScope.() -> Unit): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP, testBody = body)
}

/** One new link between [one] and [other], opened. Returns [one]'s end. */
private fun TestScope.join(one: Mesh, other: Mesh): PeerMeshLastFramesTest.Breakable {
    val (mine, theirs) = connectionPair()
    val breakable = PeerMeshLastFramesTest.Breakable(mine)
    backgroundScope.launch { one.addLink(breakable) }
    backgroundScope.launch { other.addLink(theirs) }
    runCurrent()
    return breakable
}
