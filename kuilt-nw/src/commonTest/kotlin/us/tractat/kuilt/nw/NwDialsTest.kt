@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class) // testScheduler lets time pass by hand

package us.tractat.kuilt.nw

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** What [NwSeam] tells its loom before the next dial of an endpoint, and what it makes of a binding that tells things late (#4572). */
class NwDialsTest {

    @Test
    fun aDialIsOpeningUntilTheFarEndHasAnsweredOrIsGivenUp() = nwTest {
        val radio = FakeNwRadio()
        BareDevice(radio, "mute")
        val api = FakeNwApi(radio, deviceId = "a", serviceName = "a")
        val seam = NwSeam(PeerId("a"), api, seamScope(), Random(1))

        api.connect(MUTE)
        testScheduler.runCurrent()
        val atOnce = seam.dials.value.opening
        testScheduler.advanceTimeBy(9.seconds)
        val before = seam.dials.value.opening
        testScheduler.advanceTimeBy(2.seconds)

        assertAll(
            { assertEquals(setOf(MUTE.id), atOnce) },
            { assertEquals(setOf(MUTE.id), before, "the far end has 10 s to answer") },
            { assertEquals(NwSeam.Dials(), seam.dials.value, "after that it may be dialled again") },
        )
    }

    /** Whether the second link is too old to use depends on the random draw, so there are several. */
    @Test
    fun anEndpointWhoseLinkWasTooOldIsToBeDialledAtOnce() = nwTest {
        val answers = List(20) { draw -> aSecondLinkOpensAsTheFirstOneIsLost(draw) }
        assertAll(
            { assertTrue(answers.any { it.wasStale }, "rig: no draw made the second link too old") },
            *answers.mapIndexed { draw, answer -> { assertEquals(answer.wasStale, answer.told, "draw $draw") } }.toTypedArray(),
            { assertTrue(answers.none { it.stillTold }, "the next dial has begun") },
        )
    }

    /**
     * The loom's half: it does not sit out its back-off then. No record says who is at the endpoint, or the loom would have seen that B is there and
     * not have dialled.
     */
    @Test
    fun theLoomDialsAtOnceAfterALinkThatWasTooOld() = nwTest {
        val rounds = List(20) { draw -> theLoomsLinkOpensAsAnOlderOneIsLost(draw) }
        assertAll(
            { assertTrue(rounds.any { it.dials > 1 }, "rig: no draw made the loom's link too old") },
            { assertEquals(emptyList(), rounds.indices.filter { !rounds[it].isBack }, "the draws after which the loom waited first") },
        )
    }

    private class Round(val isBack: Boolean, val dials: Int)

    private suspend fun TestScope.theLoomsLinkOpensAsAnOlderOneIsLost(draw: Int): Round {
        val radio = FakeNwRadio()
        val apiA = FakeNwApi(radio, deviceId = "a", serviceName = "a", browserIncludesTxtRecord = false)
        val a = loom(apiA, random = Random(2 * draw)).weave(Rendezvous.New(Pattern("lobby")))
        val apiB = FakeNwApi(radio, deviceId = "b", serviceName = "b-by-name")
        val b = NwSeam(PeerId("b"), apiB, seamScope(), Random(2 * draw + 1))
        try {
            val first = radio.connect("b", NwEndpoint(id = "ep-a", serviceName = "a"))
            check(pumpUntil { a.peers.value.size == 2 && b.peers.value.size == 2 }) { "rig: the two never met" }
            // On the loom's link, B's hello goes out and what it says after that waits.
            apiB.afterSend = { id, _ -> if (id != first.endOn("b")) radio.holdSends(id) }
            apiB.startListening("b-by-name", TYPE)
            testScheduler.runCurrent()
            check(apiA.connectCalls == 1) { "rig: the loom did not dial" }
            val second = radio.openedLinks.last()
            radio.disconnect("a", checkNotNull(first.endOn("a")))
            check(pumpUntil(steps = 150) { a.peers.value.size == 1 }) { "rig: A did not lose B" }
            apiB.afterSend = null
            radio.releaseSends(checkNotNull(second.endOn("b")))
            // Its back-off after a first dial is 250 ms at least, and some 100 of them have passed.
            return Round(isBack = pumpUntil(steps = 20) { a.peers.value.size == 2 }, dials = apiA.connectCalls)
        } finally {
            a.close()
            b.close()
        }
    }

    private fun loom(api: NwApi, id: Char = 'a', random: Random = Random(id.code)) =
        NwLoom(api, serviceType = TYPE, selfId = PeerId("$id"), random = random, weaveReturns = NwWeaveReturn.AtOnce)

    private class Answer(val wasStale: Boolean, val told: Boolean, val stillTold: Boolean)

    /** A has said what it knows on the second link, and B's answer is on its way, as both lose the first. */
    private suspend fun TestScope.aSecondLinkOpensAsTheFirstOneIsLost(draw: Int): Answer {
        val radio = FakeNwRadio()
        val a = NwSeam(PeerId("a"), FakeNwApi(radio, deviceId = "a", serviceName = "a"), seamScope(), Random(2 * draw))
        val apiB = FakeNwApi(radio, deviceId = "b", serviceName = "b")
        val b = NwSeam(PeerId("b"), apiB, seamScope(), Random(2 * draw + 1))
        try {
            val first = radio.connect("a", B)
            check(pumpUntil { a.peers.value.size == 2 && b.peers.value.size == 2 }) { "rig: the two never met" }
            // B's hello goes out, and what it says after that waits.
            apiB.afterSend = { id, _ -> if (id != first.endOn("b")) radio.holdSends(id) }
            val second = radio.connect("a", B)
            testScheduler.runCurrent()
            check(radio.sentFrames.count { it.connectionId == second.endOn("a") } == 2) { "rig: A has not said both of its things" }
            radio.disconnect("a", checkNotNull(first.endOn("a")))
            check(pumpUntil { a.peers.value.size == 1 }) { "rig: A did not lose B" }
            apiB.afterSend = null
            radio.releaseSends(checkNotNull(second.endOn("b")))
            check(pumpUntil { a.dials.value.opening.isEmpty() }) { "rig: the second link never opened or failed" }
            val isUsed = PeerId("b") in a.peers.value
            val told = B.id in a.dials.value.stale
            a.dialling(B.id)
            return Answer(wasStale = !isUsed, told = told, stillTold = B.id in a.dials.value.stale)
        } finally {
            a.close()
            b.close()
        }
    }

    /** It dialled us, so no dial of ours says who is at its endpoint. Its record does. */
    @Test
    fun aPeerThatDialledUsIsNotToBeDialledOnceItsRecordSaysWhoItIs() = nwTest {
        val radio = FakeNwRadio()
        val a = NwSeam(PeerId("a"), FakeNwApi(radio, deviceId = "a", serviceName = "a"), seamScope(), Random(1))
        val b = NwSeam(PeerId("b"), FakeNwApi(radio, deviceId = "b", serviceName = "b"), seamScope(), Random(2))
        a.sighted(NwEndpoint(id = "b", serviceName = "lobby", identityResolved = true))
        a.sighted(NwEndpoint(id = "lobby", serviceName = "lobby", identityResolved = false))
        val before = a.settledEndpoints.value

        val link = radio.connect("b", NwEndpoint(id = "ep-a", serviceName = "a"))
        check(pumpUntil { a.peers.value.size == 2 }) { "rig: the two never met" }
        val meanwhile = a.settledEndpoints.value
        radio.disconnect("b", checkNotNull(link.endOn("b")))
        check(pumpUntil { a.peers.value.size == 1 }) { "rig: A did not lose B" }

        assertAll(
            { assertEquals(emptySet(), before) },
            { assertEquals(setOf("b"), meanwhile) },
            { assertEquals(emptySet(), a.settledEndpoints.value, "now it is to be dialled") },
        )
    }

    /** The loom's half: a loom that sees such a peer's record makes no dial at all. */
    @Test
    fun theLoomDialsNoPeerThatHasDialledUs() = nwTest {
        val radio = FakeNwRadio()
        val apiA = FakeNwApi(radio, deviceId = "a", serviceName = "a", peerId = "a")
        val a = loom(apiA).weave(Rendezvous.New(Pattern("lobby")))
        val apiB = FakeNwApi(radio, deviceId = "b", serviceName = "b", peerId = "b")
        val b = NwSeam(PeerId("b"), apiB, seamScope(), Random(2))
        radio.connect("b", NwEndpoint(id = "ep-a", serviceName = "a"))
        check(pumpUntil { a.peers.value.size == 2 && b.peers.value.size == 2 }) { "rig: the two never met" }

        apiB.startListening("b", TYPE)
        testScheduler.advanceTimeBy(9.seconds)
        val dials = apiA.connectCalls
        val hasSeenIt = (a as NwSeam).settledEndpoints.value
        a.close()

        assertAll({ assertEquals(setOf("b"), hasSeenIt) }, { assertEquals(0, dials) })
    }

    // ── a dial that ended at another device ─────────────────────────────────────

    /** The dial goes by a name, which can lead elsewhere (ADR-005). The peer that it was meant for is not to be given up for that. */
    @Test
    fun aPeerWhoseDialEndedElsewhereIsDialledAgain() = nwTest {
        val radio = FakeNwRadio()
        val misled = Misled(radio, FakeNwApi(radio, deviceId = "a", serviceName = "a", peerId = "a"))
        val deaf = object : NwApi by FakeNwApi(radio, deviceId = "b", serviceName = "b", peerId = "b") {
            override suspend fun connect(endpoint: NwEndpoint) = Unit // So it is A's dial alone that can bring the two together.
        }
        val looms = listOf(misled, deaf, FakeNwApi(radio, deviceId = "c", serviceName = "c", peerId = "c")).mapIndexed { n, api -> loom(api, "abc"[n]) }
        val seams = looms.map { it.weave(Rendezvous.New(Pattern("lobby"))) }
        testScheduler.advanceTimeBy(5.seconds)
        val peers = seams[0].peers.value
        val dials = misled.dialsOfB
        testScheduler.advanceTimeBy(60.seconds)
        val dialsLater = misled.dialsOfB
        seams.forEach { it.close() }

        assertAll(
            { assertEquals(setOf(PeerId("a"), PeerId("b"), PeerId("c")), peers) },
            { assertEquals(2, dials, "the first one ended at C") },
            { assertEquals(2, dialsLater, "and that was that") },
        )
    }

    /** Only two ids that are both known to be peers' say that a dial ended elsewhere. An id with no record behind it is a name, and may be that peer's. */
    @Test
    fun whoAnsweredCountsUntilItIsKnownToBeSomebodyElse() = nwTest {
        val radio = FakeNwRadio()
        val named = NwEndpoint(id = "lobby", serviceName = "lobby", identityResolved = false)
        val meantForB = NwEndpoint(id = "b", serviceName = "b", identityResolved = true)
        var dialled = named
        val api = FakeNwApi(radio, deviceId = "a", serviceName = "a").let { base ->
            object : NwApi by base {
                override val connectionOpened: Flow<NwConnectionOpened> = base.connectionOpened.map { NwConnectionOpened(it.connectionId, dialled) }
            }
        }
        val a = NwSeam(PeerId("a"), api, seamScope(), Random(1))
        val c = NwSeam(PeerId("c"), FakeNwApi(radio, deviceId = "c", serviceName = "c"), seamScope(), Random(2))
        a.sighted(meantForB)
        for (endpoint in listOf(named, meantForB)) {
            dialled = endpoint
            radio.connect("a", NwEndpoint(id = "ep-c", serviceName = "c"))
            check(pumpUntil { endpoint.id in a.settledEndpoints.value && c.peers.value.size == 2 }) { "rig: C did not answer" }
        }

        a.sighted(NwEndpoint(id = "c", serviceName = "c", identityResolved = true))

        assertEquals(setOf("lobby", "c"), a.settledEndpoints.value, "B is to be dialled")
    }

    /** The first dial of `b` ends at C. */
    private class Misled(private val radio: FakeNwRadio, private val base: FakeNwApi) : NwApi by base {
        var dialsOfB = 0
            private set

        override val connectionOpened: Flow<NwConnectionOpened> = base.connectionOpened.map {
            if (it.endpoint?.id == "ep-c") NwConnectionOpened(it.connectionId, NwEndpoint("b", "b", identityResolved = true)) else it
        }

        override suspend fun connect(endpoint: NwEndpoint) {
            val isFirst = endpoint.id == "b" && dialsOfB++ == 0
            if (isFirst) radio.connect(base.deviceId, NwEndpoint(id = "ep-c", serviceName = "c")) else base.connect(endpoint)
        }
    }

    /** The mesh would refuse the link, so a dial would be in vain. After a first stall it does not yet. */
    @Test
    fun aPeerLetGoForAStallIsNotToBeDialledWhileItIsKeptOut() = nwTest {
        val radio = FakeNwRadio()
        val a = NwSeam(PeerId("a"), FakeNwApi(radio, deviceId = "a", serviceName = "a"), seamScope(), Random(1), stallBound = 2.seconds)
        val b = NwSeam(PeerId("b"), FakeNwApi(radio, deviceId = "b", serviceName = "b"), seamScope(), Random(2))
        suspend fun meetAndStall() {
            val link = radio.connect("a", B)
            check(pumpUntil { a.peers.value.size == 2 && b.peers.value.size == 2 }) { "rig: the two never met" }
            radio.holdSends(checkNotNull(link.endOn("b"))) // so A hears of nothing that B reads
            a.broadcast(ByteArray(1024 * 1024))
            check(pumpUntil(steps = 10_000) { a.peers.value.size == 1 && b.peers.value.size == 1 }) { "rig: A did not let B go" }
        }
        meetAndStall()
        val afterTheFirst = a.settledEndpoints.value
        meetAndStall()

        assertAll(
            { assertEquals(emptySet(), afterTheFirst) },
            { assertEquals(listOf("b"), a.formationSnapshot().refused) },
            { assertEquals(setOf(B.id), a.settledEndpoints.value) },
        )
        testScheduler.advanceTimeBy(60.seconds)
        assertEquals(emptySet(), a.settledEndpoints.value, "it may come back")
    }

    /** The loom's half of [aDialIsOpeningUntilTheFarEndHasAnsweredOrIsGivenUp]. */
    @Test
    fun theLoomDialsNoEndpointAgainWhileItsLastDialIsOpening() = nwTest {
        val radio = FakeNwRadio()
        FakeNwApi(radio, deviceId = "mute", serviceName = "mute").startListening("mute", TYPE)
        val loom = NwLoom(
            FakeNwApi(radio, deviceId = "a", serviceName = "a"), serviceType = TYPE, selfId = PeerId("a"), random = Random(1),
            weaveReturns = NwWeaveReturn.AtOnce,
        )
        val seam = loom.weave(Rendezvous.New(Pattern("lobby")))
        fun dials() = radio.openedLinks.count { it.accepterDeviceId == "mute" }
        testScheduler.advanceTimeBy(9.seconds)
        val meanwhile = dials()
        testScheduler.advanceTimeBy(5.seconds)
        seam.close() // Before anything here can fail: a loom that goes on dialling would keep the virtual clock going for ever.

        assertAll({ assertEquals(1, meanwhile) }, { assertEquals(2, dials(), "the first was given up after 10 s") })
    }

    /** The binding tells of bytes and of the close on two streams, so the close can come first. */
    @Test
    fun whatIsReadJustAfterTheCloseStillReachesTheApp() = nwTest {
        val radio = FakeNwRadio()
        val a = NwSeam(PeerId("a"), FakeNwApi(radio, deviceId = "a", serviceName = "a"), seamScope(), Random(1))
        val b = NwSeam(PeerId("b"), BytesComeLate(FakeNwApi(radio, deviceId = "b", serviceName = "b"), testScheduler), seamScope(), Random(2))
        val heard = mutableListOf<String>()
        backgroundScope.launch { b.incoming.collect { heard += it.toByteArray().decodeToString() } }
        val link = radio.connect("a", B)
        check(pumpUntil { a.peers.value.size == 2 && b.peers.value.size == 2 }) { "rig: the two never met" }

        a.broadcast("last words".encodeToByteArray())
        testScheduler.runCurrent()
        radio.disconnect("a", checkNotNull(link.endOn("a")))
        check(heard.isEmpty()) { "rig: the bytes came before the close" }
        pumpUntil { heard.isNotEmpty() }

        assertEquals(listOf("last words"), heard)
    }

    /** A connection that is over stays over (#1528). */
    @Test
    fun whatIsReadLongAfterTheCloseBringsNothingBack() = nwTest {
        val radio = FakeNwRadio()
        val a = NwSeam(PeerId("a"), FakeNwApi(radio, deviceId = "a", serviceName = "a"), seamScope(), Random(1))
        val b = NwSeam(
            PeerId("b"), BytesComeLate(FakeNwApi(radio, deviceId = "b", serviceName = "b"), testScheduler, lateMillis = 500), seamScope(), Random(2),
        )
        val link = radio.connect("a", B)
        check(pumpUntil(steps = 5_000) { a.peers.value.size == 2 && b.peers.value.size == 2 }) { "rig: the two never met" }

        a.broadcast("too late".encodeToByteArray())
        testScheduler.runCurrent()
        radio.disconnect("a", checkNotNull(link.endOn("a")))
        check(pumpUntil { b.formationSnapshot().connections.isEmpty() }) { "rig: B still has the connection" }
        val said = radio.sentFrames.count { it.connectionId == link.endOn("b") }
        val isBack = pumpUntil(steps = 1_000) { b.formationSnapshot().connections.isNotEmpty() }

        assertAll(
            { assertFalse(isBack) },
            { assertEquals(said, radio.sentFrames.count { it.connectionId == link.endOn("b") }, "nothing is said on it either") },
        )
    }

    /** Nothing of the session is left with the binding once [NwSeam.close] returns, so also no link that never opened (#4378). */
    @Test
    fun aCloseReturnsOnlyOnceALinkThatIsStillGreetingIsHungUp() = nwTest {
        val radio = FakeNwRadio()
        val api = HangsUpSlowly(FakeNwApi(radio, deviceId = "a", serviceName = "a"))
        val a = NwSeam(PeerId("a"), api, seamScope(), Random(1))
        BareDevice(radio, "far").dial("a")
        testScheduler.runCurrent()
        check(a.formationSnapshot().connections.single().answer == "OPENING") { "rig: the link is not greeting" }

        a.close()

        assertEquals(1, api.hungUp)
    }

    private class HangsUpSlowly(private val base: NwApi) : NwApi by base {
        var hungUp = 0
            private set

        override suspend fun disconnect(connectionId: NwConnectionId) {
            delay(100)
            base.disconnect(connectionId)
            hungUp++
        }
    }

    private class BytesComeLate(base: NwApi, private val scheduler: TestCoroutineScheduler, lateMillis: Int = 50) : NwApi by base {
        override val bytesReceived: Flow<NwBytesReceived> = base.bytesReceived
            .map { scheduler.currentTime + lateMillis to it }
            .buffer(Channel.UNLIMITED)
            .onEach { (due, _) -> delay(due - scheduler.currentTime) }
            .map { it.second }
    }

    private companion object {
        val MUTE = NwEndpoint(id = "ep-mute", serviceName = "mute")
        val B = NwEndpoint(id = "ep-b", serviceName = "b")
        const val TYPE = "_kuilt._tcp"
    }
}
