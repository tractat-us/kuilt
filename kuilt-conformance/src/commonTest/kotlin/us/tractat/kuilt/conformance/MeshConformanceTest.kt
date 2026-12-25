package us.tractat.kuilt.conformance

import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.test.fabric.inMemoryMeshOfSize
import kotlin.time.Duration.Companion.seconds

/** The in-memory `meshSeam` satisfies the N-peer mesh contract. */
class MeshConformanceTest : MeshConformanceSuite() {
    override suspend fun newMeshOfSize(n: Int): List<Seam> = inMemoryMeshOfSize(n)

    override fun stalledMember(): StalledMember = StalledMember.FallsShort(
        StallRig(patience = 60.seconds),
        holdsUpTheOthers = true,
        staysInPeers = true,
        reason = "MeshSeam.broadcast sends to one link after another, and nothing limits how long a send waits (#4402)",
    )
}
