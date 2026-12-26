@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class) // testScheduler drives every bound by hand

package us.tractat.kuilt.nw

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
            listOf(dial.outbound, dial.inbound).map { radio.isLive(it.dialerConnectionId) }
        }
        assertEquals(listOf(listOf(true, false), listOf(false, true)), kept, "the link with the smaller nonce")
    }
}
