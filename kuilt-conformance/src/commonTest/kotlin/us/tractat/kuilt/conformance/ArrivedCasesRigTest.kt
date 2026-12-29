package us.tractat.kuilt.conformance

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.core.fabric.FeatureSupport
import us.tractat.kuilt.core.fabric.LinkFeatures
import us.tractat.kuilt.core.fabric.Paced
import us.tractat.kuilt.core.fabric.Replaceable
import us.tractat.kuilt.core.fabric.greeted
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.fabric.steppedConnectionPair
import us.tractat.kuilt.test.testCapability
import kotlin.coroutines.ContinuationInterceptor
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** `whatArrivesIsCounted` in [SeamConformanceSuite] fails on a seam that breaks a promise of [Seam.arrivedFrom]. */
class ArrivedCasesRigTest {
    @Test
    fun aPacedLinkPasses(): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) { harness { it }.runWhatArrivesIsCounted(this) }

    @Test
    fun aPacedLinkThatSaysItCannotTellIsRefused() = refused("so it can tell") { under -> Answers(under) { null } }

    @Test
    fun aCountThatStandsStillIsRefused() = refused("and counted 0") { under -> Answers(under) { if (it in under.peers.value - under.selfId) 7 else null } }

    @Test
    fun aCountOfWhatTheLinkSaysIsRefused() = refused("what the link itself says") { under ->
        var asked = 0
        Answers(under) { peer -> under.arrivedFrom(peer)?.let { it + 9 * ++asked } }
    }

    @Test
    fun aCountForItselfIsRefused() = refused("no peer of itself") { under -> Answers(under) { under.arrivedFrom(it) ?: 0 } }

    @Test
    fun aCountThatComesAndGoesIsRefused() = refused("can tell or it cannot") { under ->
        var asked = 0
        Answers(under) { peer -> under.arrivedFrom(peer)?.takeIf { ++asked % 2 == 0 } }
    }

    private fun refused(expected: String, planted: (Seam) -> Seam): TestResult = runTest(timeout = TEST_WEDGE_BACKSTOP) {
        val failure = assertFailsWith<AssertionError> { harness(planted).runWhatArrivesIsCounted(this) }
        assertTrue(expected in failure.message.orEmpty(), "red on its own fault: ${failure.message}")
    }

    private class Answers(under: Seam, private val answer: (PeerId) -> Long?) : Seam by under {
        override fun arrivedFrom(peer: PeerId): Long? = answer(peer)
    }

    /** Both ends of a paced link, each inside what [planted] makes of it. */
    private fun harness(planted: (Seam) -> Seam): SeamConformanceSuite = object : SeamConformanceSuite() {
        override fun newLoomPair(): Pair<Loom, Loom> {
            val (hostEnd, joinerEnd) = steppedConnectionPair(roomBytes = 64 * 1024)
            suspend fun dispatcher() = requireNotNull(currentCoroutineContext()[ContinuationInterceptor])
            return RigLoom { planted(greeted(hostEnd, PeerId("host"), dispatcher(), emptySet())) } to
                RigLoom { planted(greeted(joinerEnd, PeerId("joiner"), dispatcher(), emptySet())) }
        }

        override fun joinerRosterOrigin(): JoinerRosterOrigin = JoinerRosterOrigin.TheJoinPath("the greeting")
    }

    private class RigLoom(private val weave: suspend () -> Seam) : Loom {
        override fun capability(): TransportCapability = testCapability(
            features = LinkFeatures.of { feature ->
                when (feature) {
                    Paced -> FeatureSupport.Shared
                    Replaceable -> FeatureSupport.None("one link")
                }
            },
        )

        override suspend fun weave(rendezvous: Rendezvous): Seam = weave()
    }
}
