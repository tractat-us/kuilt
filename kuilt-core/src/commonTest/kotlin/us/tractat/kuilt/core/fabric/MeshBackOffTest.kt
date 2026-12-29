@file:OptIn(ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.core.fabric

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.FabricAvailability
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.SeamState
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
import kotlin.time.Duration.Companion.milliseconds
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
    fun theFirstTimeOutIsTheStallBound(): TestResult = test {
        val hub = hub(stallBound = 7.seconds)
        repeat(2) { hub.stall(a) }
        hub.assertKeptOutFor(7.seconds, a)
    }

    /** A stall is found only once the bound is up. Were the first one forgotten by then, the second would never count. */
    @Test
    fun aStallBoundOfTwoMinutesStillKeepsAPeerOutFromTheSecondStallOn(): TestResult = test {
        val hub = hub(stallBound = 2.minutes)
        repeat(2) { hub.stall(a) }
        hub.assertKeptOutFor(2.minutes, a)
    }

    // ── a peer that came back and kept up ──

    /** An app that hangs takes what fits in a buffer and stops. This one's network was out. */
    @Test
    fun aPeerThatReadOnForTheStallBoundStartsAgain(): TestResult = test {
        val hub = hub()
        repeat(4) { hub.stall(a, readsOnFor = STALL_BOUND) }
        assertEquals(emptySet(), hub.mesh.refused.value)
    }

    @Test
    fun aPeerThatStopsJustBeforeThatDoesNot(): TestResult = test {
        val hub = hub()
        hub.stall(a)
        hub.stall(a, readsOnFor = STALL_BOUND - MARGIN)
        hub.assertKeptOutFor(10.seconds, a)
    }

    /** It wipes out what was before, and is a first stall itself. */
    @Test
    fun theStallAfterItHadReadOnIsTheFirst(): TestResult = test {
        val hub = hub()
        hub.stallAndServe(a, times = 3)
        hub.stall(a, readsOnFor = STALL_BOUND)
        hub.stall(a)
        hub.assertKeptOutFor(10.seconds, a)
    }

    /** Nothing was sent to it, so it owed nothing. Two followers of one Raft leader have such a link. */
    @Test
    fun aPeerThatWasSentNothingForTheStallBoundStartsAgain(): TestResult = test {
        val hub = hub()
        repeat(4) { hub.stall(a, quietFor = STALL_BOUND) }
        assertEquals(emptySet(), hub.mesh.refused.value)
    }

    @Test
    fun aQuietTimeThatIsShorterDoesNotCount(): TestResult = test {
        val hub = hub()
        hub.stall(a)
        hub.stall(a, quietFor = STALL_BOUND - MARGIN)
        hub.assertKeptOutFor(10.seconds, a)
    }

    // ── what is forgotten, and what never counted ──

    @Test
    fun twoMinutesWithoutAStallAreForgiven(): TestResult = test {
        val hub = hub()
        repeat(2) { hub.stall(a) }
        advanceTimeBy(10.seconds + 2.minutes + MARGIN)
        hub.stall(a)
        hub.dial(a)
        assertEquals(setOf(me, a), hub.peers, "it starts again from the beginning")
    }

    /** They run from the end of the time it was kept out, to when it stops reading. Otherwise a peer kept out for that long would be forgiven for it. */
    @Test
    fun aStallJustWithinTheTwoMinutesStillCounts(): TestResult = test {
        val hub = hub()
        repeat(2) { hub.stall(a) }
        advanceTimeBy(10.seconds + 2.minutes - MARGIN)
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

    /** Whoever says so watches the path. The far end is not to blame. */
    @Test
    fun aPathThatStayedOutDoesNotCount(): TestResult = test {
        val hub = hub()
        hub.stall(a)
        val path = MutableStateFlow<FabricAvailability>(FabricAvailability.Available)
        hub.dial(a, Path.Watched(path))
        path.value = FabricAvailability.Unavailable("no signal")
        hub.mesh.broadcast(byteArrayOf(1))
        // Not much later than that, or a refusal of 10 s would be over.
        advanceTimeBy(30.seconds + MARGIN)
        assertEquals(setOf(me), hub.peers, "rig: it was let go")
        assertEquals(emptySet(), hub.mesh.refused.value)
    }

    /** It reads on, and says things that no kuilt says. */
    @Test
    fun aFarEndThatBreaksTheRulesDoesNotCount(): TestResult = test {
        val hub = hub()
        hub.stall(a)
        val (mine, theirs) = connectionPair()
        backgroundScope.launch { theirs.greetMesh(a, meshNonce()) }
        hub.mesh.addLink(mine)
        theirs.send(PacedFrame.report(1_000))
        runCurrent()
        assertEquals(setOf(me), hub.peers, "rig: it was let go")
        assertEquals(emptySet(), hub.mesh.refused.value)
    }

    /** The peer reads on, on the link that replaced this one. */
    @Test
    fun aStallOnAReplacedLinkDoesNotCount(): TestResult = test {
        val ended = mutableListOf<MeshDisplacement>()
        val hub = hub(onDisplacement = { ended += it })
        hub.stall(a)
        val old = hub.dial(a, nonce = meshNonce(9))
        old.onSend = { NEVER.await() }
        hub.mesh.broadcast(byteArrayOf(1))
        runCurrent()
        hub.dial(a, nonce = meshNonce(1))
        advanceTimeBy(STALL_BOUND)
        runCurrent()
        assertAll(
            { assertEquals(listOf(MeshDisplacement.Outcome.LinkLoss), ended.filterIsInstance<MeshDisplacement.Drained>().map { it.outcome }, "rig: it stalled") },
            { assertEquals(setOf(me, a), hub.peers) },
            { assertEquals(emptySet(), hub.mesh.refused.value) },
        )
    }

    @Test
    fun lettingOnePeerBackInLeavesTheOthersOut(): TestResult = test {
        val hub = hub()
        hub.stallAndServe(b, times = 2)
        hub.stall(a)
        hub.stall(b)
        hub.stall(a, quietFor = 3.seconds)
        val both = hub.mesh.refused.value
        // 13 s of b's 20 s are over, and none of a's 10 s.
        advanceTimeBy(8.seconds)
        assertAll({ assertEquals(setOf(a, b), both) }, { assertEquals(setOf(a), hub.mesh.refused.value) })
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

    /** A peer that leaves the set may come back. Whoever tells its user so has to see that the mesh has only ended. */
    @Test
    fun aMeshHasEndedBeforeTheSetIsEmptiedForThat(): TestResult = test {
        val hub = hub()
        repeat(2) { hub.stall(a) }
        val asItWasEmptied = mutableListOf<SeamState>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            hub.mesh.refused.drop(1).collect { asItWasEmptied += hub.mesh.state.value }
        }
        hub.mesh.close()
        assertIs<SeamState.Torn>(asItWasEmptied.single())
    }

    /** The same for one that ends by itself, as its last peer leaves. */
    @Test
    fun aPeerMeshThatEndedWithItsLastPeerRefusesNobodyByName(): TestResult = test {
        val hub = hub(endsWithItsLastPeer = true)
        val other = hub.dial(b)
        repeat(2) { hub.stall(a, others = setOf(b)) }
        val before = hub.mesh.refused.value
        other.onSend = { error("the link is dead") }
        runCatchingCancellable { hub.mesh.broadcast(byteArrayOf(1)) }
        runCurrent()
        assertAll(
            { assertEquals(setOf(a), before, "rig: it was kept out") },
            { assertIs<SeamState.Torn>(hub.mesh.state.value) },
            { assertEquals(emptySet(), hub.mesh.refused.value) },
        )
    }

    private inner class Hub(private val scope: TestScope, val mesh: Mesh, private val stallBound: Duration) {
        val peers: Set<PeerId> get() = mesh.peers.value

        /** One dial from [peer], whether or not it is let in. */
        suspend fun dial(peer: PeerId, path: Path? = null, nonce: ByteArray = meshNonce()): Link {
            val (mine, theirs) = connectionPair()
            scope.backgroundScope.launch {
                try {
                    greetAndRead(theirs, peer, nonce, scope.dispatcher())
                } catch (_: LinkNotOpenedException) {
                    // It was not let in, and would dial again.
                }
            }
            val link = Link(mine, path)
            mesh.addLink(link)
            scope.runCurrent()
            return link
        }

        /**
         * [peer] dials, reads a frame each second [for so long][readsOnFor], hears nothing [for so long][quietFor], takes nothing of
         * the next frame, and is let go at the limit.
         */
        suspend fun stall(peer: PeerId, readsOnFor: Duration = Duration.ZERO, quietFor: Duration = Duration.ZERO, others: Set<PeerId> = emptySet()) {
            val link = dial(peer)
            assertEquals(others + me + peer, peers, "it has to be in to stall")
            repeat(readsOnFor.inWholeSeconds.toInt()) {
                scope.advanceTimeBy(1.seconds)
                mesh.broadcast(byteArrayOf(1))
                scope.runCurrent()
            }
            // The last report is on its way for up to 100 ms.
            scope.advanceTimeBy(quietFor + if (readsOnFor.isPositive()) 200.milliseconds else Duration.ZERO)
            link.onSend = { NEVER.await() }
            mesh.broadcast(byteArrayOf(1))
            scope.advanceTimeBy(stallBound)
            scope.runCurrent()
            assertEquals(others + me, peers, "it was let go")
        }

        /** [stall] again and again, each time once [peer] may come back. */
        suspend fun stallAndServe(peer: PeerId, times: Int) = repeat(times) {
            stall(peer)
            mesh.refused.first { peer !in it }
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

    private class Link(private val delegate: Connection, path: Path?) : Connection by delegate {
        var onSend: suspend () -> Unit = {}

        override val traits: LinkTraits = delegate.traits.copy(path = path ?: delegate.traits.path)

        override suspend fun send(frame: ByteArray) {
            onSend()
            delegate.send(frame)
        }

        override suspend fun abort() = delegate.close()
    }

    private suspend fun TestScope.hub(
        admission: LinkAdmission = LinkAdmission.AcceptAll,
        stallBound: Duration = STALL_BOUND,
        endsWithItsLastPeer: Boolean = false,
        onDisplacement: (MeshDisplacement) -> Unit = {},
    ) = Hub(this, testMesh("hub", Random(1), endsWithItsLastPeer, onDisplacement = onDisplacement, stallBound = stallBound, admission = admission), stallBound)

    private fun TestScope.dispatcher() = StandardTestDispatcher(testScheduler)

    private fun test(body: suspend TestScope.() -> Unit): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) { body() }

    private companion object {
        val NEVER = CompletableDeferred<Unit>()
        val STALL_BOUND = 10.seconds
        val MARGIN = 1.seconds
    }
}
