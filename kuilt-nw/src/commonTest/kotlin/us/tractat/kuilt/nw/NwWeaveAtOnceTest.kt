package us.tractat.kuilt.nw

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A loom built with [NwWeaveReturn.AtOnce] returns from [NwLoom.weave] at once, alone, with a seam that keeps
 * advertising and accepting, so a device that opens a lobby first can be found by whoever comes later (#4384).
 *
 * The default, [NwWeaveReturn.OnFirstPeer], is unchanged: `NwLoomTest.weaveWithNoPeerFailsWithNwUnreachableAndDoesNotCancelCaller`
 * still holds it to throwing after the weave timeout.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NwWeaveAtOnceTest {

    private companion object {
        const val TYPE = "_kuilt._tcp"
        val WEAVE_TIMEOUT = 1.seconds
        val LOBBY: Rendezvous = Rendezvous.New(Pattern("lobby"))

        /** Bounded pump: run current-virtual-time tasks until [cond] or the cap. Never hangs. */
        fun TestScope.pumpUntil(maxPumps: Int = 500, cond: () -> Boolean): Boolean {
            repeat(maxPumps) {
                if (cond()) return true
                testScheduler.runCurrent()
            }
            return cond()
        }
    }

    private fun aloneLoom(api: NwApi, self: String): NwLoom = NwLoom(
        api,
        serviceType = TYPE,
        selfId = PeerId(self),
        random = Random(0),
        weaveTimeout = WEAVE_TIMEOUT,
        weaveReturns = NwWeaveReturn.AtOnce,
    )

    /**
     * The lobby's first device: its weave returns before any virtual time passes, with only itself in the seam,
     * and the seam is still listening three weave timeouts later. A peer that only then starts weaving finds it,
     * and the two connect. The peer's own loom is a default one, so it returns once it has reached the first.
     */
    @Test
    fun aLoneWeaveReturnsAtOnceAndAPeerThatComesLaterJoinsIt() = runTest(StandardTestDispatcher()) {
        val radio = FakeNwRadio()
        val apiA = FakeNwApi(radio, deviceId = "dev-0", serviceName = "peer-A")
        val seamA = aloneLoom(apiA, "peer-A").weave(LOBBY)
        val returnedAt = testScheduler.currentTime
        val peersAtReturn = seamA.peers.value
        val stateAtReturn = seamA.state.value

        // Well past the timeout that would have failed a default weave and closed its seam.
        testScheduler.advanceTimeBy(3 * WEAVE_TIMEOUT.inWholeMilliseconds)
        testScheduler.runCurrent()
        val stateAfterTheTimeout = seamA.state.value
        val stopsAfterTheTimeout = apiA.stopListeningCalls

        val apiB = FakeNwApi(radio, deviceId = "dev-1", serviceName = "peer-B")
        val loomB = NwLoom(apiB, serviceType = TYPE, selfId = PeerId("peer-B"), random = Random(1), weaveTimeout = 10.seconds)
        var seamB: Seam? = null
        launch(start = CoroutineStart.UNDISPATCHED) { seamB = loomB.weave(LOBBY) }
        assertTrue(
            pumpUntil { seamA.peers.value.size == 2 && seamB?.peers?.value?.size == 2 },
            "the later peer joined the lone seam: A=${seamA.peers.value} B=${seamB?.peers?.value}",
        )

        assertAll(
            { assertEquals(0L, returnedAt, "the weave returned before any virtual time passed") },
            { assertEquals(setOf(PeerId("peer-A")), peersAtReturn, "the seam returned alone") },
            { assertEquals(SeamState.Weaving, stateAtReturn, "a seam with no peer yet is Weaving") },
            { assertEquals(SeamState.Weaving, stateAfterTheTimeout, "the weave timeout did not tear the lone seam") },
            { assertEquals(0, stopsAfterTheTimeout, "the lone seam never stopped listening") },
            { assertEquals(setOf(PeerId("peer-A"), PeerId("peer-B")), seamA.peers.value, "A now has B") },
            { assertEquals(SeamState.Woven, seamA.state.value, "A wove once B arrived") },
        )
        seamA.close()
        seamB?.close()
    }

    /** A repeat of the same rendezvous while the lone seam is live is answered with that seam, also at once. */
    @Test
    fun aRepeatWeaveWhileAloneReturnsTheSameSeamAtOnce() = runTest(StandardTestDispatcher()) {
        val loom = aloneLoom(FakeNwApi(FakeNwRadio(), deviceId = "dev-0", serviceName = "peer-A"), "peer-A")
        val first = loom.weave(LOBBY)
        val second = loom.weave(LOBBY)

        assertAll(
            { assertSame(first, second, "the repeat got the live seam") },
            { assertEquals(0L, testScheduler.currentTime, "neither weave waited") },
            { assertEquals(setOf(PeerId("peer-A")), second.peers.value, "still alone") },
        )
        first.close()
    }

    /** Closing the lone seam is the caller's to do, and it stops the advertising the weave started. */
    @Test
    fun closingTheLoneSeamStopsListeningAndBrowsing() = runTest(StandardTestDispatcher()) {
        val radio = FakeNwRadio()
        val api = FakeNwApi(radio, deviceId = "dev-0", serviceName = "peer-A")
        val seam = aloneLoom(api, "peer-A").weave(LOBBY)
        val browsingBefore = radio.isBrowsing("dev-0")

        seam.close()

        assertAll(
            { assertTrue(browsingBefore, "the lone seam was browsing before the close") },
            { assertEquals(1, api.startListeningCalls, "the weave listened once") },
            { assertTrue(api.stopListeningCalls >= 1, "the close stopped listening") },
            { assertTrue(!radio.isBrowsing("dev-0"), "the close stopped browsing") },
            { assertTrue(seam.state.value is SeamState.Torn, "the seam is torn") },
        )
    }
}
