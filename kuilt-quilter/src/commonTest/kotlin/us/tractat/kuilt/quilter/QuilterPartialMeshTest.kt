@file:OptIn(
    kotlinx.serialization.ExperimentalSerializationApi::class,
    kotlinx.coroutines.ExperimentalCoroutinesApi::class,
)

package us.tractat.kuilt.quilter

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

/** Anti-entropy at its default, and at the few seconds a lobby would set. */
private val DEFAULT_ROUNDS = QuilterConfig(expectVirtualTime = true)
private val FAST_ROUNDS = QuilterConfig(expectVirtualTime = true, antiEntropyInterval = 2.seconds)

/** The resolution of every measured time below: virtual time advances in steps this long. */
private const val STEP_MS = 100L

/**
 * How many anti-entropy rounds one hop may take before a test calls it stuck. A hop heals in any
 * round where the device that is ahead draws the one behind, and no device below has more than
 * three links, so each round heals a hop with probability at least 1/3; ten rounds leave a miss
 * chance under 2%. The seeds are fixed, so a run is deterministic and the bound is a margin.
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
 *   write made while there was no path crosses later only by anti-entropy, one hop per round.
 * - An ack or resend to a device that is not a direct link fails, and nothing but a debug log says
 *   so ([aRelayedDeltaBehindAGapWaitsForAntiEntropyAtTheDefault]).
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
    fun relayCarriesAWriteAlongALineBeforeAnyRoundAtTwoSeconds() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        assertRelayCarries(MeshShape.line(4), from = 0, to = 3, FAST_ROUNDS)
    }

    @Test
    fun relayCarriesAWriteAcrossTheBridgeBeforeAnyRoundAtTheDefault() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        assertRelayCarries(MeshShape.bridgedClusters(3), from = 0, to = 5, DEFAULT_ROUNDS)
    }

    @Test
    fun relayCarriesAWriteAcrossTheBridgeBeforeAnyRoundAtTwoSeconds() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        assertRelayCarries(MeshShape.bridgedClusters(3), from = 0, to = 5, FAST_ROUNDS)
    }

    @Test
    fun aWriteMadeWhileTheClustersWereApartCrossesByAntiEntropyAtTheDefault() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) { assertBridgeHeals(DEFAULT_ROUNDS) }

    @Test
    fun aWriteMadeWhileTheClustersWereApartCrossesByAntiEntropyAtTwoSeconds() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) { assertBridgeHeals(FAST_ROUNDS) }

    @Test
    fun aRelayedDeltaBehindAGapWaitsForAntiEntropyAtTheDefault() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) { assertGapWaitsForAntiEntropy(DEFAULT_ROUNDS) }

    /**
     * At two-second rounds the first-sight hold is as long as a round, so a round can raise device
     * 3's cursor before `w2` is released, and whether the gap opens depends on the draw. Only the
     * bound is asserted here: `w2` lands within the hold plus [ROUNDS_PER_HOP] rounds.
     */
    @Test
    fun aRelayedDeltaAfterAHealedSplitLandsWithinTheBoundAtTwoSeconds() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val split = healedSplitLine(FAST_ROUNDS)
            split.lobby.write(0, "w2")
            val bound = GossipSeam.DEFAULT_REORDER_GRACE + FAST_ROUNDS.antiEntropyInterval * ROUNDS_PER_HOP
            val elapsed = split.lobby.timeUntil(bound) { "w2" in split.lobby.state(3) }
            println("#4389 gap interval=${FAST_ROUNDS.antiEntropyInterval}: first heal ${split.firstHeal}ms, w2 ${elapsed}ms; failures=${split.far.failures}")
            assertNotNull(elapsed, "w2 reaches device 3 within $bound")
        }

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
        val apart = MeshShape(bridged.size, bridged.edges.filterNot { bridge in it.toList() }.toSet())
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

        println("#4389 bridge-heal interval=${config.antiEntropyInterval}: ${elapsed}ms")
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
     * The gap opens by construction at the default interval: nothing raises device 3's cursor
     * between rounds, and the two-second grace ends long before the next one-minute round.
     */
    private suspend fun TestScope.assertGapWaitsForAntiEntropy(config: QuilterConfig) {
        val (lobby, far, firstHeal) = healedSplitLine(config)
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

        println("#4389 gap interval=${config.antiEntropyInterval}: first heal ${firstHeal}ms, relayed ${relayed}ms, held delta ${elapsed}ms; failures=${far.failures}")
        assertNotNull(elapsed, "the held delta lands within $ROUNDS_PER_HOP rounds")
        assertTrue(
            elapsed >= lobby.nextRoundAfter(wroteAt) - wroteAt,
            "the held delta must land through an anti-entropy round, not before one ($elapsed ms)",
        )
    }

    /** The split line of [assertGapWaitsForAntiEntropy], up to the moment device 3 holds `w1`. */
    private suspend fun TestScope.healedSplitLine(config: QuilterConfig): HealedSplit {
        val split = MeshShape(4, MeshShape.line(4).edges - (1 to 2))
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
        val firstHeal = lobby.timeUntil(config.antiEntropyInterval * 2 * ROUNDS_PER_HOP) { "w1" in lobby.state(3) }
        assertNotNull(firstHeal, "w1 reaches device 3 by anti-entropy")
        return HealedSplit(lobby, far, firstHeal)
    }
}

private data class HealedSplit(val lobby: Lobby, val far: SendFailureRecorder, val firstHeal: Long)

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
): Lobby {
    val seams = mesh.seams.indices.map(seamAt)
    val quilters = seams.mapIndexed { i, seam ->
        Quilter(
            seam = seam,
            initial = GSet.empty(),
            valueSerializer = VALUE_SER,
            scope = backgroundScope,
            config = config,
            clock = MonotonicMillis { testScheduler.currentTime },
            random = Random(100 + i),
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
