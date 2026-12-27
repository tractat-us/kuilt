package us.tractat.kuilt.conformance

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.fabric.Connection
import us.tractat.kuilt.core.fabric.Mesh
import us.tractat.kuilt.core.fabric.hubMesh
import us.tractat.kuilt.core.fabric.peerMesh
import us.tractat.kuilt.test.fabric.OneSidedLink
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration

/** What the end that dials again does, for a [DeadLinkPair] of kuilt's own meshes. */
public enum class MeshReturn {
    /** Its seam lives on without the peer, and takes the new link: two servers, or a member of a larger mesh. */
    ON_THE_SAME_SEAM,

    /** Its seam ended with its only link, so it comes back with the same id and a new seam: a client of a hub. */
    ON_A_NEW_SEAM,
}

/**
 * A [DeadLinkPair] of two [Mesh]es, over any transport.
 *
 * @param links opens a link over the transport: the end of the peer that dials, then the other's.
 * @param drainBound the meshes' own. Shorten it where time is real.
 * @param over puts the seam under test on each mesh. The default is the mesh itself.
 */
public suspend fun meshDeadLinkPair(
    favours: Favours,
    comesBack: MeshReturn,
    drainBound: Duration,
    over: suspend (Mesh) -> Seam = { it },
    links: suspend () -> Pair<Connection, Connection>,
): DeadLinkPair {
    val dispatcher = requireNotNull(currentCoroutineContext()[ContinuationInterceptor]) { "no dispatcher in context" }
    return MeshPair(favours, comesBack, drainBound, over, links, dispatcher).also { it.start() }
}

private class MeshPair(
    favours: Favours,
    private val comesBack: MeshReturn,
    private val drainBound: Duration,
    private val over: suspend (Mesh) -> Seam,
    private val links: suspend () -> Pair<Connection, Connection>,
    private val dispatcher: CoroutineContext,
) : DeadLinkPair {
    private val awakeId = PeerId("awake")
    private val nonces = favours.nonces()
    private val asleepNonces = favours.nonces()
    private val opened = mutableListOf<Connection>()
    private lateinit var first: OneSidedLink
    private lateinit var awakeMesh: Mesh
    private lateinit var asleepMesh: Mesh
    override lateinit var awake: Seam
        private set
    override lateinit var asleep: Seam
        private set

    suspend fun start() {
        asleepMesh = hubMesh(PeerId("asleep"), emptyList(), dispatcher, asleepNonces, drainBound = drainBound)
        asleep = over(asleepMesh)
        if (comesBack == MeshReturn.ON_THE_SAME_SEAM) {
            awakeMesh = hubMesh(awakeId, emptyList(), dispatcher, nonces, drainBound = drainBound)
            awake = over(awakeMesh)
        }
        val (near, far) = links()
        opened += listOf(near, far)
        first = OneSidedLink(near, far)
        join(first.awake, first.asleep)
    }

    override suspend fun die() = first.die()

    override suspend fun dialAgain() {
        val (near, far) = links()
        opened += listOf(near, far)
        join(near, far)
    }

    private suspend fun join(near: Connection, far: Connection): Unit = coroutineScope {
        launch { asleepMesh.addLink(far) }
        when (comesBack) {
            MeshReturn.ON_THE_SAME_SEAM -> awakeMesh.addLink(near)
            MeshReturn.ON_A_NEW_SEAM -> {
                awakeMesh = peerMesh(awakeId, listOf(near), dispatcher, nonces, drainBound = drainBound)
                awake = over(awakeMesh)
            }
        }
    }

    override suspend fun release() {
        awake.close()
        asleep.close()
        // The dead link's own ends too: a dead end keeps its close to itself.
        opened.forEach { it.close() }
    }
}
