package us.tractat.kuilt.gossip

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Swatch
import us.tractat.kuilt.core.fabric.Connection
import us.tractat.kuilt.core.fabric.LinkMemory
import us.tractat.kuilt.core.fabric.Mesh
import us.tractat.kuilt.core.fabric.peerMesh
import us.tractat.kuilt.test.FakeSeam
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.connectionPair
import kotlin.coroutines.ContinuationInterceptor
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Instant

/**
 * What a [GossipSeam] built with **no** `topology` argument relays to: every link (#4400).
 *
 * The shape is a hub, device 0, in a clique of five, plus a leaf, device 5, linked to the hub alone.
 * The hub has five links, one more than [RandomKRegular] draws for a roster of six, so a sampled
 * default leaves the leaf without a relay under some seeds, and under every seed when the leaf links
 * last. No replica runs here, so nothing but the relay can carry a broadcast to the leaf.
 *
 * Nothing in this file may name a topology for the seams under test: the default is the subject.
 */
class GossipDefaultTopologyTest {

    @Test
    fun aLeafHearsEveryBroadcastWhenAllLinksExistFromTheStart() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            assertEveryLeafHears(SEEDS.map { leafHears(it, leafLinksLast = false) })
        }

    @Test
    fun aLeafHearsEveryBroadcastWhenItsLinkFormsLast() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            assertEveryLeafHears(SEEDS.map { leafHears(it, leafLinksLast = true) })
        }

    /** [GossipSeam] always hands its view a topology, so [GossipView]'s own default needs its own pin. */
    @Test
    fun aViewBuiltAloneHoldsEveryLinkByDefault() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val self = PeerId("self")
            val links = (1..12).map { PeerId("peer-$it") }.toSet()
            val view = GossipView(
                selfId = self,
                seam = FakeSeam(selfId = self, initialPeers = links + self),
                roster = MutableStateFlow(links + self),
                rawIncoming = MutableSharedFlow<Swatch>().asSharedFlow(),
                random = Random(1),
                clock = { Instant.fromEpochMilliseconds(0) },
                jitter = Duration.ZERO..Duration.ZERO,
            )
            view.start(backgroundScope)
            runCurrent()
            assertEquals(links, view.active.value)
        }

    private fun assertEveryLeafHears(runs: List<LeafRun>) = assertAll(
        { assertEquals(emptyList(), runs.filterNot { it.inView }.map { it.seed }, "seeds whose hub does not relay to the leaf") },
        {
            assertEquals(
                emptyList(),
                runs.filter { it.heard != listOf("from the hub", "from device 1") }.map { it.seed to it.heard },
                "seeds whose leaf did not hear each broadcast once, in no virtual time",
            )
        },
    )

    private data class LeafRun(val seed: Int, val inView: Boolean, val heard: List<String>)

    private suspend fun TestScope.leafHears(seed: Int, leafLinksLast: Boolean): LeafRun {
        val job = Job(backgroundScope.coroutineContext.job)
        val scope = CoroutineScope(backgroundScope.coroutineContext + job)
        try {
            val dispatcher = checkNotNull(scope.coroutineContext[ContinuationInterceptor])
            val cliqueLinks = (0 until LEAF).flatMap { i -> (i + 1 until LEAF).map { i to it } }
            val ends = List(LEAF + 1) { mutableListOf<Connection>() }
            (if (leafLinksLast) cliqueLinks else cliqueLinks + (0 to LEAF)).forEach { (i, j) ->
                val (atI, atJ) = connectionPair()
                ends[i] += atI
                ends[j] += atJ
            }
            val bases: List<Mesh> = ends.mapIndexed { i, own ->
                scope.async { peerMesh(LinkMemory(PeerId("device-$i")), own, dispatcher, Random(1_000 * seed + i)) }
            }.awaitAll()
            val seams = bases.mapIndexed { i, base ->
                GossipSeam(
                    base = base,
                    random = Random(100 * seed + i),
                    clock = { Instant.fromEpochMilliseconds(0) },
                    jitter = Duration.ZERO..Duration.ZERO,
                ).also { it.start(scope) }
            }
            runCurrent()
            if (leafLinksLast) {
                assertEquals(4, seams[0].activePeers.value.size, "rig: the hub's view settles before the leaf links")
                val (atHub, atLeaf) = connectionPair()
                scope.launch { bases[0].addLink(atHub) }
                scope.launch { bases[LEAF].addLink(atLeaf) }
                runCurrent()
            }
            assertTrue(seams[LEAF].selfId in seams[0].peers.value, "rig: the hub links to the leaf")
            assertEquals(6, seams[0].peers.value.size, "rig: the hub has five links, more than a sample holds")

            val heard = mutableListOf<String>()
            scope.launch { seams[LEAF].incoming.collect { heard += it.decodeToString() } }
            seams[0].broadcast("from the hub".encodeToByteArray())
            runCurrent()
            seams[1].broadcast("from device 1".encodeToByteArray())
            runCurrent()
            return LeafRun(seed, seams[LEAF].selfId in seams[0].activePeers.value, heard.toList())
        } finally {
            job.cancel()
        }
    }

    private companion object {
        const val LEAF = 5
        val SEEDS = 0 until 20
    }
}
