@file:OptIn(
    kotlinx.serialization.ExperimentalSerializationApi::class,
    kotlinx.coroutines.ExperimentalCoroutinesApi::class,
)

package us.tractat.kuilt.quilter

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.cbor.Cbor
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.PeerNotConnected
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.crdt.GSet
import us.tractat.kuilt.gossip.GossipSeam
import us.tractat.kuilt.gossip.RandomKRegular
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.GossipMesh
import us.tractat.kuilt.test.fabric.MeshShape
import us.tractat.kuilt.test.fabric.inMemoryGossipMeshOf
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private val VALUE_SER = GSet.serializer(String.serializer())
private val MESSAGE_SER = QuiltMessage.serializer(VALUE_SER)

/**
 * The interval a lobby sets: a few seconds, and well above [GossipSeam.DEFAULT_REORDER_GRACE], so a
 * measured time can tell the next round from the end of the first-sight hold.
 */
private val LOBBY_ROUNDS = 5.seconds

/** Anti-entropy at its default, and at [LOBBY_ROUNDS]. `expectVirtualTime` is for this test's clock. */
private val DEFAULT_ROUNDS = QuilterConfig(expectVirtualTime = true)
private val FAST_ROUNDS = QuilterConfig(antiEntropyInterval = LOBBY_ROUNDS, expectVirtualTime = true)

/** The resolution of every measured time below: virtual time advances in steps this long. */
private const val STEP_MS = 100L

/**
 * How many anti-entropy rounds one hop may take before a test calls it stuck. A hop heals in a round
 * where the device that is ahead draws the one behind, about one round per link that device has, so
 * a hop takes a few rounds, not one. In the line and bridged shapes no device has more than three
 * links, so each round heals a hop with probability at least 1/3, and ten rounds leave a miss chance
 * under 2%. The seeds are fixed, so a run is deterministic and the bound is a margin.
 */
private const val ROUNDS_PER_HOP = 10

/**
 * [Quilter] over [us.tractat.kuilt.gossip.GossipSeam] on a partial mesh, the shape of a hostless
 * nearby lobby where not every device links to every other (#4389). Each test writes at one end and
 * watches the other end, under virtual time, and asserts convergence within a bound the
 * configuration implies.
 *
 * Three readings of the code are put to the test:
 * - `peers` lists direct links only ([peersListDirectLinksOnly]).
 * - A write crosses hops by [us.tractat.kuilt.gossip.GossipSeam]'s relay with no timer at all; a
 *   write made while there was no path crosses later only by anti-entropy, a few rounds per hop.
 * - An ack or resend to a device that is not a direct link fails, and nothing but a debug log says
 *   so ([aRelayedDeltaBehindAGapWaitsForAntiEntropyAtTheDefault]).
 *
 * The line and bridged shapes keep every device at three links or fewer, where the active view is
 * every link. [QuilterHubLeafTest] covers a device with more.
 */
class QuilterPartialMeshTest {

    @Test
    fun peersListDirectLinksOnly() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val line = backgroundScope.inMemoryGossipMeshOf(MeshShape.line(4))
        val clusters = backgroundScope.inMemoryGossipMeshOf(MeshShape.bridgedClusters(3))
        runCurrent()

