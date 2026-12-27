package us.tractat.kuilt.cluster

import kotlinx.coroutines.test.TestScope
import us.tractat.kuilt.conformance.ObligationDeclaration
import us.tractat.kuilt.conformance.SingleSeamConformanceSuite
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam

/** [ManagedSeam] over its first backing seam. [ManagedSeamRosterTest] covers what a swap does. */
class ManagedSeamSingleSeamConformanceTest : SingleSeamConformanceSuite() {
    override suspend fun wrap(under: Seam, far: PeerId, scope: TestScope): Seam =
        ManagedSeam(scope.backgroundScope, under.selfId).also { it.swap(under) }

    override fun closeDeclaration() = OUTLIVES_ITS_SEAM
    override fun incomingEndDeclaration() = OUTLIVES_ITS_SEAM
    override fun tearDeclaration() = OUTLIVES_ITS_SEAM
    override fun refusalDeclaration() = ObligationDeclaration.NotApplicable.ContractDiffers(
        "a send while the entry server is being replaced is dropped, and raft sends it again",
    )

    private companion object {
        val OUTLIVES_ITS_SEAM = ObligationDeclaration.NotApplicable.ContractDiffers(
            "it is there so that a raft node survives the loss of the seam underneath, so it never tears",
        )
    }
}
