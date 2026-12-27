package us.tractat.kuilt.session

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import us.tractat.kuilt.conformance.ObligationDeclaration
import us.tractat.kuilt.conformance.SingleSeamConformanceSuite
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.Swatch

/** The view of one peer that a heartbeat detector is given. */
class SessionPerPeerSeamSingleSeamConformanceTest : SingleSeamConformanceSuite() {
    override suspend fun wrap(under: Seam, far: PeerId, scope: TestScope): Seam {
        val frames = MutableSharedFlow<Swatch>(replay = 16)
        scope.backgroundScope.launch { under.incoming.collect(frames) }
        return PerPeerSeam(SendOnlySeam(under), far, frames)
    }

    override fun closeDeclaration() = NOT_ITS_SEAM
    override fun incomingEndDeclaration() = NOT_ITS_SEAM

    private companion object {
        val NOT_ITS_SEAM = ObligationDeclaration.NotApplicable.ContractDiffers(
            "a view for one heartbeat detector: whoever holds the seam closes it, and the frames come from a shared flow",
        )
    }
}
