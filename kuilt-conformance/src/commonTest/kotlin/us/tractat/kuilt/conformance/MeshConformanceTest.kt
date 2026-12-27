package us.tractat.kuilt.conformance

import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.fabric.DEFAULT_MESH_DRAIN_BOUND
import us.tractat.kuilt.core.fabric.DEFAULT_MESH_STALL_BOUND
import us.tractat.kuilt.test.fabric.connectionPair
import us.tractat.kuilt.test.fabric.inMemoryMeshOfSize
import kotlin.time.Duration.Companion.seconds

/** The in-memory `meshSeam` satisfies the N-peer mesh contract. */
class MeshConformanceTest : MeshConformanceSuite() {
    override suspend fun newMeshOfSize(n: Int): List<Seam> = inMemoryMeshOfSize(n)

    override fun stalledMember(): StalledMember = StalledMember.IsLetGo(StallRig(patience = DEFAULT_MESH_STALL_BOUND * 2))

    /** Two hubs, whose seams live on without a peer. `TcpMeshConformanceTest` has the client that starts a new seam. */
    override fun deadLink(): DeadLink = DeadLink.KeepsThePeerOut(
        DeadLinkRig(step = DEFAULT_MESH_DRAIN_BOUND * 2, patience = 60.seconds) { favours ->
            meshDeadLinkPair(favours, MeshReturn.ON_THE_SAME_SEAM, DEFAULT_MESH_DRAIN_BOUND) { connectionPair() }
        },
        reason = "a mesh picks between two links by their nonces alone (#4543)",
    )
}