        assertAll(
            { assertEquals(ids(0, 1), line.seams[0].peers.value, "a line's end sees only its neighbour") },
            { assertEquals(ids(2, 3), line.seams[3].peers.value, "the other end sees only its neighbour") },
            { assertEquals(ids(3, 4, 5, 6), clusters.seams[3].peers.value, "B's gateway sees its cluster and the bridge") },
            { assertEquals(ids(0, 1, 2), clusters.seams[0].peers.value, "A's far end sees only its cluster") },
        )
    }

    @Test
    fun relayCarriesAWriteAlongALineBeforeAnyRoundAtTheDefault() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        assertRelayCarries(MeshShape.line(4), from = 0, to = 3, DEFAULT_ROUNDS)
    }

    @Test
    fun relayCarriesAWriteAlongALineBeforeAnyRoundAtFiveSeconds() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        assertRelayCarries(MeshShape.line(4), from = 0, to = 3, FAST_ROUNDS)
    }

    @Test
    fun relayCarriesAWriteAcrossTheBridgeBeforeAnyRoundAtTheDefault() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        assertRelayCarries(MeshShape.bridgedClusters(3), from = 0, to = 5, DEFAULT_ROUNDS)
    }

    @Test
    fun relayCarriesAWriteAcrossTheBridgeBeforeAnyRoundAtFiveSeconds() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        assertRelayCarries(MeshShape.bridgedClusters(3), from = 0, to = 5, FAST_ROUNDS)
    }

    @Test
    fun aWriteMadeWhileTheClustersWereApartCrossesByAntiEntropyAtTheDefault() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) { assertBridgeHeals(DEFAULT_ROUNDS) }

    @Test
    fun aWriteMadeWhileTheClustersWereApartCrossesByAntiEntropyAtFiveSeconds() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) { assertBridgeHeals(FAST_ROUNDS) }

    @Test
    fun aRelayedDeltaBehindAGapWaitsForAntiEntropyAtTheDefault() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) { assertGapWaitsForAntiEntropy(DEFAULT_ROUNDS) }

    @Test
    fun aRelayedDeltaBehindAGapWaitsForAntiEntropyAtFiveSeconds() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) { assertGapWaitsForAntiEntropy(FAST_ROUNDS) }

    /**
     * A write on a settled mesh reaches the far end through the relay alone. The relay runs on no
     * timer, so the bound the configuration implies is zero virtual time: it lands before the first
     * anti-entropy round could fire, at any interval. The far end acks the delta to its writer,
     * which is not a direct link, so the ack fails; the writer needs no ack from it, because its
     * delta targets are its direct links.
     */
    private suspend fun TestScope.assertRelayCarries(shape: MeshShape, from: Int, to: Int, config: QuilterConfig) {
        val mesh = runCurrentAfter { backgroundScope.inMemoryGossipMeshOf(shape) }
        val far = SendFailureRecorder(mesh.seams[to])
        val lobby = lobbyOf(mesh, config, seamAt = { i -> if (i == to) far else mesh.seams[i] })
        lobby.settle()
        assertFalse(to in lobby.seams[from].peers.value.map { it.index }, "the far end must not be a direct link")

        lobby.write(from, "w")
        val elapsed = lobby.timeUntil(config.antiEntropyInterval) { "w" in lobby.state(to) }

        assertAll(
            { assertEquals(0L, elapsed, "the relay carries the write with no timer on its path") },
            {
                assertTrue(
                    PeerId("device-$from") to "Ack" in far.failures,
                    "the far end's ack to the writer, not a direct link, fails: ${far.failures}",
                )
            },
        )
    }

    /**
     * Two clusters with no bridge; a write in cluster A; then the bridge links to both. The write
     * reached A before the bridge existed, so no relay can carry it: the bridge and B's gateway learn
     * it from first-contact whole states, and the rest of B only from anti-entropy. So it must not
     * land before the first round after the link, and must land within [ROUNDS_PER_HOP] rounds.
     */
    private suspend fun TestScope.assertBridgeHeals(config: QuilterConfig) {
        val bridged = MeshShape.bridgedClusters(3)
        val bridge = bridged.size - 1
        val apart = bridged.without(2, bridge).without(3, bridge)
        val lobby = lobbyOf(runCurrentAfter { backgroundScope.inMemoryGossipMeshOf(apart) }, config)
        lobby.settle()

        lobby.write(0, "w")
        runCurrent()
        assertAll(
            { assertTrue("w" in lobby.state(2), "the write reached the rest of A") },
            { assertFalse("w" in lobby.state(5), "with no bridge, no path reaches B") },
        )

        lobby.mesh.link(2, bridge)
        lobby.mesh.link(3, bridge)
        val linkedAt = testScheduler.currentTime
        val elapsed = lobby.timeUntil(config.antiEntropyInterval * ROUNDS_PER_HOP) { "w" in lobby.state(5) }

        assertNotNull(elapsed, "B's far end converges within $ROUNDS_PER_HOP rounds")
        assertTrue(
            elapsed >= lobby.nextRoundAfter(linkedAt) - linkedAt,
            "B's far end must learn the write from an anti-entropy round, not before one ($elapsed ms)",
        )
    }

    /**
     * A line split between devices 1 and 2. Device 0 writes `w1`, the split heals, and device 3
     * learns `w1` from an anti-entropy whole state, which leaves its receive cursor for device 0
     * where it was. Device 0 then writes `w2`. Device 2 and device 3 first sight device 0's relay
     * frames mid-stream, so each [GossipSeam] holds `w2` for up to its reorder grace before
     * delivering it. Device 2 applies it; device 3 finds it one past a gap, holds it, and asks device
     * 0 to resend, which is not a direct link, so the request fails with [PeerNotConnected] and
     * nothing but a debug log says so. `w2` lands at device 3 only at the next anti-entropy round.
     *
     * The gap opens by construction whenever the interval is longer than the grace: `w2` is written
     * in the round that healed `w1`, nothing raises device 3's cursor between rounds, and the
     * two-second grace ends before the next round. `w2` then lands up to one interval later.
     */
    private suspend fun TestScope.assertGapWaitsForAntiEntropy(config: QuilterConfig) {
        check(config.antiEntropyInterval > GossipSeam.DEFAULT_REORDER_GRACE) { "the gap is forced only past the grace" }
        val (lobby, far) = healedSplitLine(config)
        lobby.write(0, "w2")
        val wroteAt = testScheduler.currentTime
        val relayed = lobby.timeUntil(GossipSeam.DEFAULT_REORDER_GRACE) { "w2" in lobby.state(2) }
        assertNotNull(relayed, "the relay carries w2 to device 2 within the first-sight reorder grace")
        assertAll(
            { assertFalse("w2" in lobby.state(3), "device 3 holds w2 behind the gap instead of applying it") },
            { assertTrue(PeerId("device-0") in far.failedResendsTo, "device 3's resend to device 0 failed: ${far.failures}") },
        )
        val held = lobby.timeUntil(config.antiEntropyInterval * ROUNDS_PER_HOP) { "w2" in lobby.state(3) }
        val elapsed = held?.let { it + relayed }

        assertNotNull(elapsed, "the held delta lands within $ROUNDS_PER_HOP rounds")
        assertTrue(
            elapsed >= lobby.nextRoundAfter(wroteAt) - wroteAt,
            "the held delta must land through an anti-entropy round, not before one ($elapsed ms)",
        )
    }

    /** The split line of [assertGapWaitsForAntiEntropy], up to the moment device 3 holds `w1`. */
    private suspend fun TestScope.healedSplitLine(config: QuilterConfig): HealedSplit {
        val split = MeshShape.line(4).without(1, 2)
        val mesh = runCurrentAfter { backgroundScope.inMemoryGossipMeshOf(split) }
        val far = SendFailureRecorder(mesh.seams[3])
        val lobby = lobbyOf(mesh, config, seamAt = { i -> if (i == 3) far else mesh.seams[i] })
        lobby.settle()

        lobby.write(0, "w1")
        runCurrent()
        assertAll(
            { assertTrue("w1" in lobby.state(1), "w1 reached device 1") },
            { assertFalse("w1" in lobby.state(2), "with the split, no path reaches device 2") },
        )
        mesh.link(1, 2)
        val firstHeal = lobby.timeUntil(config.antiEntropyInterval * ROUNDS_PER_HOP) { "w1" in lobby.state(3) }
        assertNotNull(firstHeal, "w1 crosses the one hop from device 2 to device 3 within $ROUNDS_PER_HOP rounds")
        return HealedSplit(lobby, far)
    }
}

