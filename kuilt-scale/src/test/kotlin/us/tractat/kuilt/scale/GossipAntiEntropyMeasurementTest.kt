@file:OptIn(
    kotlinx.serialization.ExperimentalSerializationApi::class,
    kotlinx.coroutines.ExperimentalCoroutinesApi::class,
)

package us.tractat.kuilt.scale

import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.cbor.Cbor
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.crdt.GSet
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.gossip.GossipSeam
import us.tractat.kuilt.gossip.RandomKRegular
import us.tractat.kuilt.liveness.HeartbeatConfig
import us.tractat.kuilt.quilter.MonotonicMillis
import us.tractat.kuilt.quilter.QuiltMessage
import us.tractat.kuilt.quilter.Quilter
import us.tractat.kuilt.quilter.QuilterConfig
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.ZERO
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

/**
 * Read-only measurement pass for two **trigger-gated** anti-entropy follow-ups
 * (`docs/gossip-mesh-design.md`; gossip epic). These measurements quantify *when* each starts to
 * pay for itself, so a number justifies the work before it is built — and so a future regression
 * past the trigger stays visible.
 *
 * **#663 — digest-gated reconcile: SHIPPED as #1955.** [Quilter]'s anti-entropy backstop used to
 * ship the **entire** CRDT state (`QuiltMessage.FullState`) to one random peer every round,
 * regardless of how little changed, and this suite is where that cost was quantified: bytes/round
 * scaled with *state* size, not *delta* size. The tick now ships a `QuiltMessage.RootDigest` — a
 * 64-bit hash of the state plus the sender's own-delta high-water — and the recipient asks for the
 * state only when the roots differ. [reconcileBytesPerRoundStayFlatAsStateGrows] measures what that
 * leaves — the same sweep over state size, now asserting the *inversion*: the frame the tick emits
 * does not track state size at all. It measures the **sender's half** only (see
 * [singleReconcilerMesh]); the whole round adds the matched peer's ack.
 *
 * **#664 — anti-entropy fanout / scheduling.** Still unbuilt by design: fanout = 1 is correct at
 * the tens–low-hundreds target scale. Reconcile picks **one** uniform-random peer per round, so a
 * node's worst-case time to make first contact with *every* peer is a coupon-collector tail
 * ≈ `(N-1)·H(N-1) ≈ N ln N` rounds. [firstContactLatencyIsCouponCollectorTail] measures that round
 * count as N grows.
 *
 * Determinism mirrors the sibling scaling tests: [UnconfinedTestDispatcher], per-peer seeded
 * RNG, heartbeats pushed past the window, `jitter = ZERO` for synchronous view convergence,
 * bounded virtual-time advance — never `advanceUntilIdle` (the view/anti-entropy timers
 * re-arm forever).
 */
class GossipAntiEntropyMeasurementTest {

    /** The one node in [singleReconcilerMesh] that holds a replica; [buildInMemoryMesh] names it. */
    private val originPeer = PeerId("peer-0")

    private val noHeartbeat = HeartbeatConfig(interval = 1.hours, timeout = 1.hours, reconnectWindow = 1.hours)
    private val antiEntropyInterval = 50.milliseconds
    private val quilterCfg = QuilterConfig(expectVirtualTime = true, antiEntropyInterval = antiEntropyInterval)

