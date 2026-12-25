@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.scale

import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.gossip.FullFanout
import us.tractat.kuilt.gossip.GossipSeam
import us.tractat.kuilt.gossip.RandomKRegular
import us.tractat.kuilt.gossip.TopologyPolicy
import us.tractat.kuilt.gossip.recommendedActiveViewSize
import us.tractat.kuilt.liveness.HeartbeatConfig
import us.tractat.kuilt.core.Swatch
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.ZERO
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant

/**
 * Scaling measurement for the partial-mesh broadcast (gossip Phase 4, #659): a single
 * [GossipSeam.broadcast] under [RandomKRegular] disseminates across the overlay with **per-node fan-out ≈ k**
 * (`recommendedActiveViewSize`), bounded independently of N — versus a full mesh, whose
 * per-node flood fan-out would be N−1. This is the O(N)→O(k) broadcast win on the same
 * published `:kuilt-scale` harness the CRDT-zoo tests use, mirroring the Phase-3
 * `relaySendCount ≤ N·k` bound (see `docs/gossip-mesh-design.md` → "Phase 3 as shipped").
 *
 * Wiring: a full-mesh in-memory base ([buildInMemoryMesh]) of [MeteredSeam]s, each wrapped
 * in a [GossipSeam] that floods via `base.sendTo` — so each metered seam's `sendTos` counts
 * exactly that node's gossip relay frames. Heartbeats are pushed out past the measurement
 * window (hour-scale config, millisecond-scale advance) so no liveness ping pollutes the
 * count, and `jitter = ZERO` makes the active view converge synchronously. Time is advanced
 * in bounded steps — **never `advanceUntilIdle`**, which would spin on the re-arming view
 * timers (repo determinism discipline).
 */
class GossipBroadcastScalingTest {

    private val noHeartbeat = HeartbeatConfig(interval = 1.hours, timeout = 1.hours, reconnectWindow = 1.hours)

    private data class FanOut(
        val n: Int,
        val k: Int,
        val viewSizes: List<Int>,
        val maxPerNode: Long,
        val total: Long,
        val reached: Int,
    )

    @Test
    fun broadcastFanOutIsKNotN() = runTest(UnconfinedTestDispatcher()) {
        val results = listOf(10, 20, 40).map { n -> broadcastOnce(n) { RandomKRegular(it) } }
        results.forEach { r ->
            assertTrue(r.viewSizes.all { it == r.k }, "N=${r.n}: each node holds k=${r.k} active neighbours, was ${r.viewSizes}")
        }

        println("\n=== Gossip broadcast fan-out (one broadcast, dissemination across the overlay) ===")
        results.forEach { r ->
            println("  N=${r.n} k=${r.k}: maxPerNodeFanOut=${r.maxPerNode} totalRelaySends=${r.total} " +
                "reached=${r.reached}/${r.n - 1} (full-mesh per-node flood would be N-1=${r.n - 1})")
        }

        results.forEach { r ->
            // (1) Per-node fan-out is bounded by k — the O(k) claim. A full-mesh flood would be N-1.
            assertTrue(
                r.maxPerNode <= r.k.toLong(),
                "N=${r.n}: max per-node fan-out ${r.maxPerNode} must be ≤ k=${r.k} (full-mesh would be ${r.n - 1})",
            )
            // (2) Total relay sends ≤ N·k — the Phase-3 sub-quadratic bound (vs full-mesh-flood N·(N-1)).
            assertTrue(
                r.total <= (r.n.toLong() * r.k),
                "N=${r.n}: total relay sends ${r.total} must be ≤ N·k=${r.n * r.k}",
            )
            // (3) Dissemination reaches every other node exactly once (single-delivery convergence).
            assertEquals(
                r.n - 1, r.reached,
                "N=${r.n}: broadcast must reach all ${r.n - 1} other nodes via the k-regular overlay",
            )
        }

        // (4) The scaling claim: per-node fan-out stays ~k as N quadruples (10→40), it does NOT
        // grow with N the way a full mesh (N-1: 9→39) would.
        val small = results.first { it.n == 10 }
        val large = results.first { it.n == 40 }
        assertTrue(
            large.maxPerNode <= large.k.toLong() && small.maxPerNode <= small.k.toLong(),
            "per-node fan-out must stay bounded by k as N grows (N=10 max=${small.maxPerNode}≤${small.k}, " +
                "N=40 max=${large.maxPerNode}≤${large.k}); full-mesh would be 9 → 39",
        )
    }

