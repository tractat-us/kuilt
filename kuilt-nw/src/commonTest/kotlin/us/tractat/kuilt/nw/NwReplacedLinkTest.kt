@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class) // testScheduler drives every bound by hand

package us.tractat.kuilt.nw

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * What happens to a link the dedup has replaced when the links around it are lost, or when the two ends do not
 * agree on which link that is (#4368). Each test names the nonce of every link, which is what decides the dedup when
 * neither end has dropped the other since: the smaller one wins.
 */
class NwReplacedLinkTest {

    private companion object {
        val STALL_BOUND = 10.seconds
        val DRAIN_BOUND = 2.seconds
        val TICK = 1.milliseconds
        const val PIECE = NwSeam.MAX_WRITE_BYTES
    }

    /** Gives a device's links the [nonces] listed, in the order the links open. */
    private class Nonces(vararg nonces: Int) : Random() {
        private val left = nonces.iterator()
        override fun nextBits(bitCount: Int): Int = 0
        override fun nextBytes(array: ByteArray, fromIndex: Int, toIndex: Int): ByteArray =
            array.also { it.fill(left.next().toByte(), fromIndex, toIndex) }
    }

    private class Device(val name: String, val api: FakeNwApi, val seam: NwSeam) {
        val id: PeerId get() = seam.selfId
        val heard = mutableListOf<ByteArray>()
        /** The front of each message: a test marks its messages there. */
        fun saw(): List<String> = heard.map { it.decodeToString(0, minOf(it.size, 8)).trimEnd('.') }
    }

    private fun TestScope.device(radio: FakeNwRadio, name: String, nonces: IntArray, pathGrace: Duration = 10.seconds): Device {
        val api = FakeNwApi(radio, deviceId = name, serviceName = "svc-$name")
        val scope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        val seam = NwSeam(
            PeerId("peer-$name"), api, scope, Nonces(*nonces),
            inboundSilenceProbe = Duration.ZERO, drainBound = DRAIN_BOUND, stallBound = STALL_BOUND, wovenPathGrace = pathGrace,
            nowMillis = { testScheduler.currentTime },
        )
        return Device(name, api, seam).also { device ->
            backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { seam.incoming.collect { device.heard += it.toByteArray() } }
        }
    }

    /** Two devices whose links to each other have the [nonces] listed. */
    private fun TestScope.pair(radio: FakeNwRadio, vararg nonces: Int, pathGrace: Duration = 10.seconds): Pair<Device, Device> =
        device(radio, "a", nonces, pathGrace) to device(radio, "c", nonces, pathGrace)

    /** Drain the current virtual instant. Never advances time. */
    private fun TestScope.pump() = repeat(40) { testScheduler.runCurrent() }

    private fun TestScope.advance(by: Duration) {
        testScheduler.advanceTimeBy(by)
        pump()
    }

    private suspend fun TestScope.link(radio: FakeNwRadio, from: Device, to: Device): Link =
        radio.connect(from.name, NwEndpoint(id = "ep-${to.name}", serviceName = "svc-${to.name}")).also { pump() }

    /** A link on which nothing [from] sends has arrived yet, not even its hello. It has heard [to]'s. */
    private suspend fun TestScope.heldLink(radio: FakeNwRadio, from: Device, to: Device): Link =
        radio.connect(from.name, NwEndpoint(id = "ep-${to.name}", serviceName = "svc-${to.name}"))
            .also { radio.holdSends(it.dialerConnectionId) }
            .also { pump() }

    private fun message(mark: String, size: Int = mark.length): ByteArray = mark.padEnd(size, '.').encodeToByteArray()

    // ── the ends disagree about which link was replaced ───────────────────────

    /**
     * A has lost L1 before it read C's hello there, so it never had C and has dropped nobody. C has not noticed. A dials
     * again and L2 loses at C: the two are equal but for the nonce, and L2's is larger. So C drains the link that A
     * lives on. Returns L2. If A had dropped C, its hello would say so and C would move (#4372).
     */
    private suspend fun TestScope.disagree(radio: FakeNwRadio, a: Device, c: Device): Link {
        val lost = radio.connect(a.name, NwEndpoint(id = "ep-c", serviceName = "svc-c"))
        radio.holdSends(lost.accepterConnectionId)
        pump()
        c.api.dropCloseEvents = true
        c.api.reportsCloseStates = false
        radio.disconnect(a.name, lost.dialerConnectionId)
        pump()
        val live = link(radio, a, c)
        c.api.dropCloseEvents = false
        c.api.reportsCloseStates = true
        assertEquals(setOf(a.id, c.id), a.seam.peers.value, "rig: A is on the new link")
        assertTrue(radio.isLive(live.dialerConnectionId), "rig")
        return live
    }

    /** Whole messages on a link we have retired say that its far end has not. They must not keep it. */
    @Test
    fun aRetiredLinkIsClosedThoughItsFarEndGoesOnTalking() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val radio = FakeNwRadio()
            val (a, c) = pair(radio, 50, 60)
            val live = disagree(radio, a, c)
            backgroundScope.launch {
                while (true) {
                    runCatchingCancellable { a.seam.sendTo(c.id, message("beat")) }
                    delay(DRAIN_BOUND / 2)
                }
            }
            advance(DRAIN_BOUND - TICK)
            val justBefore = radio.isLive(live.dialerConnectionId)
            val beats = c.heard.size
            advance(TICK)

            assertAll(
                { assertTrue(justBefore) },
                { assertEquals(2, beats, "rig: C heard A on that link") },
                { assertFalse(radio.isLive(live.dialerConnectionId)) },
                { assertEquals(setOf(a.id), a.seam.peers.value, "so A knows to dial again") },
            )
        }

    /** The far end may be finishing the frame it was on when it retired the link. It never begins another after that. */
    @Test
    fun aRetiredLinkIsKeptForTheOneFrameItsFarEndIsPartWayThrough() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val radio = FakeNwRadio()
            val (a, c) = pair(radio, 50, 60)
            val live = disagree(radio, a, c)
            var pieces = 0
            a.api.beforeSend = { _, _ -> if (pieces++ > 0) delay(STALL_BOUND - TICK) }
            repeat(2) { a.seam.sendTo(c.id, message("large$it", PIECE * 3)) }

            // Four pieces to a frame, and only the very first goes with no wait.
            advance((STALL_BOUND - TICK) * 3)
            val first = c.saw()
            val keptForIt = radio.isLive(live.dialerConnectionId)
            advance(DRAIN_BOUND)

            assertAll(
                { assertEquals(listOf("large0"), first) },
                { assertTrue(keptForIt) },
                { assertFalse(radio.isLive(live.dialerConnectionId)) },
                { assertEquals(listOf("large0"), c.saw()) },
            )
        }

    /** The far end stops part-way through its frame. Nothing moves, so the link is not kept for it. */
    @Test
    fun aRetiredLinkWhoseFarEndStopsPartWayIsClosedAtTheStallBound() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val radio = FakeNwRadio()
            // A longer grace than the stall bound, or A would give the link up for its path just then.
            val (a, c) = pair(radio, 50, 60, pathGrace = STALL_BOUND * 9)
            val live = disagree(radio, a, c)
            var pieces = 0
            a.api.beforeSend = { on, _ -> if (on == live.dialerConnectionId && ++pieces == 3) delay(STALL_BOUND * 9) }
            a.api.emitConnectionViability(live.dialerConnectionId, viable = false) // or A's own stall timer would close it
            a.seam.sendTo(c.id, message("large", PIECE * 3))
            advance(STALL_BOUND - TICK)
            val kept = radio.isLive(live.dialerConnectionId)
            advance(DRAIN_BOUND + TICK)

            assertAll(
                { assertEquals(3, pieces, "rig: two pieces of four came") },
                { assertTrue(kept) },
                { assertFalse(radio.isLive(live.dialerConnectionId)) },
            )
        }

    // ── the link that won is lost while an older one is still draining ────────

    /** The next link's nonce says nothing about the older one's, because the peer was gone in between. */
    @Test
    fun aLinkOpenedAfterThePeerWasLostWaitsForAnOlderOneWhateverItsNonce() = theWinnerIsLost(third = 60)

    @Test
    fun aLinkOpenedAfterThePeerWasLostWaitsForAnOlderOneWithALargerNonce() = theWinnerIsLost(third = 30)

    private fun theWinnerIsLost(third: Int) = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val radio = FakeNwRadio()
        val (a, c) = pair(radio, 50, 40, third)
        val oldest = link(radio, a, c)
        radio.holdSends(oldest.dialerConnectionId)
        radio.holdSends(oldest.accepterConnectionId)
        a.seam.sendTo(c.id, message("m0"))
        pump()
        val winner = link(radio, a, c)
        radio.disconnect(a.name, winner.dialerConnectionId)
        pump()
        val lost = c.seam.peers.value
        link(radio, a, c)
        a.seam.sendTo(c.id, message("m1"))
        pump()
        val early = c.saw()
        radio.releaseSends(oldest.dialerConnectionId)
        pump()

        assertEquals(setOf(c.id), lost, "rig")
        assertAll(
            { assertEquals(emptyList(), early, "m0 is still on its way on the oldest link") },
            { assertEquals(listOf("m0", "m1"), c.saw()) },
        )
    }

    /** What came on the new link goes on waiting for the oldest when the new link is replaced in its turn. */
    @Test
    fun aLinkOpenedAfterThePeerWasLostStillWaitsForAnOlderOneOnceItIsReplaced() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val radio = FakeNwRadio()
            val (a, c) = pair(radio, 50, 40, 60, 30)
            val oldest = link(radio, a, c)
            radio.holdSends(oldest.dialerConnectionId)
            radio.holdSends(oldest.accepterConnectionId)
            a.seam.sendTo(c.id, message("m0"))
            pump()
            val winner = link(radio, a, c)
            radio.disconnect(a.name, winner.dialerConnectionId)
            pump()
            val next = link(radio, a, c)
            radio.holdSends(next.accepterConnectionId) // or C's goodbye would have A close it
            a.seam.sendTo(c.id, message("m1"))
            pump()
            radio.holdSends(next.dialerConnectionId)
            a.seam.sendTo(c.id, message("m2")) // on its way on the new link as that is replaced
            pump()
            link(radio, a, c)
            a.seam.sendTo(c.id, message("m3"))
            pump()
            radio.releaseSends(next.dialerConnectionId)
            pump()
            val early = c.saw()
            radio.releaseSends(oldest.dialerConnectionId)
            pump()

            assertAll(
                { assertEquals(emptyList(), early, "m0 is still on its way on the oldest link") },
                { assertEquals(listOf("m0", "m1", "m2", "m3"), c.saw()) },
            )
        }

    /** What came on a link that was then lost is older than anything on the links after it. */
    @Test
    fun whatALostLinkBroughtStaysAheadOfTheLinksAfterIt() = theLinksAfterALostOne(60, 30) { a, c, radio ->
        for (n in 2..3) {
            link(radio, a, c)
            a.seam.sendTo(c.id, message("m$n"))
            pump()
        }
    }

    /** The same, where C hears of the first link after it only when it already lives on the second. */
    @Test
    fun whatALostLinkBroughtStaysAheadOfOneThatNeverWon() = theLinksAfterALostOne(45, 30) { a, c, radio ->
        theFirstIsHeardOfLate(a, c, radio)
    }

    /** And the lost link counts though it brought nothing: it still says that the oldest one was used first. */
    @Test
    fun aLostLinkThatBroughtNothingStillSetsTheOldestApart() = theLinksAfterALostOne(60, 30, onTheLostLink = emptyList()) { a, c, radio ->
        theFirstIsHeardOfLate(a, c, radio)
    }

    private suspend fun TestScope.theFirstIsHeardOfLate(a: Device, c: Device, radio: FakeNwRadio) {
        val late = heldLink(radio, a, c)
        a.seam.sendTo(c.id, message("m2"))
        pump()
        link(radio, a, c)
        a.seam.sendTo(c.id, message("m3"))
        pump()
        radio.releaseSends(late.dialerConnectionId)
        pump()
    }

    /** C awaits the oldest link's tail when it loses the link after it, and holds what that brought. Then [later] sends m2 and m3. */
    private fun theLinksAfterALostOne(vararg nonces: Int, onTheLostLink: List<String> = listOf("m1"), later: suspend TestScope.(a: Device, c: Device, radio: FakeNwRadio) -> Unit) =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val radio = FakeNwRadio()
            val (a, c) = pair(radio, 50, 40, *nonces)
            val oldest = link(radio, a, c)
            radio.holdSends(oldest.dialerConnectionId)
            radio.holdSends(oldest.accepterConnectionId)
            a.seam.sendTo(c.id, message("m0"))
            pump()
            val lost = link(radio, a, c)
            onTheLostLink.forEach { a.seam.sendTo(c.id, message(it)) }
            pump()
            radio.disconnect(a.name, lost.dialerConnectionId)
            pump()
            later(a, c, radio)
            val early = c.saw()
            radio.releaseSends(oldest.dialerConnectionId)
            pump()

            assertAll(
                { assertEquals(emptyList(), early, "m0 is still on its way on the oldest link") },
                { assertEquals(listOf("m0") + onTheLostLink + listOf("m2", "m3"), c.saw()) },
            )
        }

    /**
     * C has retired a link that A has not heard from yet. The link they kept is lost, both drop the peer, and only
     * then does A read C's hello on the retired one. C still holds m1 for that link's tail, so if A took the link up
     * and sent m2 on it, C would deliver m2 first. A opened it before it dropped C, so A refuses it.
     */
    @Test
    fun aLinkOpenedBeforeThePeerWasLostIsNotTakenUpAfterwards() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val radio = FakeNwRadio()
            val (a, c) = pair(radio, 40, 50, 30)
            val kept = radio.connect(a.name, NwEndpoint(id = "ep-c", serviceName = "svc-c"))
            val retired = radio.connect(a.name, NwEndpoint(id = "ep-c", serviceName = "svc-c"))
            radio.holdSends(retired.accepterConnectionId)
            pump()
            a.seam.sendTo(c.id, message("m1"))
            pump()
            val held = c.saw()
            radio.disconnect(a.name, kept.dialerConnectionId)
            pump()
            val lost = a.seam.peers.value to c.seam.peers.value
            backgroundScope.launch {
                a.seam.peers.first { c.id in it }
                a.seam.sendTo(c.id, message("m2"))
            }
            radio.releaseSends(retired.accepterConnectionId)
            pump()
            val refused = !radio.isLive(retired.dialerConnectionId)
            link(radio, a, c)

            assertAll(
                { assertEquals(emptyList(), held, "rig: m1 waits for the retired link's tail") },
                { assertEquals(setOf(a.id) to setOf(c.id), lost, "rig: both have dropped the other") },
                { assertTrue(refused) },
                { assertEquals(listOf("m1", "m2"), c.saw()) },
            )
        }

    /** When A first hears of a link that opened before it lost C. */
    private enum class HeardOf { BeforeTheLoss, AfterItByItsOpening, AfterItByCsHello, AfterItAndAfterItsOwnEnd }

    @Test
    fun aPeerThatHasGoneDoesNotComeBackOnALinkHeardOfBefore() = aPeerThatHasGoneStaysGone(HeardOf.BeforeTheLoss)

    /** [NwApi.connectionStates] may stay empty, and then only the seam knows of the link. */
    @Test
    fun aPeerThatHasGoneDoesNotComeBackThoughTheBindingReportsNoStates() =
        aPeerThatHasGoneStaysGone(HeardOf.BeforeTheLoss, reportsStates = false)

    /** The opened events, the bytes and the closes arrive on flows of their own, so A may read of the loss first (#4492). */
    @Test
    fun aPeerThatHasGoneDoesNotComeBackOnALinkHeardOfAfterwards() = aPeerThatHasGoneStaysGone(HeardOf.AfterItByItsOpening)

    @Test
    fun aPeerThatHasGoneDoesNotComeBackOnALinkWhoseHelloIsTheFirstAHearsOfIt() = aPeerThatHasGoneStaysGone(HeardOf.AfterItByCsHello)

    /** The second link too has ended when A reads the hello from it. */
    @Test
    fun aPeerThatHasGoneDoesNotComeBackOnALinkThatHasEndedToo() = aPeerThatHasGoneStaysGone(HeardOf.AfterItAndAfterItsOwnEnd)

    /**
     * Two links, and A lives on the first. C goes: the first link ends, A reads C's hello on the second, and that ends
     * too. An app must see C leave once, and not come back for a moment.
     */
    private fun aPeerThatHasGoneStaysGone(heardOf: HeardOf, reportsStates: Boolean = true) =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val radio = FakeNwRadio()
            val (a, c) = pair(radio, 40, 50)
            a.api.reportsCloseStates = reportsStates
            val first = link(radio, a, c)
            if (heardOf != HeardOf.BeforeTheLoss) a.api.holdOpened = { true }
            val second = radio.connect(a.name, NwEndpoint(id = "ep-c", serviceName = "svc-c"))
            radio.holdSends(second.accepterConnectionId)
            pump()
            val rosters = mutableListOf<Set<PeerId>>()
            backgroundScope.launch { a.seam.peers.collect { rosters += it } }
            pump()
            radio.disconnect(c.name, first.accepterConnectionId)
            if (heardOf == HeardOf.AfterItAndAfterItsOwnEnd) {
                a.api.dropCloseEvents = true // the state says that it has ended, and the hello is ahead of the event
                radio.releaseSends(second.accepterConnectionId)
                radio.disconnect(c.name, second.accepterConnectionId)
            }
            pump()
            if (heardOf == HeardOf.AfterItByItsOpening) a.api.releaseOpened()
            pump()
            radio.releaseSends(second.accepterConnectionId)
            pump()
            val taken = radio.isLive(second.dialerConnectionId)
            radio.disconnect(c.name, second.accepterConnectionId)
            pump()

            assertAll(
                { assertEquals(listOf(setOf(a.id, c.id), setOf(a.id)), rosters) },
                { assertFalse(taken, "the second link was opened before C was lost") },
            )
        }

    /** Nothing is kept of a link that has said whose it is, or has gone, however many peers have come and gone. */
    @Test
    fun nothingIsKeptOfTheOpenLinksOfPeersThatHaveGone() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val radio = FakeNwRadio()
            val a = device(radio, "a", IntArray(12) { 100 - it })
            val stays = device(radio, "s", intArrayOf(50))
            link(radio, a, stays)
            val visitors = List(5) { device(radio, "v$it", intArrayOf(50)) }
            val goes = heldHello(radio, a, device(radio, "x", intArrayOf(50)))
            val speaks = heldHello(radio, a, device(radio, "y", intArrayOf(50)))
            visitors.forEach { radio.disconnect(it.name, link(radio, a, it).accepterConnectionId) }
            pump()
            val whileTwoAreSilent = a.seam.lostPeersWithOpenLinks
            radio.disconnect("x", goes.accepterConnectionId)
            pump()
            val whileOneIsSilent = a.seam.lostPeersWithOpenLinks
            radio.releaseSends(speaks.accepterConnectionId)
            pump()

            assertAll(
                { assertEquals(setOf(a.id, stays.id, PeerId("peer-y")), a.seam.peers.value, "rig: the visitors have gone") },
                { assertEquals(visitors.size to visitors.size, whileTwoAreSilent to whileOneIsSilent, "rig: a silent link may be any visitor's") },
                { assertEquals(0, a.seam.lostPeersWithOpenLinks) },
            )
        }

    /** A link on which nothing [to] sends has arrived yet, not even its hello. */
    private suspend fun TestScope.heldHello(radio: FakeNwRadio, from: Device, to: Device): Link =
        radio.connect(from.name, NwEndpoint(id = "ep-${to.name}", serviceName = "svc-${to.name}"))
            .also { radio.holdSends(it.accepterConnectionId) }
            .also { pump() }

    /**
     * The control for [aPeerThatHasGoneStaysGone]: A hears of the second link only after the loss, so it had not said hello there,
     * and C cannot have retired that link or be waiting for its tail. Nothing is held, and so nothing can be overtaken.
     */
    @Test
    fun aLinkWeHaveNotHeardOfHoldsNothingUp() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val radio = FakeNwRadio()
            val (a, c) = pair(radio, 40, 50, 30)
            val kept = link(radio, a, c)
            a.api.holdOpened = { true }
            val unheard = radio.connect(a.name, NwEndpoint(id = "ep-c", serviceName = "svc-c"))
            radio.holdSends(unheard.accepterConnectionId)
            pump()
            a.seam.sendTo(c.id, message("m1"))
            pump()
            val atOnce = c.saw()
            radio.disconnect(a.name, kept.dialerConnectionId)
            pump()
            backgroundScope.launch {
                a.seam.peers.first { c.id in it }
                a.seam.sendTo(c.id, message("m2"))
            }
            a.api.releaseOpened()
            radio.releaseSends(unheard.accepterConnectionId)
            pump()
            link(radio, a, c)

            assertAll(
                { assertEquals(listOf("m1"), atOnce) },
                { assertEquals(listOf("m1", "m2"), c.saw()) },
            )
        }

    /** Held frames of two links are delivered in the order they were written, and they arrived in the other. */
    @Test
    fun heldFramesOfSeveralLinksAreDeliveredInTheOrderTheyWereWritten() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val radio = FakeNwRadio()
            val (a, c) = pair(radio, 50, 40, 30)
            val links = List(2) { n ->
                link(radio, a, c).also {
                    radio.holdSends(it.dialerConnectionId)
                    radio.holdSends(it.accepterConnectionId) // or C's goodbye would have A close the link over its tail
                    a.seam.sendTo(c.id, message("m$n"))
                    pump()
                }
            }
            link(radio, a, c)
            a.seam.sendTo(c.id, message("m2"))
            pump()
            radio.releaseSends(links[1].dialerConnectionId)
            pump()
            val early = c.saw()
            radio.releaseSends(links[0].dialerConnectionId)
            pump()

            assertAll(
                { assertEquals(emptyList(), early, "rig: m2 came, then m1, and both wait for m0") },
                { assertEquals(listOf("m0", "m1", "m2"), c.saw()) },
            )
        }

    /** C lives on L3 and waits for L2's tail when it first hears of L1, which A used before both. */
    @Test
    fun aLinkHeardOfLateGoesAheadOfTheOnesUsedAfterIt() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val radio = FakeNwRadio()
            val (a, c) = pair(radio, 50, 40, 30)
            val late = heldLink(radio, a, c)
            a.seam.sendTo(c.id, message("m0"))
            pump()
            val second = link(radio, a, c)
            radio.holdSends(second.dialerConnectionId)
            radio.holdSends(second.accepterConnectionId)
            a.seam.sendTo(c.id, message("m1"))
            pump()
            link(radio, a, c)
            a.seam.sendTo(c.id, message("m2"))
            pump()
            val before = c.saw()
            radio.releaseSends(late.dialerConnectionId)
            pump()
            val between = c.saw()
            radio.releaseSends(second.dialerConnectionId)
            pump()

            assertAll(
                { assertEquals(emptyList(), before, "rig: m2 waits for L2's tail") },
                { assertEquals(listOf("m0"), between) },
                { assertEquals(listOf("m0", "m1", "m2"), c.saw()) },
            )
        }

    /**
     * A used the links in the order 50, 45, 40, 20, 10. C reads A's goodbye on 40 while it still lives there, so it has no
     * tail to wait for when 20 replaces it. What 40 brought is held for 50, and goes behind 45, which C hears of last,
     * and ahead of what came on 20, which is replaced in its turn.
     */
    @Test
    fun aReplacedLinkWhoseGoodbyeIsInKeepsItsPlace() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val radio = FakeNwRadio()
            val (a, c) = pair(radio, 50, 45, 40, 20, 10)
            val oldest = link(radio, a, c)
            radio.holdSends(oldest.dialerConnectionId)
            radio.holdSends(oldest.accepterConnectionId)
            a.seam.sendTo(c.id, message("m0"))
            pump()
            val late = heldLink(radio, a, c)
            a.seam.sendTo(c.id, message("m1"))
            pump()
            link(radio, a, c)
            a.seam.sendTo(c.id, message("m2"))
            pump()
            val last = heldLink(radio, a, c)
            a.seam.sendTo(c.id, message("m3"))
            pump()
            for (held in listOf(last, late)) {
                radio.releaseSends(held.dialerConnectionId)
                pump()
            }
            link(radio, a, c)
            a.seam.sendTo(c.id, message("m4"))
            pump()
            val early = c.saw()
            radio.releaseSends(oldest.dialerConnectionId)
            pump()

            assertAll(
                { assertEquals(emptyList(), early, "rig: all wait for the oldest link") },
                { assertEquals(listOf("m0", "m1", "m2", "m3", "m4"), c.saw()) },
            )
        }

    /** L1 stops part-way through a frame, L2 replaces it, and L3 replaces L2 while L2 waits for L1. */
    @Test
    fun aFrameCutShortIsSentAgainThoughItsReplacementWasReplacedToo() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val radio = FakeNwRadio()
            val (a, c) = pair(radio, 50, 40, 30)
            val first = link(radio, a, c)
            var pieces = 0
            a.api.beforeSend = { on, _ -> if (on == first.dialerConnectionId && ++pieces == 2) awaitCancellation() }
            a.seam.sendTo(c.id, message("large", PIECE * 3))
            pump()
            repeat(2) { link(radio, a, c) }
            a.seam.sendTo(c.id, message("next"))
            pump()
            val early = c.saw()
            advance(STALL_BOUND)

            assertAll(
                { assertEquals(emptyList(), early, "rig") },
                { assertEquals(listOf("large", "next"), c.saw()) },
                { assertEquals(listOf(PIECE * 3, 4), c.heard.map { it.size }) },
            )
        }

    // ── who is refused ────────────────────────────────────────────────────────

    /** A replaced link that stalls says nothing about the peer, which is on another. Its next link is welcome. */
    @Test
    fun aPeerIsNotRefusedBecauseALinkItHasLeftStalled() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val radio = FakeNwRadio()
            val (a, c) = pair(radio, 50, 40, 30)
            val old = link(radio, a, c)
            a.api.beforeSend = { on, _ -> if (on == old.dialerConnectionId) awaitCancellation() }
            a.seam.sendTo(c.id, message("stuck"))
            pump()
            link(radio, a, c)
            advance(STALL_BOUND)
            val stalled = !radio.isLive(old.dialerConnectionId)

            val next = link(radio, c, a)
            a.seam.sendTo(c.id, message("hello"))
            pump()

            assertAll(
                { assertTrue(stalled, "rig") },
                { assertTrue(radio.isLive(next.dialerConnectionId)) },
                { assertEquals(setOf(a.id, c.id), a.seam.peers.value) },
                { assertEquals("hello", c.saw().last()) },
            )
        }

    /** The path is out for longer than the stall bound, and within the grace the app has set for that. */
    @Test
    fun aPeerWhosePathIsOutIsLeftToThePathGrace() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val radio = FakeNwRadio()
            val (a, c) = pair(radio, 50, pathGrace = STALL_BOUND * 6)
            val link = link(radio, a, c)
            var out = true
            a.api.beforeSend = { _, _ -> while (out) delay(TICK) }
            a.seam.sendTo(c.id, message("m"))
            // The seam hears that the path is out only when the write has been waiting for a while.
            advance(STALL_BOUND / 2)
            a.api.emitConnectionViability(link.dialerConnectionId, viable = false)
            advance(STALL_BOUND * 3)
            val duringTheOutage = a.seam.peers.value
            a.api.emitConnectionViability(link.dialerConnectionId, viable = true)
            advance(STALL_BOUND / 2 - TICK * 2)
            val justAfter = a.seam.peers.value
            out = false
            advance(TICK)

            assertAll(
                { assertEquals(setOf(a.id, c.id), duringTheOutage) },
                { assertEquals(setOf(a.id, c.id), justAfter, "it has the rest of its stall bound once the path is back") },
                { assertEquals(listOf("m"), c.saw()) },
                { assertTrue(radio.isLive(link.dialerConnectionId)) },
            )
        }

    /**
     * The path goes out for a while and comes back, over and over, and each outage is too short for the grace. Only the
     * time with a working path counts, and it adds up. The peer may return at once: the outages may be all that is wrong.
     */
    @Test
    fun aPeerThatTakesNothingOnAFlappingPathIsLetGoAndNotRefused() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val radio = FakeNwRadio()
            val (a, c) = pair(radio, 50, 40)
            val link = link(radio, a, c)
            a.api.beforeSend = { on, _ -> if (on == link.dialerConnectionId) awaitCancellation() }
            a.seam.sendTo(c.id, message("m"))
            flap(a, link)
            advance(STALL_BOUND / 2 - TICK)
            val before = a.seam.peers.value
            advance(TICK)
            val after = a.seam.peers.value
            link(radio, c, a)

            assertAll(
                { assertEquals(setOf(a.id, c.id), before, "half a bound with a path, an outage, and not quite the other half") },
                { assertEquals(setOf(a.id), after) },
                { assertEquals(setOf(a.id, c.id), a.seam.peers.value, "it is back") },
            )
        }

    /**
     * C says hello on every link and reads nothing after it, and each link loses its path for a while. One let-go may be
     * the outage's fault. A second one soon after is not, or C would come and go for ever.
     */
    @Test
    fun aPeerLetGoTwiceOnAFlappingPathIsRefused() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val radio = FakeNwRadio()
            val (a, c) = pair(radio, 60, 50, 40, 30, 20)
            a.takesOnlyHellos()
            val letGo = List(2) { letGoOnAFlappingPath(radio, a, c) }
            link(radio, c, a)
            val refused = a.seam.peers.value
            advance(STALL_BOUND)
            val third = letGoOnAFlappingPath(radio, a, c)
            advance(STALL_BOUND)
            link(radio, c, a)
            val refusedForLonger = a.seam.peers.value

            assertAll(
                { assertEquals(List(2) { setOf(a.id) }, letGo, "rig: it came back after the first, and was let go again") },
                { assertEquals(setOf(a.id), refused) },
                { assertEquals(setOf(a.id), third, "rig: it came back when the back-off was over") },
                { assertEquals(setOf(a.id), refusedForLonger, "and the next back-off is twice as long") },
            )
        }

    /** Two let-gos far apart say nothing about each other. */
    @Test
    fun aPeerLetGoAgainMuchLaterIsNotRefused() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val radio = FakeNwRadio()
            val (a, c) = pair(radio, 60, 50, 40)
            a.takesOnlyHellos()
            letGoOnAFlappingPath(radio, a, c)
            advance(NwSeam.MAX_STALL_BACK_OFF)
            letGoOnAFlappingPath(radio, a, c)
            link(radio, c, a)

            assertEquals(setOf(a.id, c.id), a.seam.peers.value)
        }

    /**
     * A phone that is reading, and walks about. Every way a link can go except a stall comes soon after a let-go: the path
     * goes out part-way through a write that is then taken, a new link replaces the old one, and an outage outlasts the
     * grace. None of them counts against it.
     */
    @Test
    fun aHealthyPeerWhoseLinkMovesIsNotRefused() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val radio = FakeNwRadio()
            val (a, c) = pair(radio, 60, 50, 40, 30)
            a.takesOnlyHellos()
            letGoOnAFlappingPath(radio, a, c)
            val second = link(radio, c, a)
            repeat(3) {
                a.api.beforeSend = { _, _ -> delay(STALL_BOUND * 0.8) } // of which half has no path
                a.seam.sendTo(c.id, message("s$it"))
                a.api.emitConnectionViability(second.accepterConnectionId, viable = false)
                advance(STALL_BOUND * 0.4)
                a.api.emitConnectionViability(second.accepterConnectionId, viable = true)
                advance(STALL_BOUND * 0.4)
            }
            a.api.beforeSend = null
            val third = link(radio, c, a)
            a.api.emitConnectionViability(third.accepterConnectionId, viable = false)
            advance(STALL_BOUND) // the path grace
            val lost = a.seam.peers.value
            link(radio, c, a)

            assertAll(
                { assertEquals(listOf("s0", "s1", "s2"), c.saw()) },
                { assertEquals(setOf(a.id), lost, "rig: the outage outlasted the grace") },
                { assertEquals(setOf(a.id, c.id), a.seam.peers.value) },
            )
        }

    /** Every link takes one write, the hello, and no more. */
    private fun Device.takesOnlyHellos() {
        val greeted = mutableSetOf<NwConnectionId>()
        api.beforeSend = { on, _ -> if (!greeted.add(on)) awaitCancellation() }
    }

    /** C dials, a message to it sticks, and the path goes out for a while. Returns who is there once the clock has run out. */
    private suspend fun TestScope.letGoOnAFlappingPath(radio: FakeNwRadio, a: Device, c: Device): Set<PeerId> {
        val link = link(radio, c, a)
        assertEquals(setOf(a.id, c.id), a.seam.peers.value, "rig: it was let in")
        a.seam.sendTo(c.id, message("m"))
        advance(STALL_BOUND / 2)
        a.api.emitConnectionViability(link.accepterConnectionId, viable = false)
        advance(STALL_BOUND / 2)
        a.api.emitConnectionViability(link.accepterConnectionId, viable = true)
        advance(STALL_BOUND / 2)
        return a.seam.peers.value
    }

    /** The hello is timed in the same way, and one of the seam's loops waits for it. */
    @Test
    fun aHelloThatIsNotTakenOnAFlappingPathEndsTheLink() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val radio = FakeNwRadio()
            val (a, c) = pair(radio, 50, 40)
            a.api.beforeSend = { _, _ -> awaitCancellation() }
            val link = link(radio, a, c)
            flap(a, link)
            advance(STALL_BOUND / 2 - TICK)
            val before = radio.isLive(link.dialerConnectionId)
            advance(TICK)

            assertAll(
                { assertTrue(before) },
                { assertFalse(radio.isLive(link.dialerConnectionId)) },
            )
        }

    /** Half a stall bound with a path, half without, and then it is back. */
    private suspend fun TestScope.flap(device: Device, link: Link) {
        advance(STALL_BOUND / 2)
        device.api.emitConnectionViability(link.dialerConnectionId, viable = false)
        advance(STALL_BOUND / 2)
        device.api.emitConnectionViability(link.dialerConnectionId, viable = true)
        pump()
    }

    /** And if the path does not come back, the grace ends the link, and the peer may return at once. */
    @Test
    fun aPeerLostToAPathOutageIsNotRefused() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val radio = FakeNwRadio()
            val grace = STALL_BOUND * 2
            val (a, c) = pair(radio, 50, 40, pathGrace = grace)
            val link = link(radio, a, c)
            a.api.beforeSend = { on, _ -> if (on == link.dialerConnectionId) awaitCancellation() }
            a.api.emitConnectionViability(link.dialerConnectionId, viable = false)
            a.seam.sendTo(c.id, message("m"))
            advance(grace - TICK)
            val before = a.seam.peers.value
            advance(TICK)
            val after = a.seam.peers.value
            link(radio, c, a)

            assertAll(
                { assertEquals(setOf(a.id, c.id), before) },
                { assertEquals(setOf(a.id), after) },
                { assertEquals(setOf(a.id, c.id), a.seam.peers.value) },
            )
        }

    /** A path that is back is no excuse: a peer that then takes nothing for the stall bound has stopped reading. */
    @Test
    fun aPeerThatStaysStuckOnceItsPathIsBackHasStalled() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val radio = FakeNwRadio()
            val (a, c) = pair(radio, 50, 40, pathGrace = STALL_BOUND * 6)
            val link = link(radio, a, c)
            a.api.beforeSend = { _, _ -> awaitCancellation() }
            a.api.emitConnectionViability(link.dialerConnectionId, viable = false)
            a.seam.sendTo(c.id, message("m"))
            advance(STALL_BOUND * 2)
            a.api.emitConnectionViability(link.dialerConnectionId, viable = true)
            advance(STALL_BOUND)
            val gone = a.seam.peers.value
            a.api.beforeSend = null
            link(radio, c, a)

            assertAll(
                { assertEquals(setOf(a.id), gone) },
                { assertEquals(setOf(a.id), a.seam.peers.value, "and it is refused for a while") },
            )
        }
}