    /**
     * Builds N gossip nodes over a metered full mesh and gives **only node 0** a [Quilter]
     * (initialised to [initialState]). With a single replicator the only point-to-point
     * traffic is that node's anti-entropy reconciles — one `QuiltMessage.RootDigest` to one
     * random peer per round — so the metered seams isolate exactly the reconcile cost and
     * contact pattern.
     *
     * The peers hold no replica, so none of them ever answers: no `QuiltMessage.FullStateRequest`
     * when the roots differ, and no `QuiltMessage.Ack` when they match. What the meter reads is
     * therefore the **sender's half** of a round — one digest out, nothing back.
     *
     * That is exactly the quantity #663 was about (reconcile cost as a function of state size), and
     * it is what this suite asserts on. It is **not** the whole cost of a converged round: in
     * production a matched peer acks the digest's `upThrough`, so a real round is digest-out *plus*
     * ack-back, ~2x this figure. `MerkleDigestCostModelTest.convergedRoundShipsADigestNotTheState`
     * meters the whole round on a mesh whose nodes have all written; quote that one for a total.
     * Giving these peers replicas would answer the same question at more moving parts, so the
     * division of labour stands.
     */
    private suspend fun TestScope.singleReconcilerMesh(
        n: Int,
        initialState: GSet<String>,
    ): Pair<InMemoryMesh, Quilter<GSet<String>>> {
        val clock = { Instant.fromEpochMilliseconds(testScheduler.currentTime) }
        fun flush() = repeat(32) { testScheduler.advanceTimeBy(1); testScheduler.runCurrent() }

        val mesh = buildInMemoryMesh(n)
        val gossips = mesh.seams.mapIndexed { i, base ->
            val random = Random(1 + i)
            GossipSeam(
                base = base,
                random = random,
                clock = clock,
                config = noHeartbeat,
                jitter = ZERO..ZERO,
                topology = RandomKRegular(random),
            )
        }
        gossips.forEach { it.start(backgroundScope) }
        flush()

        val origin = Quilter(
            seam = gossips[0],
            initial = initialState,
            valueSerializer = GSet.serializer(String.serializer()),
            scope = backgroundScope,
            config = quilterCfg,
            clock = MonotonicMillis { testScheduler.currentTime },
            random = Random(100),
        )
        flush()

        // Each peer states, once, that it is on a build that can read a digest (#2006). The origin
        // now ships the whole state to any peer that has never sent it one — a peer that emits
        // nothing at all is indistinguishable from a build predating #1955, which is exactly what
        // that fallback is for. These peers hold no replica and so would never emit a digest on
        // their own, and without this the sweep below would price the fallback rather than the
        // digest it exists to price. The frame goes in through the origin's real decode/dispatch
        // path, and lands before any meter opens.
        (1 until n).forEach { i -> mesh.seams[i].sendTo(originPeer, capabilityProof(PeerId("peer-$i"))) }
        flush()
        return mesh to origin
    }

    /**
     * A [QuiltMessage.RootDigest] as a current-build peer's own anti-entropy tick would emit.
     *
     * The root is a placeholder the origin's real root will not match, so the origin answers with a
     * [QuiltMessage.FullStateRequest] — which it holds no grant for and drops. That is deliberate:
     * the frame's only job here is to prove capability, and a mismatch keeps it from pulling state
     * that would land in the setup phase for no reason.
     */
    private fun capabilityProof(peer: PeerId): ByteArray =
        Cbor.encodeToByteArray(
            QuiltMessage.serializer(GSet.serializer(String.serializer())),
            QuiltMessage.RootDigest<GSet<String>>(sender = ReplicaId(peer.value), root = 0L, upThrough = 0L),
        )

    private fun gsetOf(size: Int): GSet<String> {
        var acc = GSet.empty<String>()
        repeat(size) { acc = acc.piece(acc.add("element-with-a-realistic-id-$it").delta) }
        return acc
    }