    /**
     * What the default costs on a full mesh, beside the sample it can be swapped for (#4400).
     *
     * Under [FullFanout] the origin sends N − 1 frames and each of the N − 1 receivers relays to
     * everyone but itself and the peer it heard from, so one broadcast is exactly (N − 1)² frames.
     */
    @Test
    fun relayedFramesPerBroadcastOnAFullMesh() = runTest(UnconfinedTestDispatcher()) {
        val rows = listOf(5, 10, 20, 40).map { n -> broadcastOnce(n) { FullFanout } to broadcastOnce(n) { RandomKRegular(it) } }

        println("\n=== Relayed frames per broadcast on a full mesh ===")
        rows.forEach { (all, sampled) ->
            println("  N=${all.n}: FullFanout=${all.total} RandomKRegular(k=${sampled.k})=${sampled.total}")
        }

        rows.forEach { (all, sampled) ->
            val others = (all.n - 1).toLong()
            assertEquals(others * others, all.total, "N=${all.n}: every link relays once each way, less the hop it came in on")
            assertEquals(all.n - 1, all.reached, "N=${all.n}: FullFanout reaches every other node")
            assertEquals(sampled.n - 1, sampled.reached, "N=${sampled.n}: the sample reaches every other node")
            assertTrue(sampled.total <= sampled.n.toLong() * sampled.k, "N=${sampled.n}: a sample sends at most N·k frames")
        }
    }

    /** One broadcast from node 0 over a full mesh of [n], each node relaying by its own [topology]. */
    private suspend fun TestScope.broadcastOnce(n: Int, topology: (Random) -> TopologyPolicy): FanOut {
        val clock = { Instant.fromEpochMilliseconds(testScheduler.currentTime) }

        // Bounded virtual-time flush: let view recompute (jitter=ZERO) and the multi-hop
        // relay cascade settle without ever hitting advanceUntilIdle.
        fun flush() = repeat(16) { testScheduler.advanceTimeBy(1); testScheduler.runCurrent() }

        val mesh = buildInMemoryMesh(n)
        val gossips = mesh.seams.mapIndexed { i, base ->
            val random = Random(1 + i)
            GossipSeam(
                base = base,
                random = random,
                clock = clock,
                config = noHeartbeat,
                jitter = ZERO..ZERO,
                topology = topology(random),
            )
        }
        gossips.forEach { it.start(backgroundScope) }
        // Collect each node's incoming so a relayed frame is actually delivered (and counted once).
        val delivered = MutableList(n) { 0 }
        gossips.forEachIndexed { i, g -> backgroundScope.launch { g.incoming.collect { delivered[i] = delivered[i] + 1 } } }
        flush()
        val viewSizes = gossips.map { it.activePeers.value.size }

        val before = mesh.peerMetrics().map { it.sendTos }
        gossips.first().broadcast(byteArrayOf(1, 2, 3))
        flush()
        val perNode = before.zip(mesh.peerMetrics().map { it.sendTos }) { b, a -> a - b }
        mesh.close()
        return FanOut(
            n = n,
            k = recommendedActiveViewSize(n),
            viewSizes = viewSizes,
            maxPerNode = perNode.max(),
            total = perNode.sum(),
            reached = delivered.drop(1).count { it == 1 }, // non-origin nodes that received it once
        )
    }
}
