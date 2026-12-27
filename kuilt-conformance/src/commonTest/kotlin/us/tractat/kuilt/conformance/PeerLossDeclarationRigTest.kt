package us.tractat.kuilt.conformance

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.CloseReason
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import kotlin.test.Test
import kotlin.test.assertFailsWith

/** Proof that [SeamConformanceSuite.peerLossDeclaration] is checked: a harness cannot excuse a survivor that did notice. */
class PeerLossDeclarationRigTest {

    @Test
    fun aGapPassesWhileTheSurvivorIsNeverTold(): TestResult = runTest {
        for (declared in listOf(GAP, ObligationDeclaration.NotApplicable.ContractDiffers("a rig"))) {
            harness(DecoratingJoinerLoom(InMemoryLoom(), ::SeamThatLeavesWithoutSaying), declared)
                .runSurvivorStopsAdvertisingADepartedPeer(this)
        }
    }

    @Test
    fun aGapOverASurvivorThatNoticesIsRefused(): TestResult = runTest {
        for (declared in listOf(GAP, ObligationDeclaration.NotApplicable.ContractDiffers("a rig"))) {
            val failure = assertFailsWith<AssertionError> {
                harness(InMemoryLoom(), declared).runSurvivorStopsAdvertisingADepartedPeer(this)
            }
            assertRedOn("this survivor did notice", failure)
        }
    }

    @Test
    fun aSurvivorThatNoticesPassesUnderTheDefault(): TestResult = runTest {
        harness(InMemoryLoom(), ObligationDeclaration.Proven).runSurvivorStopsAdvertisingADepartedPeer(this)
    }

    @Test
    fun nobodyMaySayThatAPeerCannotLeave(): TestResult = runTest {
        val failure = assertFailsWith<AssertionError> {
            harness(InMemoryLoom(), ObligationDeclaration.NotApplicable.NotConstructible("a rig"))
                .runSurvivorStopsAdvertisingADepartedPeer(this)
        }
        assertRedOn("every harness can close a seam", failure)
    }

    private fun harness(loom: Loom, declared: ObligationDeclaration): SeamConformanceSuite = object : SeamConformanceSuite() {
        override fun newLoomPair(): Pair<Loom, Loom> = loom to loom
        override fun joinerRosterOrigin(): JoinerRosterOrigin = JoinerRosterOrigin.FilledByConstruction("a rig over one InMemoryLoom")
        override fun peerLossDeclaration(): ObligationDeclaration = declared
    }

    /** Its close ends this end only, as closing one mux channel does. */
    private class SeamThatLeavesWithoutSaying(delegate: Seam) : Seam by delegate {
        private val _state = MutableStateFlow<SeamState>(SeamState.Woven)
        override val state: StateFlow<SeamState> = _state
        override suspend fun close(reason: CloseReason) {
            _state.value = SeamState.Torn(reason)
        }
    }

    private companion object {
        val GAP = ObligationDeclaration.Gap("https://github.com/tractat-us/kuilt/issues/2665")
    }
}
