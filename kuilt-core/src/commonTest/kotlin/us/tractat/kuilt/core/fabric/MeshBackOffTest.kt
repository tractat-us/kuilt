@file:OptIn(ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.core.fabric

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.connectionPair
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** A peer that stalls again soon after it was let back in is kept out for a while (#4572). */
class MeshBackOffTest {
    private val me = PeerId("hub")
    private val a = PeerId("a")
    private val b = PeerId("b")

    /** A phone that froze has done nothing wrong, and it is back at its first dial. */
    @Test
    fun aPeerThatStalledOnceMayComeBackAtOnce(): TestResult = test {
        val hub = hub()
        hub.stall(a)
        hub.dial(a)
        assertEquals(setOf(me, a), hub.peers)
    }

    /** Each stall counts from the moment its peer was let back in. The time stops growing at two minutes. */
    @Test
    fun eachFurtherStallKeepsThePeerOutForTwiceAsLong(): TestResult = test {
        val hub = hub()
        hub.stall(a)
        for (keptOutFor in listOf(10, 20, 40, 80, 120, 120).map { it.seconds }) {
            hub.stall(a)
            hub.assertKeptOutFor(keptOutFor, a)
        }
    }

    /** It must not list a hub that does not list it, or it would let that hub go in turn, and count a drop for it. */
    @Test
    fun theFarEndOfARefusedLinkNeverListsUs(): TestResult = test {
        val hub = hub()
        repeat(2) { hub.stall(a) }
        val (mine, theirs) = connectionPair()
        val far = async { runCatchingCancellable { peerMesh(LinkMemory(a), listOf(theirs), dispatcher()) }.exceptionOrNull() }
        hub.mesh.addLink(mine)
        runCurrent()
        assertTrue(far.isCompleted, "it is told at once, and does not wait out the greeting")
        assertIs<LinkNotOpenedException>(far.await())
    }

    @Test
    fun twoMinutesWithoutAStallAreForgiven(): TestResult = test {
        val hub = hub()
        repeat(2) { hub.stall(a) }
        advanceTimeBy(10.seconds + 2.minutes + MARGIN)
        hub.stall(a)
        hub.dial(a)
        assertEquals(setOf(me, a), hub.peers, "it starts again from the beginning")
    }

    /** The two minutes run from the end of the time it was kept out. Otherwise a peer kept out for that long would be forgiven for it. */
    @Test
    fun aStallJustWithinTheTwoMinutesStillCounts(): TestResult = test {
        val hub = hub()
        repeat(2) { hub.stall(a) }
        advanceTimeBy(10.seconds + 2.minutes - STALL_BOUND - MARGIN)
        hub.stall(a)
        hub.assertKeptOutFor(20.seconds, a)
    }

    /** A link that broke says nothing about whether its peer reads. */
    @Test
    fun onlyAStallCounts(): TestResult = test {
        val hub = hub()
        repeat(3) { hub.breakOff(a) }
        hub.dial(a)
        assertEquals(setOf(me, a), hub.peers)
    }

    /** A broken link between two stalls neither counts nor wipes out the first one. */
    @Test
    fun aBrokenLinkBetweenTwoStallsChangesNothing(): TestResult = test {
        val hub = hub()
        hub.stall(a)
        hub.breakOff(a)
        hub.stall(a)
        hub.assertKeptOutFor(10.seconds, a)
    }

    @Test
    fun nobodyElseIsKeptOut(): TestResult = test {
        val hub = hub()
        repeat(2) { hub.stall(a) }
        hub.dial(b)
        assertEquals(setOf(me, b), hub.peers)
    }

    /** The app's answer comes first: a stranger that names a peer which is kept out is told what any stranger is told. */
    @Test
    fun aLinkThatTheAppTurnsAwayIsStillRejectedByName(): TestResult = test {
        var letIn = true
        val hub = hub(admission = { _, _ -> letIn })
        repeat(2) { hub.stall(a) }
        letIn = false
        val (mine, theirs) = connectionPair()
        backgroundScope.launchReadingFarEnd(theirs, a, ByteArray(16), dispatcher())
        assertIs<LinkRejectedException>(runCatchingCancellable { hub.mesh.addLink(mine) }.exceptionOrNull())
    }

    /** Whoever is woken by the peer's leaving, to dial it again, has to find it in the set already. */
    @Test
    fun aPeerIsRefusedBeforeItLeavesAndNoLongerOnceItMayComeBack(): TestResult = test {
        val hub = hub()
        hub.stall(a)
        val afterOne = hub.mesh.refused.value
        val asItLeft = mutableListOf<Set<PeerId>>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            hub.mesh.peers.drop(1).filter { a !in it }.collect { asItLeft += hub.mesh.refused.value }
        }
        hub.stall(a)
        advanceTimeBy(STALL_BOUND - MARGIN)
        val justBefore = hub.mesh.refused.value
        advanceTimeBy(MARGIN * 2)
        assertAll(
            { assertEquals(emptySet<PeerId>(), afterOne, "one stall costs nothing") },
            { assertEquals(listOf(setOf(a)), asItLeft) },
            { assertEquals(setOf(a), justBefore) },
            { assertEquals(emptySet<PeerId>(), hub.mesh.refused.value) },
        )
    }

    /** Its timers end with it, so nobody would ever be taken out of the set again. */
    @Test
    fun aMeshThatHasEndedRefusesNobodyByName(): TestResult = test {
        val hub = hub()
        repeat(2) { hub.stall(a) }
        hub.mesh.close()
        assertEquals(emptySet<PeerId>(), hub.mesh.refused.value)
    }

    private inner class Hub(private val scope: TestScope, val mesh: Mesh) {
        val peers: Set<PeerId> get() = mesh.peers.value

        /** One dial from [peer], whether or not it is let in. */
        suspend fun dial(peer: PeerId): Link {
            val (mine, theirs) = connectionPair()
            scope.backgroundScope.launch {
                try {
                    greetAndRead(theirs, peer, ByteArray(16), scope.dispatcher())
                } catch (_: LinkNotOpenedException) {
                    // It was not let in, and would dial again.
                }
            }
            val link = Link(mine)
            mesh.addLink(link)
            scope.runCurrent()
            return link
        }

        /** [peer] dials, takes nothing of a frame, and is let go at the limit. */
        suspend fun stall(peer: PeerId) {
            val link = dial(peer)
            assertEquals(setOf(me, peer), peers, "it has to be in to stall")
            link.onSend = { NEVER.await() }
            mesh.broadcast(byteArrayOf(1))
            scope.advanceTimeBy(STALL_BOUND)
            scope.runCurrent()
            assertEquals(setOf(me), peers, "it was let go")
        }

        /** [peer] dials, and its link breaks under a frame. */
        suspend fun breakOff(peer: PeerId) = breakUnderAFrame(dial(peer))

        private suspend fun breakUnderAFrame(link: Link) {
            link.onSend = { error("the link is dead") }
            mesh.broadcast(byteArrayOf(1))
            scope.runCurrent()
            assertEquals(setOf(me), peers, "it was let go")
        }

        /** [peer] is let back in no sooner than [keptOutFor] from now, and no later. Its link is broken off again. */
        suspend fun assertKeptOutFor(keptOutFor: Duration, peer: PeerId) {
            dial(peer)
            val atOnce = peers
            scope.advanceTimeBy(keptOutFor - MARGIN)
            dial(peer)
            val justBefore = peers
            scope.advanceTimeBy(MARGIN * 2)
            val link = dial(peer)
            val after = peers
            assertAll(
                { assertEquals(setOf(me), atOnce, "kept out at once, for $keptOutFor") },
                { assertEquals(setOf(me), justBefore, "still kept out just before $keptOutFor") },
                { assertEquals(setOf(me, peer), after, "let back in after $keptOutFor") },
            )
            breakUnderAFrame(link)
        }
    }

    private class Link(private val delegate: Connection) : Connection by delegate {
        var onSend: suspend () -> Unit = {}

        override suspend fun send(frame: ByteArray) {
            onSend()
            delegate.send(frame)
        }

        override suspend fun abort() = delegate.close()
    }

    private suspend fun TestScope.hub(admission: LinkAdmission = LinkAdmission.AcceptAll) =
        Hub(this, hubMesh(LinkMemory(me), emptyList(), dispatcher(), Random(1), admission = admission, stallBound = STALL_BOUND))

    private fun TestScope.dispatcher() = StandardTestDispatcher(testScheduler)

    private fun test(body: suspend TestScope.() -> Unit): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) { body() }

    private companion object {
        val NEVER = CompletableDeferred<Unit>()
        val STALL_BOUND = 10.seconds
        val MARGIN = 1.seconds
    }
}
