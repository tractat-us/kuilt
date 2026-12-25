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
import us.tractat.kuilt.conformance.MeshConformanceSuite
import us.tractat.kuilt.conformance.StallRig
import us.tractat.kuilt.conformance.StalledMember
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.fabric.Connection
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
        return StalledMember.FallsShort(
            StallRig(
                patience = 60.seconds,
                sendsHeld = { link.parkedSends },
                stop = { _, _ -> link.hold() },
                release = { link.releaseAll() },
            ),
            holdsUpTheOthers = false,
            staysInPeers = true,
            reason = "each neighbour has its own queue (#4482), but `peers` is the base's, and MeshSeam lets nobody go for a stall (#4402)",
        )
    }
}
