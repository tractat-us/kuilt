@file:OptIn(ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.core.fabric

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.connectionPair
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * What a peer sent on a link that has opened waits for its links that are still opening (#4572): it may have had one of them first, and written
 * there. `docs/architecture/link-layer.md` has the rule. `MeshReplacedLinkTest` has the order that comes of it.
 */
class MeshOpeningLinkTest {
    private val a = PeerId("a")

    @Test
    fun onlyTheFramesWait(): TestResult = test {
        val hub = testMesh("hub")
        val got = got(hub)
        val (opens) = greeting(hub, LinkStanding.NEW, 0, 0x50)
        opens.open(1)
        hub.sendTo(a, byteArrayOf(9))
        assertAll(
            { assertEquals(emptyList(), got) },
            { assertEquals(setOf(hub.selfId, a), hub.peers.value) },
            { assertEquals(AddedLink.Live(a), opens.answer.getCompleted().getOrThrow()) },
        )
        assertEquals(9, opens.link.nextMeshPayload().single(), "a send goes out meanwhile")
    }

    /** They have come from the peer, so whoever judges by [us.tractat.kuilt.core.Seam.arrivedFrom] hears of them at once. */
    @Test
    fun theFramesThatWaitCountAsArrived(): TestResult = test {
        val hub = testMesh("hub")
        val got = got(hub)
        val (opens, wasThere) = greeting(hub, LinkStanding.NEW, 0, 0x50)
        opens.open()
        val counts = mutableListOf(hub.arrivedFrom(a))
        opens.send(1)
        counts += hub.arrivedFrom(a)
        opens.send(2)
        counts += hub.arrivedFrom(a)
        val waited = got.toList()
        wasThere.link.close()
        runCurrent()
        counts += hub.arrivedFrom(a)
        val oneFrame = checkNotNull(counts[1])
        assertAll(
            { assertEquals(emptyList(), waited, "rig: they wait") },
            { assertTrue(oneFrame > 0) },
            { assertEquals(listOf<Long?>(0, oneFrame, 2 * oneFrame, 2 * oneFrame), counts) },
            { assertEquals(listOf(1, 2), got) },
        )
    }

    @Test
    fun theyWaitForTwoSecondsAtMost(): TestResult = test {
        val got = mutableListOf<Int>()
        val hub = testMesh("hub")
        backgroundScope.launch { hub.incoming.collect { got += it.toByteArray().single().toInt() } }
        val (opens) = greeting(hub, LinkStanding.NEW, 0, 0x50)
        opens.open(1, 2)
        advanceTimeBy(2.seconds)
        val before = got.toList()
        runCurrent()
        assertAll(
            { assertEquals(emptyList(), before) },
            { assertEquals(listOf(1, 2), got) },
        )
    }

    /** What is left of the late run: the link was more than two seconds behind. Its frames come as one run, and the rest stays in order. */
    @Test
    fun framesOfALinkThatOpensLaterThanThatComeLate(): TestResult = test {
        val hub = testMesh("hub", Always(meshNonce(0x60)))
        val got = got(hub)
        val (loser, winner) = greeting(hub, LinkStanding.NEW, 0x50, 0)
        winner.open(2)
        advanceTimeBy(2.seconds + 1.milliseconds)
        loser.open(0, 1)
        winner.send(3)
        loser.leave()
        assertEquals(listOf(2, 0, 1, 3), got)
    }

    @Test
    fun aLinkThatFailsToOpenEndsTheWaitAtOnce(): TestResult = test {
        val hub = testMesh("hub")
        val got = got(hub)
        val (opens, fails) = greeting(hub, LinkStanding.NEW, 0, 0x50)
        opens.open(1)
        fails.link.close()
        runCurrent()
        assertAll(
            { assertTrue(fails.answer.getCompleted().isFailure, "rig: it failed") },
            { assertEquals(listOf(1), got) },
        )
    }

    /** Whoever dials gives up on it. */
    @Test
    fun aDialThatIsCancelledEndsTheWaitAtOnce(): TestResult = test {
        val hub = testMesh("hub")
        val got = got(hub)
        val (opens, givenUp) = greeting(hub, LinkStanding.NEW, 0, 0x50)
        opens.open(1)
        givenUp.answer.cancel()
        runCurrent()
        assertEquals(listOf(1), got)
    }

    /** Later than the first frame, that is. A peer that dials again and again could hold its own frames back for ever otherwise. */
    @Test
    fun aLinkThatBeginsToOpenLaterAddsNoWait(): TestResult = test {
        val hub = testMesh("hub")
        val got = got(hub)
        val (opens, wasThere) = greeting(hub, LinkStanding.NEW, 0, 0x50)
        opens.open(1)
        greeting(hub, TRUSTING, 0x51)
        opens.send(2)
        wasThere.link.close()
        runCurrent()
        assertEquals(listOf(1, 2), got)
    }

    /**
     * The far end had the first link, then the later one, then the winner, and wrote one frame on each. This end's `Open` on the later one went out when it had the
     * winner already, and the far end's says that it trusts the first. So all three have number 1, and the nonces decide.
     */
    @Test
    fun aLinkThatBeginsToOpenAfterTheWinnerCanHoldOlderFrames(): TestResult = test {
        val hub = testMesh("hub", Always(meshNonce(0x60)))
        val got = got(hub)
        val (first, winner) = greeting(hub, LinkStanding.NEW, 0x52, 0x50)
        winner.open()
        val (later) = greeting(hub, TRUSTING, 0x51)
        first.open(0)
        first.leave()
        winner.send(2)
        later.open(1)
        later.leave()
        assertEquals(listOf(0, 1, 2), got)
    }

    /** The wait of an earlier winner is over. That of a later one is its own, and goes on. */
    @Test
    fun theWaitOfOneLinkEndsNoOther(): TestResult = test {
        val hub = testMesh("hub", Always(meshNonce(0x60)))
        val got = got(hub)
        val (oldest, earlier, newest) = greeting(hub, LinkStanding.NEW, 0x52, 0x51, 0x50)
        earlier.open(1)
        advanceTimeBy(1_500.milliseconds)
        newest.open(3)
        advanceTimeBy(700.milliseconds)
        earlier.leave()
        oldest.open(2)
        oldest.leave()
        assertEquals(listOf(1, 2, 3), got, "1 had waited for 2 s, and 3 had not")
    }

    /** The link that lost waits for an older one too, and the newest one's frames wait behind it. They still wait for 2 s and not for both waits. */
    @Test
    fun theWaitsOfTwoLinksDoNotAddUp(): TestResult = test {
        val hub = testMesh("hub", Always(meshNonce(0x60)))
        val got = got(hub)
        val (_, loser, winner) = greeting(hub, LinkStanding.NEW, 0x52, 0x51, 0x50)
        winner.open(2)
        advanceTimeBy(1_500.milliseconds)
        loser.open(1)
        loser.leave()
        advanceTimeBy(500.milliseconds)
        val before = got.toList()
        runCurrent()
        assertAll(
            { assertEquals(emptyList(), before) },
            { assertEquals(listOf(1, 2), got) },
        )
    }

    /** Our own admission of the second link takes its time. The far end can have written nothing there. */
    @Test
    fun aLinkThatOurOwnAdmissionHoldsUpAddsNoWait(): TestResult = test {
        var asked = 0
        val hub = testMesh("hub", admission = LinkAdmission { _, _ -> if (asked++ == 0) delay(1.seconds); true })
        val got = got(hub)
        greeting(hub, LinkStanding.NEW, 0x50)
        val (opens) = greeting(hub, LinkStanding.NEW, 0)
        opens.open(1)
        assertEquals(listOf(1), got)
    }

    /** Sixteen are waited for. The seventeenth goes as one does that takes longer than 2 s. */
    @Test
    fun noMoreThanSixteenLinksAreWaitedFor(): TestResult = test {
        val hub = testMesh("hub")
        val got = got(hub)
        val links = greeting(hub, LinkStanding.NEW, *IntArray(18) { 0x50 + it })
        val opens = links.first()
        val waitedFor = links.drop(1).take(16)
        opens.open(1)
        waitedFor.dropLast(1).forEach { it.link.close() }
        runCurrent()
        val before = got.toList()
        waitedFor.last().link.close()
        runCurrent()
        assertAll(
            { assertEquals(emptyList(), before, "the sixteenth is waited for") },
            { assertEquals(listOf(1), got, "and the seventeenth is not") },
        )
    }

    /** The places are the peer's, and not those of each of its links. */
    @Test
    fun theSixteenAreForAllOfThePeersLinksTogether(): TestResult = test {
        val hub = testMesh("hub", Always(meshNonce(0x60)))
        val got = got(hub)
        val links = greeting(hub, LinkStanding.NEW, *IntArray(12) { 0x5b - it })
        val (newest, earlier) = links.reversed()
        earlier.open(1)
        advanceTimeBy(1.seconds)
        newest.open(2)
        advanceTimeBy(1.seconds)
        runCurrent()
        val first = got.toList()
        earlier.leave()
        // Six places were left for the newest one's ten.
        links.take(6).forEach { it.link.close() }
        runCurrent()
        assertAll(
            { assertEquals(listOf(1), first) },
            { assertEquals(listOf(1, 2), got) },
        )
    }

    @Test
    fun nobodyElsesFramesWait(): TestResult = test {
        val hub = testMesh("hub")
        val got = got(hub)
        greeting(hub, LinkStanding.NEW, 0, 0x50)
        val (other) = greeting(hub, LinkStanding.NEW, 0, peer = PeerId("b"))
        other.open(1)
        assertEquals(listOf(1), got)
    }

    /** What it had sent before it was lost is still to come, and so is what may be older. */
    @Test
    fun theFramesOfALinkThatIsLostMeanwhileWaitAsWell(): TestResult = test {
        val hub = testMesh("hub")
        val got = got(hub)
        val (opens) = greeting(hub, LinkStanding.NEW, 0, 0x50)
        opens.open(1)
        opens.link.close()
        runCurrent()
        val before = got.toList()
        advanceTimeBy(2.seconds)
        runCurrent()
        assertAll(
            { assertEquals(setOf(hub.selfId), hub.peers.value) },
            { assertEquals(emptyList(), before) },
            { assertEquals(listOf(1), got) },
        )
    }

    /** The mesh's coroutines run at once here, and not when the test pauses. So a frame that is let go a step too early is with the app first. */
    @Test
    fun noFrameSlipsThroughWhileTheOlderLinkTakesItsPlace(): TestResult = test {
        val hub = testMesh("hub", Always(meshNonce(0x60)), context = UnconfinedTestDispatcher(testScheduler))
        val got = got(hub)
        val (loser, winner) = greeting(hub, LinkStanding.NEW, 0x50, 0)
        winner.open(1)
        loser.open(0)
        loser.leave()
        assertEquals(listOf(0, 1), got)
    }

    /** The link that had them wait has come and gone, and another is in use. A link that opens in between still waits for one that is older. */
    @Test
    fun twoLinksThatOpenAfterTheWinnerStandInTheOrderOfTheirRanks(): TestResult = test {
        val hub = testMesh("hub", Always(meshNonce(0x60)))
        val got = got(hub)
        val (oldest, older, replaced, live) = greeting(hub, LinkStanding.NEW, 0x53, 0x52, 0x51, 0x50)
        replaced.open()
        live.open(2)
        replaced.leave()
        older.open(1)
        oldest.open(0)
        listOf(older, oldest).forEach { it.leave() }
        assertEquals(listOf(0, 1, 2), got)
    }

    /** Nothing is held, so there is nothing to wait for. */
    @Test
    fun aPeerMeshWhoseLastPeerHasLeftDoesNotWait(): TestResult = test {
        val mesh = testMesh("mesh", endsWithItsLastPeer = true)
        got(mesh)
        val (opens) = greeting(mesh, LinkStanding.NEW, 0, 0x50)
        opens.open()
        opens.link.close()
        runCurrent()
        assertIs<SeamState.Torn>(mesh.state.value)
    }

    /**
     * The hold is full within a moment, and the bound on a stall is shorter than the wait. The far end is told of progress all the same, so it keeps
     * this one, and everything arrives.
     */
    @Test
    fun aPeerWhoseFramesWaitIsNotTakenForOneThatHasStopped(): TestResult = test {
        val limits = MeshLimits(stallBound = 1.seconds, orderingHoldCapacity = 2)
        val hub = testMesh("hub", limits = limits)
        val events = mutableListOf<MeshEvent>()
        val far = testMesh("a", limits = limits, onEvent = { events += it })
        val got = got(hub)
        greeting(hub, LinkStanding.NEW, 0x50)
        val (mine, theirs) = connectionPair()
        backgroundScope.launch { hub.addLink(mine) }
        far.addLink(theirs)
        backgroundScope.launch { repeat(40) { far.broadcast(byteArrayOf(it.toByte())) } }
        advanceTimeBy(1_900.milliseconds)
        val before = got.toList()
        advanceTimeBy(1.seconds)
        assertAll(
            { assertEquals(emptyList(), before) },
            { assertEquals((0 until 40).toList(), got) },
            { assertEquals(emptyList(), events) },
            { assertEquals(setOf(far.selfId, hub.selfId), far.peers.value) },
        )
    }

    /** The far end drops a link that shows it nothing for a second, and this end's bound is ten. */
    @Test
    fun aPeerWithAShorterBoundIsToldInTimeToo(): TestResult = test { keepsAPeer(ours = 10.seconds, itsOwn = 1.seconds) }

    /** A third of our own bound is less than what a hold takes otherwise. */
    @Test
    fun aPeerIsToldInTimeIfBothBoundsAreShort(): TestResult = test { keepsAPeer(ours = 300.milliseconds, itsOwn = 300.milliseconds) }

    /** The hold fills while an older link is still first, and that one goes a moment later. What is first then is a link that opens. */
    @Test
    fun theHoldFillsBehindAnOldLinkThatGoesAMomentLater(): TestResult = test {
        val hub = testMesh("hub")
        val events = mutableListOf<MeshEvent>()
        val far = testMesh("a", limits = MeshLimits(stallBound = 1.seconds), onEvent = { events += it })
        var count = 0
        backgroundScope.launch { hub.incoming.collect { count++ } }
        val (oldHere, oldThere) = connectionPair()
        backgroundScope.launch { hub.addLink(Slow(oldHere, 150.milliseconds)) }
        far.addLink(oldThere)
        far.broadcast(byteArrayOf(1))
        delay(1.seconds)
        greeting(hub, TRUSTING, 0x50)
        val (newHere, newThere) = connectionPair()
        backgroundScope.launch { hub.addLink(newHere) }
        backgroundScope.launch { repeat(3_000) { far.broadcast(ByteArray(1_000)) } }
        far.addLink(newThere, redialOf = hub.selfId)
        delay(8.seconds)
        assertAll(
            { assertEquals(emptyList(), events.filter { it !is MeshDisplacement }) },
            { assertEquals(3_001, count) },
        )
    }

    /** What arrives comes [oneWay] later. */
    private class Slow(private val base: Connection, private val oneWay: Duration) : Connection by base {
        override val incoming: Flow<ByteArray> = channelFlow {
            base.incoming.collect { frame ->
                launch {
                    delay(oneWay)
                    send(frame)
                }
            }
        }
    }

    /** It has much to send, and its frames wait for the full 2 s. */
    private suspend fun TestScope.keepsAPeer(ours: Duration, itsOwn: Duration) {
        val hub = testMesh("hub", limits = MeshLimits(stallBound = ours, orderingHoldCapacity = 2))
        val events = mutableListOf<MeshEvent>()
        val far = testMesh("a", limits = MeshLimits(stallBound = itsOwn), onEvent = { events += it })
        var count = 0
        backgroundScope.launch { hub.incoming.collect { count++ } }
        greeting(hub, LinkStanding.NEW, 0x50)
        val (mine, theirs) = connectionPair()
        backgroundScope.launch { hub.addLink(mine) }
        far.addLink(theirs)
        backgroundScope.launch { repeat(600) { far.broadcast(ByteArray(1_000) { _ -> it.toByte() }) } }
        advanceTimeBy(4.seconds)
        assertAll(
            { assertEquals(emptyList(), events) },
            { assertEquals(600, count) },
        )
    }

    private fun test(body: suspend TestScope.() -> Unit): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) { body() }
}
