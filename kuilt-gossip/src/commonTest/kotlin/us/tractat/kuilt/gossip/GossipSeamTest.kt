package us.tractat.kuilt.gossip

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.Swatch
import us.tractat.kuilt.liveness.HeartbeatConfig
import us.tractat.kuilt.liveness.HeartbeatPartitionDetector
import us.tractat.kuilt.test.FakeSeam
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * Tests for [GossipSeam] (Phase 2b-2, #671): the partial-mesh [us.tractat.kuilt.core.Seam]
 * wrapper that exposes both endpoint views, floods broadcasts to active neighbours
 * only, and honours single-collection [incoming] (ADR-034) while filtering heartbeat
 * frames.
 *
 * Every seam here samples its neighbours ([RandomKRegular]): the base is a full mesh, and the claims
 * are about an active view smaller than it. The default, every link, is [GossipDefaultTopologyTest]'s.
 *
 * Virtual time + seeded RNG throughout; time driven with bounded
 * [advanceTimeBy]/[runCurrent], never `advanceUntilIdle`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class GossipSeamTest {
    private val config =
        HeartbeatConfig(
            interval = 1.seconds,
            timeout = 2.seconds,
            reconnectWindow = 2.seconds,
        )

    private fun members(n: Int): Set<PeerId> = (1..n).map { PeerId("peer-$it") }.toSet()

    private fun pong(from: PeerId): Swatch =
        Swatch(HeartbeatPartitionDetector.PONG_PREFIX.encodeToByteArray(), sender = from, sequence = 1)

    private fun TestScope.gossipSeam(
        peers: Set<PeerId>,
        seed: Int,
    ): Pair<FakeSeam, GossipSeam> {
        val self = PeerId("self")
        val base = FakeSeam(selfId = self, initialPeers = peers + self)
        val random = Random(seed)
        val seam =
            GossipSeam(
                base = base,
                random = random,
                topology = RandomKRegular(random),
                clock = { Instant.fromEpochMilliseconds(testScheduler.currentTime) },
                config = config,
            )
        return base to seam
    }

    private fun TestScope.settle() {
        advanceTimeBy(GossipView.DEFAULT_JITTER.endInclusive.inWholeMilliseconds + 1)
        runCurrent()
    }

    @Test
    fun exposesActiveSubsetAndFullMembership() =
        runTest {
            val peers = members(10)
            val (base, seam) = gossipSeam(peers, seed = 1)
            seam.start(backgroundScope)
            settle()

            val k = recommendedActiveViewSize(base.peers.value.size)
            assertAll(
                { assertEquals(base.peers.value, seam.peers.value, "full-membership view delegates to the base seam") },
                { assertEquals(k, seam.activePeers.value.size, "active view holds k neighbours") },
                {
                    assertTrue(
                        seam.activePeers.value.all { it in seam.peers.value },
                        "active view is a strict subset of full membership",
                    )
                },
                { assertTrue(seam.selfId !in seam.activePeers.value, "active view excludes self") },
            )
        }

    @Test
    fun broadcastFloodsActiveNeighboursOnly() =
        runTest {
            val peers = members(12)
            val (base, seam) = gossipSeam(peers, seed = 2)
            seam.start(backgroundScope)
            settle()

            val active = seam.activePeers.value
            val payload = byteArrayOf(7, 7, 7)
            seam.broadcast(payload)
            runCurrent()

            // broadcast wraps the payload in an origin-stamped GossipFrame (Phase 3).
            val sent = base.directed.mapNotNull { (peer, bytes) ->
                GossipFrame.tryDecode(Swatch(bytes))?.let { peer to it }
            }
            val recipients = sent.map { it.first }.toSet()
            assertAll(
                { assertEquals(active, recipients, "broadcast reaches exactly the active neighbours") },
                {
                    assertTrue(
                        recipients.size < base.peers.value.size,
                        "broadcast does not fan out to the full membership",
                    )
                },
                {
                    assertTrue(
                        sent.all { it.second.payload.contentEquals(payload) },
                        "each neighbour gets the application payload, header-wrapped",
                    )
                },
                { assertTrue(sent.all { it.second.origin == seam.selfId }, "frames are stamped with this node as origin") },
            )
        }

    @Test
    fun incomingCompletesWhenBaseSeamTears() =
        runTest {
            val peers = members(4)
            val (base, seam) = gossipSeam(peers, seed = 5)
            seam.start(backgroundScope)
            settle()

            var completed = false
            backgroundScope.launch {
                seam.incoming.collect { }
                completed = true
            }
            runCurrent()
            assertFalse(completed, "incoming must stay open while the base seam is Woven")

            base.close()
            runCurrent()

            assertTrue(completed, "incoming must complete once the base seam tears (Seam termination contract)")
        }

    @Test
    fun answersPingFromNonActivePeerWithPong() =
        runTest {
            // N large enough that the k-floor of 4 leaves most peers outside the
            // active view — the asymmetric-edge case of #1265.
            val peers = members(30)
            val (base, seam) = gossipSeam(peers, seed = 4)
            seam.start(backgroundScope)
            settle()

            // A peer that watches us without us watching it back: its detector pings
            // us, and no local detector matches its sender.
            val watcher = (base.peers.value - seam.selfId - seam.activePeers.value).first()
            base.deliver(watcher, HeartbeatPartitionDetector.PING_PREFIX.encodeToByteArray())
            runCurrent()

            val pongs =
                base.directed.filter { (peer, bytes) ->
                    peer == watcher && HeartbeatPartitionDetector.isHeartbeatFrame(bytes) &&
                        bytes.decodeToString().startsWith(HeartbeatPartitionDetector.PONG_PREFIX)
                }
            assertEquals(1, pongs.size, "an inbound ping from an unwatched peer must be answered with a pong")
        }

    @Test
    fun filtersHeartbeatFramesFromIncoming() =
        runTest {
            val peers = members(6)
            val (base, seam) = gossipSeam(peers, seed = 3)
            seam.start(backgroundScope)
            settle()

            val received = mutableListOf<Swatch>()
            val collector = backgroundScope.launch { seam.incoming.toList(received) }
            runCurrent()

            val neighbour = seam.activePeers.value.first()
            val appPayload = byteArrayOf(1, 2, 3)
            base.deliver(neighbour, HeartbeatPartitionDetector.PING_PREFIX.encodeToByteArray())
            base.deliver(neighbour, HeartbeatPartitionDetector.PONG_PREFIX.encodeToByteArray())
            base.deliver(neighbour, appPayload)
            runCurrent()
            collector.cancel()

            assertAll(
                { assertEquals(1, received.size, "only the application frame surfaces to incoming") },
                {
                    assertTrue(
                        received.single().toByteArray().contentEquals(appPayload),
                        "the application payload is delivered intact",
                    )
                },
            )
        }

    /** The layer above has heartbeats of its own, and the overlay may not take them for its own (#4853). */
    @Test
    fun aDirectFrameArrivesAsItWasGivenWhateverItStartsWith() = directFramesArrive(overlays = 1)

    @Test
    fun soItDoesThroughAnOverlayOverAnother() = directFramesArrive(overlays = 2)

    private fun directFramesArrive(overlays: Int) =
        runTest {
            val given = listOf(
                HeartbeatPartitionDetector.PING_PREFIX.encodeToByteArray(),
                HeartbeatPartitionDetector.PONG_PREFIX.encodeToByteArray(),
                GossipFrame.origin(PeerId("somebody"), seq = 1, ttl = 3, payload = byteArrayOf(9)).encode(),
                MarkedFrame.MARK + byteArrayOf(9),
                MarkedFrame.MARK + MarkedFrame.MARK,
                byteArrayOf(1, 2, 3),
            )
            fun over(link: Seam, seed: Int): Seam = (1..overlays).fold(link) { below, _ ->
                GossipSeam(below, Random(seed), { Instant.fromEpochMilliseconds(testScheduler.currentTime) }, jitter = Duration.ZERO..Duration.ZERO)
                    .also { it.start(backgroundScope) }
            }
            val loom = InMemoryLoom()
            val near = over(loom.host(Pattern("table")), seed = 1)
            val far = over(loom.join(InMemoryTag("table")), seed = 2)
            val arrived = mutableListOf<Swatch>()
            backgroundScope.launch { far.incoming.toList(arrived) }
            advanceTimeBy(1.seconds)
            given.forEach { near.sendTo(far.selfId, it) }
            advanceTimeBy(60.seconds)
            assertAll(
                { assertEquals(given.map { it.toList() }, arrived.map { it.toByteArray().toList() }, "and nothing of an overlay's own") },
                { assertEquals(setOf<PeerId?>(near.selfId), arrived.map { it.sender }.toSet()) },
            )
        }

    /** Whoever is above answers it. An answer from here would say that a hung app is well. */
    @Test
    fun aPingOfTheLayerAboveIsNotAnsweredHere() =
        runTest {
            val (base, seam) = gossipSeam(members(30), seed = 4)
            seam.start(backgroundScope)
            settle()
            val watched = seam.activePeers.value.first()
            val unwatched = (base.peers.value - seam.selfId - seam.activePeers.value).first()
            fun pongs() = base.directed.count { (_, bytes) -> bytes.decodeToString().startsWith(HeartbeatPartitionDetector.PONG_PREFIX) }
            val ping = HeartbeatPartitionDetector.PING_PREFIX.encodeToByteArray()
            for (peer in listOf(watched, unwatched)) base.deliver(peer, MarkedFrame.MARK + ping)
            runCurrent()
            val toTheLayerAbove = pongs()
            for (peer in listOf(watched, unwatched)) base.deliver(peer, ping)
            runCurrent()
            assertEquals(listOf(0, 2), listOf(toTheLayerAbove, pongs()), "a marked ping of each, and then the overlay's own")
        }

    /** What the layer above says shows that the neighbour is there, as every other frame does. */
    @Test
    fun aNeighbourThatSendsOnlyMarkedFramesStaysANeighbour() =
        runTest {
            val talks = PeerId("talks")
            val silent = PeerId("silent")
            val (base, seam) = gossipSeam(setOf(talks, silent), seed = 5)
            seam.start(backgroundScope)
            settle()
            val before = seam.activePeers.value
            repeat(3 * config.timeout.inWholeSeconds.toInt()) {
                base.deliver(talks, MarkedFrame.MARK + HeartbeatPartitionDetector.PING_PREFIX.encodeToByteArray())
                advanceTimeBy(1.seconds)
            }
            runCurrent()
            assertAll(
                { assertEquals(setOf(talks, silent), before, "rig: both are neighbours at first") },
                { assertEquals(setOf(talks), seam.activePeers.value, "and the silent one was given up") },
            )
        }
}
