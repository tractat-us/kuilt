@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class) // testScheduler drives every bound by hand

package us.tractat.kuilt.nw

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Which of two links a pair keeps when only one end knows that the older one is dead (#4372). The rule and why it
 * works are in `docs/architecture/nw-rejoin.md`.
 *
 * Each test names the nonce of every link, because the smaller nonce decides between links that are otherwise equal.
 */
class NwDeadLinkChoiceTest {

    private companion object {
        val DRAIN_BOUND = 2.seconds
        val LONG_AFTER = 5.minutes
        const val MOST_ROUNDS = 12

        /** How often a pair has lost each other before one of them starts again. */
        const val PAST = 3
    }

    /** Gives a device's links the [nonces] listed, in the order the links open. */
    private class Nonces(vararg nonces: Int) : Random() {
        private val left = nonces.iterator()
        override fun nextBits(bitCount: Int): Int = 0
        override fun nextBytes(array: ByteArray, fromIndex: Int, toIndex: Int): ByteArray =
            array.also { it.fill(left.next().toByte(), fromIndex, toIndex) }
    }

    /** One run of one peer's seam. A peer that starts again is a new [Device] with the same [id]. */
    private class Device(val name: String, val api: FakeNwApi, val scope: CoroutineScope, val seam: NwSeam) {
        val id: PeerId get() = seam.selfId
        val saw = mutableListOf<String>()
        val rosters = mutableListOf<Set<PeerId>>()
    }

    private fun TestScope.device(radio: FakeNwRadio, name: String, nonces: Random, peer: String = name): Device {
        val api = FakeNwApi(radio, deviceId = name, serviceName = "svc-$name")
        val scope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        val seam = NwSeam(
            PeerId("peer-$peer"), api, scope, nonces,
            inboundSilenceProbe = Duration.ZERO, drainBound = DRAIN_BOUND, nowMillis = { testScheduler.currentTime },
        )
        return Device(name, api, scope, seam).also { device ->
            backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { seam.incoming.collect { device.saw += it.toByteArray().decodeToString() } }
            backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { seam.peers.collect { device.rosters += it } }
        }
    }

    /** Drain the current virtual instant. Never advances time. */
    private fun TestScope.pump() = repeat(40) { testScheduler.runCurrent() }

    private fun TestScope.advance(by: Duration) {
        testScheduler.advanceTimeBy(by)
        pump()
    }

    private suspend fun open(radio: FakeNwRadio, from: Device, to: Device): Link =
        radio.connect(from.name, NwEndpoint(id = "ep-${to.name}", serviceName = "svc-${to.name}"))

    private suspend fun TestScope.link(radio: FakeNwRadio, from: Device, to: Device): Link =
        open(radio, from, to).also { pump() }

    private suspend fun Device.say(to: Device, text: String) = seam.sendTo(to.id, text.encodeToByteArray())

    private fun apart(a: Device, c: Device) = c.id !in a.seam.peers.value || a.id !in c.seam.peers.value

    /** [awake] lets the link go, and [asleep] is not told. */
    private suspend fun TestScope.onlyOneEndLoses(radio: FakeNwRadio, link: Link, awake: Device, asleep: Device) {
        asleep.api.dropCloseEvents = true
        asleep.api.reportsCloseStates = false
        radio.disconnect(awake.name, checkNotNull(link.endOn(awake.name)))
        pump()
        asleep.api.dropCloseEvents = false
        asleep.api.reportsCloseStates = true
    }

    /**
     * [from] dials [to] whenever it does not have it, as `NwLoom` does. Returns how many of those links did not last:
     * how often the pair came and went before it settled.
     */
    private suspend fun TestScope.roundsToSettle(radio: FakeNwRadio, from: Device, to: Device): Int {
        repeat(MOST_ROUNDS) { round ->
            if (to.id !in from.seam.peers.value) link(radio, from, to)
            advance(DRAIN_BOUND * 2)
            if (!apart(from, to)) return round
        }
        return MOST_ROUNDS
    }

    /** Whether both ends have each other, can talk both ways, and still do so long after with no change to either roster. */
    private suspend fun TestScope.assertSettled(a: Device, c: Device) {
        val before = listOf(a.rosters.size, c.rosters.size)
        a.say(c, "settled-a")
        c.say(a, "settled-c")
        advance(LONG_AFTER)
        assertAll(
            { assertTrue(c.id in a.seam.peers.value, "a has c") },
            { assertTrue(a.id in c.seam.peers.value, "c has a") },
            { assertEquals("settled-a", c.saw.lastOrNull()) },
            { assertEquals("settled-c", a.saw.lastOrNull()) },
            { assertEquals(before, listOf(a.rosters.size, c.rosters.size), "neither roster changed again") },
        )
    }

    // ── the phone that wakes ──────────────────────────────────────────────────

    @Test
    fun aPhoneThatWakesHoldingADeadLinkWithTheSmallerNonceMovesAtOnce() = aPhoneWakes(old = 10, new = 60)

    @Test
    fun aPhoneThatWakesHoldingADeadLinkWithTheLargerNonceMovesAtOnce() = aPhoneWakes(old = 60, new = 10)

    private fun aPhoneWakes(old: Int, new: Int) = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val radio = FakeNwRadio()
        val nonces = intArrayOf(old, new) + IntArray(MOST_ROUNDS) { 70 + it }
        val a = device(radio, "a", Nonces(*nonces))
        val c = device(radio, "c", Nonces(*nonces))
        onlyOneEndLoses(radio, link(radio, a, c), awake = a, asleep = c)
        assertEquals(listOf(setOf(a.id), setOf(a.id, c.id)), listOf(a.seam.peers.value, c.seam.peers.value), "rig: only a has noticed")
        val phone = c.rosters.size

        assertEquals(0, roundsToSettle(radio, a, c), "links that did not last")
        assertEquals(phone, c.rosters.size, "the phone never saw a go")
        assertSettled(a, c)
    }

    /** What the phone still had queued goes out on the new link, and nothing sent to it meanwhile is lost. */
    @Test
    fun nothingIsLostAsThePhoneMoves() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val radio = FakeNwRadio()
        val a = device(radio, "a", Nonces(10, 60, 70, 80))
        val c = device(radio, "c", Nonces(10, 60, 70, 80))
        onlyOneEndLoses(radio, link(radio, a, c), awake = a, asleep = c)
        link(radio, a, c)
        repeat(3) {
            a.say(c, "a$it")
            c.say(a, "c$it")
            advance(1.seconds)
        }

        assertEquals(listOf(listOf("a0", "a1", "a2"), listOf("c0", "c1", "c2")), listOf(c.saw, a.saw))
        assertSettled(a, c)
    }

    /**
     * a's last frame on the old link is still on its way when a gives that link up and goes on over a new one. c moves,
     * and holds what is new for the old link's tail. When it kept the dead link, the newer frame came first.
     */
    @Test
    fun theOrderHoldsWhenOnlyTheSenderHasNoticed() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val radio = FakeNwRadio()
        val a = device(radio, "a", Nonces(10, 60, 70))
        val c = device(radio, "c", Nonces(10, 60, 70))
        val old = link(radio, a, c)
        onlyOneEndLoses(radio, old, awake = a, asleep = c)
        val onTheOldLink = old.accepterConnectionId
        val goodbye = CompletableDeferred<Unit>()
        c.api.beforeSend = { on, _ -> if (on == onTheOldLink) goodbye.await() } // or the fake tells c at once that it is dead
        link(radio, a, c)
        a.say(c, "new")
        pump()
        val early = c.saw.toList()
        c.api.emitBytesReceived(NwBytesReceived(onTheOldLink, encodeFrame(NwWire.encodeData("old".encodeToByteArray()))))
        pump()
        goodbye.complete(Unit)
        pump()

        assertAll({ assertEquals(emptyList(), early) }, { assertEquals(listOf("old", "new"), c.saw) })
        assertSettled(a, c)
    }

    /** The same with nonces drawn at random, as they are in use. */
    @Test
    fun aPhoneThatWakesMovesAtOnceWhateverTheNonces() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val rounds = (1..60).map { seed ->
            val radio = FakeNwRadio()
            val a = device(radio, "a", Random(seed))
            val c = device(radio, "c", Random(seed + 1000))
            onlyOneEndLoses(radio, link(radio, a, c), awake = a, asleep = c)
            roundsToSettle(radio, a, c).also { listOf(a, c).forEach { it.scope.cancel() } }
        }
        assertEquals(List(rounds.size) { 0 }, rounds, "links that did not last, by seed")
    }

    /** Neither end has dropped anybody, so nothing but the nonce tells the two links apart. */
    @Test
    fun twoLinksDialledTogetherAreSettledByTheNonce() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val kept = listOf(10 to 60, 60 to 10).map { (first, second) ->
            val radio = FakeNwRadio()
            val a = device(radio, "a", Nonces(first, second))
            val c = device(radio, "c", Nonces(first, second))
            val dial = radio.injectDoubleDial("a", "c")
            pump()
            assertSettled(a, c)
            assertEquals(listOf(NwDropCount.ZERO, NwDropCount.ZERO), listOf(a, c).map { it.seam.dropsSoFar }, "retiring a link drops nobody")
            listOf(dial.outbound, dial.inbound).map { radio.isLive(it.dialerConnectionId) }
        }
        assertEquals(listOf(listOf(true, false), listOf(false, true)), kept, "the link with the smaller nonce")
    }

    // ── a peer that starts again ──────────────────────────────────────────────

    /** Both ends lose each other [times] times and settle on one more link, whose nonce no later link beats. */
    private suspend fun TestScope.haveAPast(radio: FakeNwRadio, a: Device, c: Device, times: Int = PAST) {
        repeat(times) {
            radio.disconnect(a.name, link(radio, a, c).dialerConnectionId)
            pump()
        }
        link(radio, a, c)
        assertEquals(listOf(NwDropCount(times.toLong())), listOf(a, c).map { it.seam.dropsSoFar }.distinct(), "rig")
    }

    /** Nonces for a peer with a past. The link it ends on has the smallest, so no later one beats it by its nonce. */
    private fun past() = Nonces(*(IntArray(PAST) { 50 + it } + 1 + IntArray(MOST_ROUNDS) { 70 + it }))
    private fun afterwards() = Nonces(*IntArray(MOST_ROUNDS) { 90 + it })

    /** [old] is gone with no word to anybody, and its peer starts again as [name], knowing nothing. */
    private fun TestScope.startAgain(radio: FakeNwRadio, old: Device, name: String, nonces: Random = afterwards()): Device {
        old.scope.cancel()
        radio.severLinksSilently(old.name)
        pump()
        return device(radio, name, nonces, peer = old.id.value.removePrefix("peer-"))
    }

    private fun echoes(radio: FakeNwRadio): List<SentFrame> = radio.sentFrames.filter { it.type == NwFrameType.Echo }

    /** Without the echo it would lose to the dead link once for each of the [PAST] drops of its earlier run. */
    @Test
    fun aPeerThatStartedAgainLosesToTheDeadLinkOnceAtMost() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val radio = FakeNwRadio()
        val a = device(radio, "a", past())
        val c = device(radio, "c", past())
        haveAPast(radio, a, c)
        val again = startAgain(radio, c, "c2")
        assertTrue(again.id in a.seam.peers.value, "rig: a still has it on the dead link")

        assertEquals(1, roundsToSettle(radio, again, a), "links that did not last")
        assertTrue(again.seam.dropsSoFar > NwDropCount(PAST.toLong()), "it is past its earlier count: ${again.seam.dropsSoFar}")
        assertSettled(a, again)
    }

    /** The link the echo goes out on is turned away, so the echo has to be ahead of the goodbye on it. */
    @Test
    fun theEchoArrivesThoughItsLinkIsTurnedAway() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val radio = FakeNwRadio()
        val a = device(radio, "a", past())
        val c = device(radio, "c", past())
        haveAPast(radio, a, c)
        val again = startAgain(radio, c, "c2")
        val refused = link(radio, again, a)
        val fromA = radio.sentFrames.filter { it.connectionId == refused.accepterConnectionId }

        assertAll(
            { assertEquals(listOf(NwFrameType.Hello, NwFrameType.Echo, NwFrameType.Goodbye), fromA.map { it.type }) },
            { assertTrue(fromA.all { it.fate == SendFate.Delivered }) },
            { assertEquals(NwDropCount(PAST + 1L), again.seam.dropsSoFar, "one past what it was told, before it drops anybody") },
        )
    }

    /** Each keeps the dead link to the other's earlier run in its turn. */
    @Test
    fun bothPeersStartAgainOneAfterTheOther() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val radio = FakeNwRadio()
        val a = device(radio, "a", past())
        val c = device(radio, "c", past())
        haveAPast(radio, a, c)
        val c2 = startAgain(radio, c, "c2")
        val first = roundsToSettle(radio, c2, a)
        assertSettled(a, c2)
        val a2 = startAgain(radio, a, "a2")
        val second = roundsToSettle(radio, a2, c2)

        assertEquals(listOf(1, 1), listOf(first, second), "links that did not last")
        assertSettled(a2, c2)
    }

    /** The second starts again while the first is still being turned away. */
    @Test
    fun theOtherPeerStartsAgainBeforeTheFirstHasSettled() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val radio = FakeNwRadio()
        val a = device(radio, "a", past())
        val c = device(radio, "c", past())
        haveAPast(radio, a, c)
        val c2 = startAgain(radio, c, "c2")
        link(radio, c2, a)
        val a2 = startAgain(radio, a, "a2")

        val rounds = roundsToSettle(radio, a2, c2)
        assertTrue(rounds <= 1, "links that did not last: $rounds")
        assertSettled(a2, c2)
    }

    @Test
    fun bothPeersStartAgainTogether() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val radio = FakeNwRadio()
        val a = device(radio, "a", past())
        val c = device(radio, "c", past())
        haveAPast(radio, a, c)
        val a2 = startAgain(radio, a, "a2")
        c.scope.cancel()
        val c2 = device(radio, "c2", afterwards(), peer = "c")

        assertEquals(0, roundsToSettle(radio, a2, c2), "neither holds a dead link")
        assertAll(
            { assertEquals(listOf(NwDropCount.ZERO), listOf(a2, c2).map { it.seam.dropsSoFar }.distinct()) },
            { assertEquals(emptyList(), echoes(radio), "nobody has anything to say about the earlier runs") },
        )
        assertSettled(a2, c2)
    }

    /**
     * Both start again, and c's new run reads the hello of a's earlier one only once it is settled with a's new one. That
     * hello has the higher count, so c moves to the dead link, and a loses its first link. Behind it comes the echo of c's
     * own old count, so c's next hello is past the dead link too.
     */
    @Test
    fun aHelloOfAnEarlierRunThatIsReadLateCostsOneRound() = aHelloIsReadLate(withItsEcho = true, rounds = 1)

    /** The same, where the link died with the echo still to come. a's next link is turned away, and there it hears its own old count. */
    @Test
    fun aLateHelloWithNoEchoBehindItCostsTwoRounds() = aHelloIsReadLate(withItsEcho = false, rounds = 2)

    private fun aHelloIsReadLate(withItsEcho: Boolean, rounds: Int) = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val radio = FakeNwRadio()
        val a = device(radio, "a", past())
        val c = device(radio, "c", past())
        haveAPast(radio, a, c)
        c.scope.cancel()
        val c2 = device(radio, "c2", afterwards(), peer = "c")
        val late = open(radio, a, c2).also { radio.holdSends(it.dialerConnectionId) }
        pump()
        a.scope.cancel()
        pump()
        val a2 = device(radio, "a2", afterwards(), peer = "a")
        link(radio, a2, c2)
        assertTrue(!apart(a2, c2), "rig: settled")
        if (withItsEcho) {
            radio.releaseSends(late.dialerConnectionId)
        } else {
            val hello = radio.inFlightOn(late.dialerConnectionId).first()
            assertEquals(listOf(NwFrameType.Hello, hello.sizeBytes), listOf(hello.type, hello.bytes.size), "rig: the whole hello")
            c2.api.emitBytesReceived(NwBytesReceived(late.accepterConnectionId, hello.bytes))
        }
        pump()
        radio.severLinksSilently(a.name)

        assertEquals(rounds, roundsToSettle(radio, a2, c2), "links that did not last")
        assertSettled(a2, c2)
    }

    // ── a third peer ──────────────────────────────────────────────────────────

    private enum class ThirdGoes { BeforeItDials, WhileItIsTurnedAway, AfterItHasSettled }

    /** The count is one for the whole seam, so losing one peer changes the rank of links to another. */
    @Test
    fun aPeerStartsAgainAsTheOtherEndLosesAThirdOne() = aPeerStartsAgainAndAThirdGoes { a, _ -> a }

    @Test
    fun aPeerStartsAgainAndLosesAThirdOneItself() = aPeerStartsAgainAndAThirdGoes { _, again -> again }

    private fun aPeerStartsAgainAndAThirdGoes(loser: (a: Device, again: Device) -> Device) =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            for (goes in ThirdGoes.entries) {
                val radio = FakeNwRadio()
                val a = device(radio, "a", Nonces(*(IntArray(PAST) { 50 + it } + intArrayOf(1, 40) + IntArray(MOST_ROUNDS) { 70 + it })))
                val c = device(radio, "c", past())
                haveAPast(radio, a, c)
                val again = startAgain(radio, c, "c2")
                val e = device(radio, "e", afterwards())
                val who = loser(a, again)
                val toThird = link(radio, who, e)
                suspend fun thirdGoes() = onlyOneEndLoses(radio, toThird, awake = who, asleep = e)

                if (goes == ThirdGoes.BeforeItDials) thirdGoes()
                if (goes == ThirdGoes.WhileItIsTurnedAway) {
                    link(radio, again, a)
                    thirdGoes()
                }
                val rounds = roundsToSettle(radio, again, a)
                if (goes == ThirdGoes.AfterItHasSettled) thirdGoes()

                assertTrue(rounds <= 1, "$goes: links that did not last: $rounds")
                assertEquals(0, roundsToSettle(radio, who, e), "$goes: the third one comes back at once")
                assertSettled(a, again)
                assertSettled(who, e)
            }
        }

    /**
     * a says hello on the first of two links, drops a third peer, and says hello on the second. The nonce favours the
     * first link, and nothing else has changed between a and c. Both keep the second.
     */
    @Test
    fun aThirdPeerGoesBetweenTheTwoHellosOfADoubleDial() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val radio = FakeNwRadio()
        val a = device(radio, "a", Nonces(40, 10, 60))
        val c = device(radio, "c", Nonces(10, 60))
        val e = device(radio, "e", Nonces(40))
        val toThird = link(radio, a, e)
        a.api.holdOpened = { it.endpoint == null } // the links c dialled
        c.api.holdOpened = { it.endpoint != null }
        val dial = radio.injectDoubleDial("a", "c")
        pump()
        assertEquals(listOf(1, 1), listOf(a, c).map { it.api.heldOpenedCount }, "rig: neither has heard of the second link")
        a.say(c, "a0")
        c.say(a, "c0")
        onlyOneEndLoses(radio, toThird, awake = a, asleep = e)
        assertEquals(NwDropCount(1), a.seam.dropsSoFar, "rig")
        val before = listOf(a, c).map { it.rosters.size }
        a.api.releaseOpened()
        c.api.releaseOpened()
        a.say(c, "a1")
        c.say(a, "c1")
        pump()
        a.say(c, "a2")
        c.say(a, "c2")
        advance(DRAIN_BOUND * 2)

        assertAll(
            { assertEquals(listOf(false, true), listOf(dial.outbound, dial.inbound).map { radio.isLive(it.dialerConnectionId) }) },
            { assertEquals(listOf("a0", "a1", "a2"), c.saw) },
            { assertEquals(listOf("c0", "c1", "c2"), a.saw) },
            { assertEquals(before, listOf(a, c).map { it.rosters.size }, "neither lost the other") },
        )
        assertSettled(a, c)
    }

    // ── a peer that lies ──────────────────────────────────────────────────────

    /** A far end that is written by hand. */
    private class Hand(val api: FakeNwApi, val connId: NwConnectionId) {
        suspend fun write(body: ByteArray) = api.send(connId, encodeFrame(body))
    }

    private suspend fun TestScope.hand(radio: FakeNwRadio, name: String, to: Device): Hand {
        val api = FakeNwApi(radio, deviceId = name, serviceName = "svc-$name")
        val link = radio.connect(name, NwEndpoint(id = "ep-${to.name}", serviceName = "svc-${to.name}")).also { pump() }
        return Hand(api, link.dialerConnectionId)
    }

    private fun handHello(name: String, drops: NwDropCount = NwDropCount.ZERO) =
        NwWire.encodeHello(PeerId("peer-$name"), ByteArray(NONCE_BYTES) { 33 }, drops)

    /** The worst a lie can do: every pair of a's is then settled by the nonce alone, as each was before there was a count. */
    @Test
    fun anEchoOfTheTopValueLeavesTheNonceToDecide() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        // The third number on is each link between a and c: the first, and the tries after it is lost at one end.
        for ((tries, lost) in listOf(listOf(30, 20, 60) to 0, listOf(30, 60, 20) to 1, listOf(30, 60, 70, 80, 20) to 3)) {
            val radio = FakeNwRadio()
            val a = device(radio, "a", Nonces(40, *tries.toIntArray(), 90, 91))
            val c = device(radio, "c", Nonces(*tries.toIntArray(), 90, 91))
            val liar = hand(radio, "m", a)
            liar.write(handHello("m"))
            liar.write(NwWire.encodeEcho(NwDropCount.MAX))
            pump()
            assertEquals(NwDropCount.MAX, a.seam.dropsSoFar, "rig: a believes it")

            val first = link(radio, a, c)
            assertSettled(a, c)
            onlyOneEndLoses(radio, first, awake = a, asleep = c)
            assertEquals(lost, roundsToSettle(radio, a, c), "links that did not last, which are those with a larger nonce: $tries")
            assertSettled(a, c)
        }
    }

    /** An echo that is no news: it is not above the count, or it says the same thing twice. */
    @Test
    fun anEchoThatIsLowOrRepeatedTeachesNothing() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val radio = FakeNwRadio()
        val a = device(radio, "a", Nonces(40))
        val hand = hand(radio, "m", a)
        hand.write(handHello("m"))
        val counts = listOf(0L, 7L, 7L, 8L, 3L).map {
            hand.write(NwWire.encodeEcho(NwDropCount(it)))
            pump()
            a.seam.dropsSoFar.value
        }
        hand.write(NwWire.encodeData("still here".encodeToByteArray()))
        pump()

        assertAll(
            { assertEquals(listOf(0L, 8L, 8L, 8L, 8L), counts) },
            { assertEquals(listOf("still here"), a.saw) },
        )
    }

    /** Nobody has said whose echo it is, and no build of ours sends one there. */
    @Test
    fun anEchoBeforeAnyHelloIsPassedOver() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val radio = FakeNwRadio()
        val a = device(radio, "a", Nonces(40))
        val hand = hand(radio, "m", a)
        hand.write(NwWire.encodeEcho(NwDropCount(7)))
        hand.write(handHello("m"))
        hand.write(NwWire.encodeData("hello after all".encodeToByteArray()))
        pump()

        assertAll(
            { assertEquals(NwDropCount.ZERO, a.seam.dropsSoFar) },
            { assertEquals(listOf("hello after all"), a.saw) },
        )
    }

    /** A link that is draining is still read, so an echo counts there. The drain goes on, and the live link stays. */
    @Test
    fun anEchoOnARetiredLinkCountsAndEndsNothing() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val radio = FakeNwRadio()
        val a = device(radio, "a", Nonces(40, 41))
        val old = hand(radio, "m", a)
        old.write(handHello("m"))
        val live = Hand(old.api, radio.connect("m", NwEndpoint(id = "ep-a", serviceName = "svc-a")).dialerConnectionId)
        live.write(handHello("m", drops = NwDropCount(1)))
        pump()
        repeat(2) { old.write(NwWire.encodeEcho(NwDropCount(7))) }
        pump()
        val draining = radio.isLive(old.connId)
        old.write(NwWire.encodeData("tail".encodeToByteArray()))
        old.write(NwWire.encodeGoodbye())
        live.write(NwWire.encodeData("on".encodeToByteArray()))
        pump()

        assertAll(
            { assertTrue(draining, "the drain has not ended") },
            { assertEquals(NwDropCount(8), a.seam.dropsSoFar) },
            { assertEquals(listOf("tail", "on"), a.saw) },
            { assertTrue(radio.isLive(live.connId)) },
        )
    }

    private val SentFrame.type: NwFrameType? get() = NwFrameType.fromCode(bytes[Int.SIZE_BYTES])
}