    @Test
    fun reconcileBytesPerRoundStayFlatAsStateGrows() = runTest(UnconfinedTestDispatcher()) {
        val n = 20
        val rounds = 20
        val sizes = listOf(1, 50, 200)

        data class Row(val stateSize: Int, val bytesPerRound: Long)
        val results = sizes.map { stateSize ->
            val (mesh, _) = singleReconcilerMesh(n, gsetOf(stateSize))
            val before = mesh.clusterMetrics().totalBytesOut
            repeat(rounds) { testScheduler.advanceTimeBy(antiEntropyInterval.inWholeMilliseconds); testScheduler.runCurrent() }
            val perRound = (mesh.clusterMetrics().totalBytesOut - before) / rounds
            mesh.close()
            Row(stateSize, perRound)
        }

        println("\n=== #663 (shipped as #1955): anti-entropy reconcile bytes/round vs CRDT state size (N=$n, digest push) ===")
        println("  (sender's half only — these peers hold no replica, so nothing is acked back)")
        results.forEach { println("  GSet(${it.stateSize} elems): ${it.bytesPerRound} bytes/round out (root digest shipped, change was 0)") }
        val small = results.first { it.stateSize == 1 }
        val large = results.first { it.stateSize == 200 }
        println("  ratio 200:1 elems = ${large.bytesPerRound.toDouble() / small.bytesPerRound} (~200x before #1955; the round no longer carries the state)")

        // The inversion #1955 bought, and the reason this assertion reads the way it does. It used
        // to be `large > small * 10`, and it held: at quiescence (zero change) a 200-element CRDT
        // shipped ~200x the bytes a 1-element one did, *every round*, because the round carried the
        // whole state. A round now carries a 64-bit root hash plus a sequence number, so cost is
        // driven by neither state size nor change size — the peer asks for the state only when the
        // roots disagree. #663's trigger ("average CRDT state exceeds a threshold") is retired with
        // it: there is no longer a state size at which a *converged* round gets expensive.
        assertTrue(
            large.bytesPerRound < small.bytesPerRound * 2,
            "a converged reconcile must not scale with state size (200-elem=${large.bytesPerRound} vs 1-elem=${small.bytesPerRound} bytes/round)",
        )
    }

    @Test
    fun firstContactLatencyIsCouponCollectorTail() = runTest(UnconfinedTestDispatcher()) {
        val sizes = listOf(10, 20, 40)
        val maxRounds = 2000

        data class Row(val n: Int, val rounds: Int, val couponEstimate: Int)
        val results = sizes.map { n ->
            val (mesh, _) = singleReconcilerMesh(n, gsetOf(1))
            val nonOrigin = (1 until n)
            val contacted = mutableSetOf<Int>()
            var prev = mesh.peerMetrics().map { it.framesIn }
            var roundsToAll = -1
            for (round in 1..maxRounds) {
                testScheduler.advanceTimeBy(antiEntropyInterval.inWholeMilliseconds); testScheduler.runCurrent()
                val now = mesh.peerMetrics().map { it.framesIn }
                nonOrigin.forEach { if (now[it] > prev[it]) contacted += it }
                prev = now
                if (contacted.size == nonOrigin.count()) { roundsToAll = round; break }
            }
            mesh.close()
            // Coupon-collector expectation to collect all (N-1) "coupons" with fanout=1.
            val coupons = n - 1
            val estimate = (coupons * (1..coupons).sumOf { 1.0 / it }).toInt()
            Row(n, roundsToAll, estimate)
        }

        println("\n=== #664: anti-entropy first-contact latency (fanout=1, one reconciler) ===")
        results.forEach {
            println("  N=${it.n}: ${it.rounds} rounds to contact all ${it.n - 1} peers (coupon-collector ≈ ${it.couponEstimate})")
        }

        results.forEach { r ->
            assertTrue(r.rounds in 1..maxRounds, "N=${r.n}: must reach all peers within $maxRounds rounds (was ${r.rounds})")
        }
        // The tail grows super-linearly in N — the cost #664 targets with fanout>1 / LRU scheduling.
        val small = results.first { it.n == 10 }
        val large = results.first { it.n == 40 }
        assertTrue(
            large.rounds > small.rounds,
            "first-contact latency must grow with N (N=10:${small.rounds} → N=40:${large.rounds} rounds)",
        )
    }

    @Test
    fun couponEstimateSanity() {
        // A non-coroutine guard that the coupon-collector framing in the #664 measurement is right:
        // collecting C coupons one-uniform-draw-at-a-time takes ≈ C·H(C) draws.
        val c = 39
        val estimate = c * (1..c).sumOf { 1.0 / it }
        assertTrue(estimate.toInt() in 150..175, "C·H(C) for C=39 is ~166 rounds (was ${estimate.toInt()})")
    }
}