/**
 * A device with more links than a sampled view holds (#4389 review, #4400). Device 0 is a hub in a
 * clique of five, so it has five links; device 5 is a leaf linked to the hub alone.
 *
 * By default a device relays to every link, so the leaf hears each write at once, whether its link
 * was there from the start or formed last. Neither default test names a topology.
 *
 * [RandomKRegular] is for a room whose members are all linked to each other, and the two tests that
 * pass it show why this is not one. It draws `recommendedActiveViewSize(6) = 4` of the hub's five
 * links, and nothing makes that draw symmetric, so the hub may leave the leaf out of its active view.
 * The leaf's only link then never relays to it, and every write reaches it by anti-entropy alone.
 *
 * Each test sweeps [SEEDS] and records, per seed, whether the leaf is in the hub's active view,
 * whether the hub's GC watermark is pinned after its own write, and how long a live write from
 * device 1 takes to reach the leaf.
 */
class QuilterHubLeafTest {

    @Test
    fun byDefaultTheLeafHearsEveryLiveWriteAtOnce() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        assertLeafHearsAtOnce(SEEDS.map { leafRun(it, leafLinksLast = false, build = DEFAULT_TOPOLOGY) })
    }

    @Test
    fun byDefaultALeafThatLinksLastHearsEveryLiveWriteAtOnce() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        assertLeafHearsAtOnce(SEEDS.map { leafRun(it, leafLinksLast = true, build = DEFAULT_TOPOLOGY) })
    }

    @Test
    fun underRandomKRegularALeafLeftOutHearsOnlyByAntiEntropy() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        assertLeftOutLeafWaitsForRounds(SEEDS.map { leafRun(it, leafLinksLast = false, build = SAMPLED_TOPOLOGY) })
    }

    /**
     * The hub's view keeps the neighbours it already holds and has no free slot, so a fifth link
     * that forms later is never drawn: the leaf is left out under every seed, not one in five.
     */
    @Test
    fun underRandomKRegularALeafThatLinksLastIsLeftOut() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val runs = SEEDS.map { leafRun(it, leafLinksLast = true, build = SAMPLED_TOPOLOGY) }
        assertAll(
            { assertTrue(runs.none { it.inView }, "a link that forms after the view is full is never drawn: $runs") },
            { assertLeftOutLeafWaitsForRounds(runs) },
        )
    }

    private fun assertLeafHearsAtOnce(runs: List<LeafRun>) = assertAll(
        { assertTrue(runs.all { it.inView }, "the hub relays to every link: $runs") },
        { assertTrue(runs.all { it.latencyMs == 0L }, "the relay carries every write at once: $runs") },
        { assertTrue(runs.none { it.hubGcPinned }, "every link acks the hub: $runs") },
    )

    private fun assertLeftOutLeafWaitsForRounds(runs: List<LeafRun>) {
        val out = runs.filterNot { it.inView }
        assertAll(
            { assertTrue(out.isNotEmpty(), "some seed must leave the leaf out, or this measures nothing: $runs") },
            { assertTrue(runs.filter { it.inView }.all { it.latencyMs == 0L }, "a leaf in view hears at once: $runs") },
            { assertTrue(out.all { it.hubGcPinned }, "a leaf left out never acks the hub's write: $out") },
            {
                assertTrue(
                    out.all { (it.latencyMs ?: Long.MAX_VALUE) > 0L },
                    "the relay never carries a write to a leaf left out: $out",
                )
            },
            { assertTrue(runs.all { it.latencyMs != null }, "every seed converges within the bound: $runs") },
        )
    }

    /** One seed of the hub-and-leaf shape, over the mesh [build] makes, at [LOBBY_ROUNDS]. */
    private suspend fun TestScope.leafRun(
        seed: Long,
        leafLinksLast: Boolean,
        build: MeshBuilder,
    ): LeafRun {
        val job = Job(backgroundScope.coroutineContext.job)
        val scope = CoroutineScope(backgroundScope.coroutineContext + job)
        try {
            val shape = if (leafLinksLast) HUB_WITH_LEAF.without(0, LEAF) else HUB_WITH_LEAF
            val mesh = runCurrentAfter { scope.build(shape, Random(seed)) }
            val lobby = lobbyOf(mesh, FAST_ROUNDS, scope = scope, seed = seed)
            lobby.settle()
            if (leafLinksLast) {
                mesh.link(0, LEAF)
                lobby.settle()
            }
            check(mesh.seams[0].peers.value.size == 6) { "the hub must have five links" }
            val inView = mesh.seams[LEAF].selfId in mesh.seams[0].activePeers.value

            lobby.write(0, "h")
            runCurrent()
            val pinned = lobby.quilters[0].universalAckFlow.value < 1L

            lobby.write(1, "w")
            val latency = lobby.timeUntil(FAST_ROUNDS.antiEntropyInterval * LEAF_ROUNDS) { "w" in lobby.state(LEAF) }
            return LeafRun(seed, inView, pinned, latency)
        } finally {
            job.cancel()
        }
    }
}

