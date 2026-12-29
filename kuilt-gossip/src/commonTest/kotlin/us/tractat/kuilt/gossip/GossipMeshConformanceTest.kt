package us.tractat.kuilt.gossip

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first
import us.tractat.kuilt.conformance.DeadLink
import us.tractat.kuilt.conformance.DeadLinkRig
import us.tractat.kuilt.conformance.LateLoser
import us.tractat.kuilt.conformance.MeshConformanceSuite
import us.tractat.kuilt.conformance.MeshReturn
import us.tractat.kuilt.conformance.RedialInDoubt
import us.tractat.kuilt.conformance.StallRig
import us.tractat.kuilt.conformance.StalledMember
import us.tractat.kuilt.conformance.meshDeadLinkPair
import us.tractat.kuilt.conformance.meshStrangers
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.fabric.Connection
import us.tractat.kuilt.core.fabric.DEFAULT_MESH_DRAIN_BOUND
import us.tractat.kuilt.core.fabric.DEFAULT_MESH_STALL_BOUND
import us.tractat.kuilt.core.fabric.Mesh
import us.tractat.kuilt.core.fabric.peerMesh
import us.tractat.kuilt.test.fabric.HoldableConnection
import us.tractat.kuilt.test.fabric.connectionPair
import kotlin.coroutines.ContinuationInterceptor
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** A full mesh of [GossipSeam]s, each over a `peerMesh` of its own in-memory links. */
class GossipMeshConformanceTest : MeshConformanceSuite() {
    private val overlays = mutableListOf<Job>()

    /** The first member's link to the second, which is the one the suite stops reading on. */
    private var toTheMember: HoldableConnection? = null

    @AfterTest
    fun stopTheOverlays() = overlays.forEach { it.cancel() }

    override suspend fun newMeshOfSize(n: Int): List<Seam> = coroutineScope {
        val dispatcher = requireNotNull(currentCoroutineContext()[ContinuationInterceptor]) { "no dispatcher in context" }
        val links = List(n) { mutableListOf<Connection>() }
        for (i in 0 until n) for (j in i + 1 until n) {
            val (atI, atJ) = connectionPair()
            val held = HoldableConnection(atI)
            if (i == 0 && j == 1) toTheMember = held
            links[i] += held
            links[j] += atJ
        }
        val bases = links.mapIndexed { i, ends -> async { peerMesh(PeerId("peer-$i"), ends, dispatcher, Random(i)) } }.awaitAll()
        val seams = bases.mapIndexed { i, base ->
            val overlay = SupervisorJob().also { overlays += it }
            GossipSeam(base, Random(i), { Instant.fromEpochMilliseconds(0) }, jitter = Duration.ZERO..Duration.ZERO)
                .also { it.start(CoroutineScope(dispatcher + overlay)) }
        }
        seams.forEach { seam -> seam.activePeers.first { it.size == n - 1 } }
        seams
    }

    override fun stalledMember(): StalledMember {
        val link = requireNotNull(toTheMember) { "read after the mesh is built" }
        return StalledMember.IsLetGo(
            StallRig(patience = DEFAULT_MESH_STALL_BOUND * 2, stop = { _, _ -> link.hold() }, release = { link.releaseAll() }),
        )
    }

    /** The links are the mesh's below, and so is the choice between two of them. */
    override fun deadLink(): DeadLink = DeadLink.LetsThePeerBack(
        DeadLinkRig(
            MeshReturn.entries.toSet(), step = DEFAULT_MESH_DRAIN_BOUND * 2, patience = 60.seconds, inDoubt = RedialInDoubt.Wins,
            lateLoser = LateLoser.KeepsTheOrder,
            strangers = { favours -> meshStrangers(favours, DEFAULT_MESH_DRAIN_BOUND, over = ::gossiping) { connectionPair() } },
        ) { favours, comesBack ->
            meshDeadLinkPair(favours, comesBack, DEFAULT_MESH_DRAIN_BOUND, over = ::gossiping) { connectionPair() }
        },
    )

    private suspend fun gossiping(base: Mesh): Seam {
        val dispatcher = requireNotNull(currentCoroutineContext()[ContinuationInterceptor]) { "no dispatcher in context" }
        val overlay = SupervisorJob().also { overlays += it }
        return GossipSeam(base, Random(1), { Instant.fromEpochMilliseconds(0) }, jitter = Duration.ZERO..Duration.ZERO)
            .also { it.start(CoroutineScope(dispatcher + overlay)) }
    }
}
