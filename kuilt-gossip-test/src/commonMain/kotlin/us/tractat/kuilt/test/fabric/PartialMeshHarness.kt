package us.tractat.kuilt.test.fabric

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.fabric.Connection
import us.tractat.kuilt.core.fabric.LinkMemory
import us.tractat.kuilt.core.fabric.Mesh
import us.tractat.kuilt.core.fabric.peerMesh
import us.tractat.kuilt.gossip.FullFanout
import us.tractat.kuilt.gossip.GossipSeam
import us.tractat.kuilt.gossip.RandomKRegular
import us.tractat.kuilt.gossip.RelayPolicy
import us.tractat.kuilt.gossip.TopologyPolicy
import kotlin.coroutines.ContinuationInterceptor
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Instant

/**
 * Which devices of a partial mesh link directly: [size] devices, indexed `0 until size`, and an
 * undirected set of links. A device two links away is not linked, the way a phone across the room
 * is out of a nearby link's range while one in between can still reach both.
 *
 * A link has no direction: `(2, 1)` and `(1, 2)` name the same one, and [edges] holds each link once,
 * smaller index first. Remove one with [without], which accepts either order.
 */
public class MeshShape(
    public val size: Int,
    edges: Set<Pair<Int, Int>>,
) {
    /** Each link once, as `(smaller, larger)`. */
    public val edges: Set<Pair<Int, Int>> = edges.map { (i, j) -> minOf(i, j) to maxOf(i, j) }.toSet()

    init {
        require(size >= 1) { "a mesh needs at least one device, was $size" }
        this.edges.forEach { (i, j) ->
            require(i != j) { "a link must join two devices, was ($i, $j)" }
            require(i >= 0 && j < size) { "link ($i, $j) is outside 0 until $size" }
        }
    }

    /** This shape less the link between [i] and [j], in either order; refuses a link that is not there. */
    public fun without(i: Int, j: Int): MeshShape {
        val link = minOf(i, j) to maxOf(i, j)
        require(link in edges) { "there is no link ($i, $j) to remove" }
        return MeshShape(size, edges - link)
    }

    public companion object {
        /** Every device links to every other. */
        public fun full(n: Int): MeshShape =
            MeshShape(n, (0 until n).flatMap { i -> (i + 1 until n).map { i to it } }.toSet())

        /** `0 — 1 — … — (n-1)`: each device links only to the ones beside it. */
        public fun line(n: Int): MeshShape = MeshShape(n, (0 until n - 1).map { it to it + 1 }.toSet())

        /**
         * Two cliques of [clusterSize] devices joined through one bridge device.
         *
         * Cluster A is `0 until clusterSize`, cluster B is `clusterSize until 2 * clusterSize`, and
         * the bridge is the last index, `2 * clusterSize`. The bridge links to the last device of A
         * and the first device of B, so device `0` and device `2 * clusterSize - 1` are the far ends,
         * four hops apart for any `clusterSize >= 2`.
         */
        public fun bridgedClusters(clusterSize: Int): MeshShape {
            require(clusterSize >= 1) { "a cluster needs at least one device, was $clusterSize" }
            val bridge = 2 * clusterSize
            fun clique(range: IntRange) = range.flatMap { i -> range.filter { it > i }.map { i to it } }
            val edges = clique(0 until clusterSize) +
                clique(clusterSize until bridge) +
                listOf(clusterSize - 1 to bridge, clusterSize to bridge)
            return MeshShape(bridge + 1, edges.toSet())
        }
    }
}

/**
 * A started in-memory partial mesh: one [GossipSeam] per device in [seams], index-aligned with the
 * [MeshShape] it was built from. Device i is `PeerId("device-i")`.
 */
public class GossipMesh internal constructor(
    public val seams: List<GossipSeam>,
    private val bases: List<Mesh>,
) {
    /**
     * Links device [i] to device [j] after construction, the way a device that walks into range
     * forms a new nearby link. Both ends handshake at once; returns when both have admitted it.
     */
    public suspend fun link(i: Int, j: Int) {
        require(i != j) { "a link must join two devices, was ($i, $j)" }
        require(i in seams.indices && j in seams.indices) { "link ($i, $j) is outside 0 until ${seams.size}" }
        require(seams[j].selfId !in seams[i].peers.value) { "devices $i and $j are already linked" }
        val (atI, atJ) = connectionPair()
        coroutineScope {
            launch { bases[i].addLink(atI) }
            launch { bases[j].addLink(atJ) }
        }
    }
}

/**
 * Builds [shape] over in-memory [connectionPair] links: one [peerMesh] per device holding only its
 * own links, each wrapped in a [GossipSeam] and [started][GossipSeam.start] on the receiver scope.
 * So each device's [GossipSeam.peers] is its direct links, and a broadcast crosses the mesh only
 * through [GossipSeam]'s relay.
 *
 * [topology] makes each device's [TopologyPolicy] from that device's own seeded random; the default
 * is [GossipSeam]'s own, [FullFanout], which relays to every link. Pass `{ RandomKRegular(it) }` to
 * sample instead ([RandomKRegular]), which on a partial mesh can leave a device with no relay.
 *
 * [relay] makes the [RelayPolicy] of the device at an index; the default is [GossipSeam]'s own.
 *
 * Every handshake runs concurrently, because each end of a link waits on the other's preamble. A
 * device with no links starts as an empty, woven peer mesh, ready for [GossipMesh.link].
 *
 * The liveness clock is frozen at the epoch, as in [inMemoryStarOf], so no heartbeat detector ever
 * times a link out, and the view-recompute jitter is zero, so the active view follows the roster at
 * once.
 */
public suspend fun CoroutineScope.inMemoryGossipMeshOf(
    shape: MeshShape,
    random: Random = Random(0L),
    topology: (Random) -> TopologyPolicy = { FullFanout },
    relay: (Int) -> RelayPolicy = { RelayPolicy.InOrder },
): GossipMesh {
    val dispatcher = requireNotNull(currentCoroutineContext()[ContinuationInterceptor]) {
        "weave/handshake: no dispatcher (ContinuationInterceptor) in coroutine context"
    }
    val clock: () -> Instant = { Instant.fromEpochMilliseconds(0) }
    val connections = List(shape.size) { mutableListOf<Connection>() }
    shape.edges.sortedWith(compareBy({ it.first }, { it.second })).forEach { (i, j) ->
        val (atI, atJ) = connectionPair()
        connections[i] += atI
        connections[j] += atJ
    }
    val seeds = List(shape.size) { random.nextLong() to random.nextLong() }
    val bases = coroutineScope {
        (0 until shape.size).map { i ->
            async { peerMesh(LinkMemory(PeerId("device-$i")), connections[i], dispatcher, Random(seeds[i].first)) }
        }.awaitAll()
    }
    val seams = bases.mapIndexed { i, base ->
        val seamRandom = Random(seeds[i].second)
        GossipSeam(
            base,
            seamRandom,
            clock,
            jitter = Duration.ZERO..Duration.ZERO,
            topology = topology(seamRandom),
            relay = relay(i),
        ).also { it.start(this) }
    }
    return GossipMesh(seams, bases)
}
