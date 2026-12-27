package us.tractat.kuilt.session

import kotlinx.coroutines.test.TestScope
import us.tractat.kuilt.conformance.SingleSeamConformanceSuite
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Principal
import us.tractat.kuilt.core.Seam

/** A seam that also says who the fabric attested the far end as. */
class PrincipalSeamSingleSeamConformanceTest : SingleSeamConformanceSuite() {
    override suspend fun wrap(under: Seam, far: PeerId, scope: TestScope): Seam = under.withPrincipal(Principal("someone"))
}
