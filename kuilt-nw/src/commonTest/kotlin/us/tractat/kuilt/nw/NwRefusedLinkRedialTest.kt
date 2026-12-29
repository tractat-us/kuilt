@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class) // testScheduler lets time pass by hand

package us.tractat.kuilt.nw

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.withContext
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Two phones have a link, a second one is opening, and one phone finds that the first is dead. Whether the mesh can still use the second depends
 * on the random draw ([us.tractat.kuilt.core.fabric.AddedLink.Stale]). If it cannot, the loom has to dial again, or the two would be kept
 * apart for good (#4368).
 */
class NwRefusedLinkRedialTest {

    private class Run(val back: Boolean, val usedTheSecond: Boolean)

    @Test
    fun thePairIsBackWhenTheEndThatDialledLosesTheFirstLink() = theFirstLinkIsLost(dialler = "a", other = "b")

    @Test
    fun thePairIsBackWhenTheEndThatWasDialledLosesTheFirstLink() = theFirstLinkIsLost(dialler = "b", other = "a")

    private fun theFirstLinkIsLost(dialler: String, other: String) = nwTest {
        val runs = List(DRAWS) { draw -> run(dialler, other, draw) }
        assertAll(
            { assertEquals(emptyList(), runs.indices.filter { !runs[it].back }, "the draws after which they did not meet again") },
            { assertTrue(runs.any { !it.usedTheSecond }, "rig: every draw let the mesh use the second link, so no loom had to dial") },
        )
    }

    /** End `a` loses the first link while the second one, from [dialler] to [other], is still opening. */
    private suspend fun TestScope.run(dialler: String, other: String, draw: Int): Run {
        val radio = FakeNwRadio()
        val both = setOf(PeerId("a"), PeerId("b"))
        val seams = coroutineScope {
            listOf("a", "b").mapIndexed { n, name ->
                val loom = NwLoom(
                    FakeNwApi(radio, deviceId = name, serviceName = name), "_kuilt._tcp", selfId = PeerId(name), random = Random(2 * draw + n),
                )
                async { loom.join(InMemoryTag("lobby", peerKey = name)) }
            }.map { it.await() }
        }
        try {
            testScheduler.advanceTimeBy(5.seconds) // The losers of the first dials are gone.
            val first = radio.openedLinks.single { radio.isLive(it.dialerConnectionId) }
            val second = radio.connect(dialler, NwEndpoint(id = other, serviceName = other))
            val heldEnd = checkNotNull(second.endOn("b"))
            radio.holdSends(heldEnd)
            testScheduler.runCurrent()
            // A may dial again and have B back within the same instant, so the roster is watched and not asked.
            var hasLost = false
            backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { seams[0].peers.collect { if (it.size == 1) hasLost = true } }
            radio.disconnect("a", checkNotNull(first.endOn("a")))
            check(pumpUntil { hasLost }) { "rig: A did not lose B" }
            radio.releaseSends(heldEnd)
            val back = pumpUntil(steps = 2_000) { seams.all { it.peers.value == both } }
            testScheduler.advanceTimeBy(5.seconds)
            testScheduler.runCurrent()
            return Run(back && seams.all { it.peers.value == both }, usedTheSecond = radio.isLive(second.dialerConnectionId))
        } finally {
            withContext(NonCancellable) { seams.forEach { it.close() } }
            testScheduler.advanceTimeBy(1.milliseconds)
        }
    }

    private companion object {
        const val DRAWS = 20
    }
}