/** The hub-and-leaf shape of [QuilterHubLeafTest]: a clique of five around device 0, and device 5 on device 0 alone. */
private const val LEAF = 5
private val HUB_WITH_LEAF = MeshShape(6, (0 until 5).flatMap { i -> (i + 1 until 5).map { i to it } }.toSet() + (0 to LEAF))
private val SEEDS = (0L until 20L).toList()

private typealias MeshBuilder = suspend CoroutineScope.(MeshShape, Random) -> GossipMesh

/** Names no topology, so the runs over it measure the default. */
private val DEFAULT_TOPOLOGY: MeshBuilder = { shape, random -> inMemoryGossipMeshOf(shape, random) }
private val SAMPLED_TOPOLOGY: MeshBuilder =
    { shape, random -> inMemoryGossipMeshOf(shape, random, topology = { RandomKRegular(it) }) }

/**
 * Rounds a left-out leaf may take. Only a round of the hub's that draws the leaf, one in five, can
 * heal it, and the slowest of the 26 left-out runs measured took 45 rounds, so this is a margin over
 * a long tail rather than a bound the configuration fixes.
 */
private const val LEAF_ROUNDS = 200

private data class LeafRun(val seed: Long, val inView: Boolean, val hubGcPinned: Boolean, val latencyMs: Long?)

