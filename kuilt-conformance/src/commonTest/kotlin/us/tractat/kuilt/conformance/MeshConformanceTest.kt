package us.tractat.kuilt.conformance

import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.fabric.DEFAULT_MESH_DRAIN_BOUND
import us.tractat.kuilt.core.fabric.DEFAULT_MESH_STALL_BOUND
import us.tractat.kuilt.test.fabric.connectionPair
import us.tractat.kuilt.test.fabric.inMemoryMeshOfSize
import kotlin.time.Duration.Companion.seconds

/** The in-memory `peerMesh` satisfies the N-peer mesh contract. */
class MeshConformanceTest : MeshConformanceSuite() {
    override suspend fun newMeshOfSize(n: Int): List<Seam> = inMemoryMeshOfSize(n)

    override fun stalledMember(): StalledMember = StalledMember.IsLetGo(StallRig(patience = DEFAULT_MESH_STALL_BOUND * 2))

    override fun deadLink(): DeadLink = DeadLink.LetsThePeerBack(
        DeadLinkRig(
            MeshReturn.entries.toSet(), step = DEFAULT_MESH_DRAIN_BOUND * 2, patience = 60.seconds, inDoubt = RedialInDoubt.Wins, lateLoser = LateLoser.KeepsTheOrder,
            strangers = { favours -> meshStrangers(favours, DEFAULT_MESH_DRAIN_BOUND) { connectionPair() } },
        ) { favours, comesBack ->
            meshDeadLinkPair(favours, comesBack, DEFAULT_MESH_DRAIN_BOUND) { connectionPair() }
        },
    )
}
