@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class) // testScheduler drives every back-off by hand

package us.tractat.kuilt.nw

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.time.Duration.Companion.seconds

/**
 * A seam refuses a link it opened before it last dropped the peer (#4368). The loom must then dial again, or the
 * refusal would keep the two apart for good.
 */
class NwRefusedLinkRedialTest {

    /** A binding whose dials reach nobody while [outOfReach]. */
    private class Dialler(private val api: FakeNwApi) : NwApi by api {
        var outOfReach = false
        var missed = 0
        override suspend fun connect(endpoint: NwEndpoint) = if (outOfReach) missed += 1 else api.connect(endpoint)
    }

    private fun TestScope.pump() = repeat(40) { testScheduler.runCurrent() }

    /** The refusing end dialled the link, so it has just learnt the endpoint that its own redial goes by. */
    @Test
    fun thePairIsBackAfterTheEndThatDialledRefuses() = aRefusedLinkIsReplaced(dialler = "a", other = "b")

    @Test
    fun thePairIsBackAfterTheEndThatWasDialledRefuses() = aRefusedLinkIsReplaced(dialler = "b", other = "a")

    /** End `a` refuses a link that [dialler] opened to [other]. */
    private fun aRefusedLinkIsReplaced(dialler: String, other: String) =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val radio = FakeNwRadio()
            val dials = listOf("a", "b").map { Dialler(FakeNwApi(radio, deviceId = it, serviceName = it)) }
            val looms = dials.mapIndexed { n, api ->
                NwLoom(api, serviceType = "_kuilt._tcp", selfId = PeerId("ab"[n].toString()), random = Random(n))
            }
            val both = setOf(PeerId("a"), PeerId("b"))
            val seams = coroutineScope {
                looms.mapIndexed { n, loom -> async { loom.join(InMemoryTag("lobby", peerKey = "ab"[n].toString())) } }.map { it.await() }
            }
            try {
                testScheduler.advanceTimeBy(5.seconds) // the losers of the first dials have been drained
                pump()
                val live = radio.openedLinks.single { radio.isLive(it.dialerConnectionId) }
                val stale = radio.connect(dialler, NwEndpoint(id = other, serviceName = other))
                radio.holdSends(if (dialler == "a") stale.accepterConnectionId else stale.dialerConnectionId)
                pump()
                dials.forEach { it.outOfReach = true }
                radio.disconnect("a", if (live.dialerConnectionId.value.startsWith("conn-a")) live.dialerConnectionId else live.accepterConnectionId)
                pump()
                val lost = seams[0].peers.value
                radio.releaseSends(if (dialler == "a") stale.accepterConnectionId else stale.dialerConnectionId)
                pump()
                val kept = radio.isLive(stale.dialerConnectionId)
                val alone = seams.map { it.peers.value }
                testScheduler.advanceTimeBy(60.seconds)
                val missed = dials.map { it.missed }
                dials.forEach { it.outOfReach = false }
                testScheduler.advanceTimeBy(NwLoom.MAX_REDIAL_BACKOFF * 2)
                pump()

                assertAll(
                    { assertEquals(setOf(PeerId("a")), lost, "rig: A lost B before it heard from it on the other link") },
                    { assertFalse(kept, "A refuses the link") },
                    { assertEquals(listOf(setOf(PeerId("a")), setOf(PeerId("b"))), alone) },
                    { assertEquals(listOf(true, true), missed.map { it > 10 }, "both dial for as long as it takes: $missed") },
                    { assertEquals(listOf(both, both), seams.map { it.peers.value }) },
                )
            } finally {
                withContext(NonCancellable) { seams.forEach { it.close() } }
            }
        }
}