private data class HealedSplit(val lobby: Lobby, val far: SendFailureRecorder)

private fun ids(vararg indices: Int): Set<PeerId> = indices.map { PeerId("device-$it") }.toSet()

private val PeerId.index: Int get() = value.removePrefix("device-").toInt()

/** Runs [build] and lets every handshake it started finish. */
private inline fun <T> TestScope.runCurrentAfter(build: () -> T): T = build().also { runCurrent() }

/** One replica per device of [mesh], each a `GSet<String>` over that device's seam. */
private class Lobby(
    val mesh: GossipMesh,
    val seams: List<Seam>,
    val quilters: List<Quilter<GSet<String>>>,
    val config: QuilterConfig,
    val startedAt: Long,
    private val scope: TestScope,
) {
    fun state(i: Int): Set<String> = quilters[i].state.value.elements

    fun write(i: Int, value: String) = quilters[i].apply(GSet.empty<String>().add(value))

    /** Lets first contact finish everywhere, short of the first anti-entropy round. */
    fun settle() {
        scope.advanceTimeBy(STEP_MS)
        scope.runCurrent()
    }

    /** The first anti-entropy round any replica runs strictly after [t]: they all started at [startedAt]. */
    fun nextRoundAfter(t: Long): Long {
        val interval = config.antiEntropyInterval.inWholeMilliseconds
        return startedAt + ((t - startedAt) / interval + 1) * interval
    }

    /** Steps virtual time by [STEP_MS] until [done]; the milliseconds that took, or `null` past [limit]. */
    fun timeUntil(limit: Duration, done: () -> Boolean): Long? {
        val start = scope.testScheduler.currentTime
        scope.runCurrent()
        while (!done()) {
            if (scope.testScheduler.currentTime - start >= limit.inWholeMilliseconds) return null
            scope.advanceTimeBy(STEP_MS)
            scope.runCurrent()
        }
        return scope.testScheduler.currentTime - start
    }
}

private fun TestScope.lobbyOf(
    mesh: GossipMesh,
    config: QuilterConfig,
    seamAt: (Int) -> Seam = { mesh.seams[it] },
    scope: CoroutineScope = backgroundScope,
    seed: Long = 0L,
): Lobby {
    val seams = mesh.seams.indices.map(seamAt)
    val quilters = seams.mapIndexed { i, seam ->
        Quilter(
            seam = seam,
            initial = GSet.empty(),
            valueSerializer = VALUE_SER,
            scope = scope,
            config = config,
            clock = MonotonicMillis { testScheduler.currentTime },
            random = Random(100 + i + 1_000 * seed),
        )
    }
    return Lobby(mesh, seams, quilters, config, testScheduler.currentTime, this)
}

/**
 * Passes everything to [delegate] and records each `sendTo` that fails with [PeerNotConnected], by
 * the kind of [QuiltMessage] it carried. The test dispatcher is single-threaded, so the list needs
 * no lock.
 */
private class SendFailureRecorder(private val delegate: Seam) : Seam by delegate {
    val failures = mutableListOf<Pair<PeerId, String>>()

    val failedResendsTo: Set<PeerId> get() = failures.filter { it.second == "Resend" }.map { it.first }.toSet()

    override suspend fun sendTo(peer: PeerId, payload: ByteArray) {
        runCatchingCancellable { delegate.sendTo(peer, payload) }
            .onFailure { failure ->
                if (failure is PeerNotConnected) {
                    val kind = Cbor.decodeFromByteArray(MESSAGE_SER, payload)::class.simpleName ?: "?"
                    failures += peer to kind
                }
            }
            .getOrThrow()
    }
}
