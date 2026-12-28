package us.tractat.kuilt.quilter

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.serializer
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.fabric.Connection
import us.tractat.kuilt.core.fabric.LinkMemory
import us.tractat.kuilt.core.fabric.peerMesh
import us.tractat.kuilt.crdt.GSet
import us.tractat.kuilt.gossip.GossipSeam
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.connectionPair
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** More writes than a [GossipSeam] queues for one neighbour. */
private const val WRITES = 1_500

private val ROUNDS = 5.seconds

/**
 * A [GossipSeam] drops a neighbour's oldest queued frames when that neighbour stops reading for too
 * long (#4482), and relies on the replicas above it to catch up. Here they do: devices `0 — 1 — 2`,
 * where 1's link to 2 stops taking frames while 0 writes, and then starts again.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class QuilterStalledLinkTest {
    @Test
    fun aReplicaBehindALinkThatDroppedFramesCatchesUp() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val line = line()
            line.stalled.stop()
            repeat(WRITES) {
                line.quilters[0].apply(GSet.empty<String>().add("w$it"))
                runCurrent()
            }
            val near = line.sizeAt(1)
            val far = line.sizeAt(2)
            line.stalled.resume()
            runCurrent()
            val onceReading = line.sizeAt(2)
            advanceTimeBy(ROUNDS * 10)
            runCurrent()
            assertAll(
                { assertEquals(WRITES, near, "the stalled link holds up nobody else") },
                { assertEquals(0, far, "rig: device 2 hears nothing meanwhile") },
                { assertTrue(onceReading < WRITES, "rig: some frames were dropped, so the queue alone is not enough") },
                { assertEquals(WRITES, line.sizeAt(2), "and anti-entropy brings the rest") },
            )
        }

    private class Line(val quilters: List<Quilter<GSet<String>>>, val stalled: StallingConnection) {
        fun sizeAt(i: Int): Int = quilters[i].state.value.elements.size
    }

    private class StallingConnection(private val inner: Connection) : Connection by inner {
        private var gate = CompletableDeferred(Unit)

        fun stop() {
            gate = CompletableDeferred()
        }

        fun resume() {
            gate.complete(Unit)
        }

        override suspend fun send(frame: ByteArray) {
            gate.await()
            inner.send(frame)
        }
    }

    private fun TestScope.line(): Line {
        val (zeroToOne, oneToZero) = connectionPair()
        val (oneToTwo, twoToOne) = connectionPair()
        val stalling = StallingConnection(oneToTwo)
        val links = listOf(listOf(zeroToOne), listOf(oneToZero, stalling), listOf(twoToOne))
        val quilters = arrayOfNulls<Quilter<GSet<String>>>(links.size)
        links.forEachIndexed { i, ends ->
            backgroundScope.launch {
                val base = peerMesh(LinkMemory(PeerId("device-$i")), ends, StandardTestDispatcher(testScheduler), Random(i))
                val seam = GossipSeam(base, Random(i), { Instant.fromEpochMilliseconds(0) }, jitter = Duration.ZERO..Duration.ZERO)
                seam.start(backgroundScope)
                quilters[i] = Quilter(
                    seam = seam,
                    initial = GSet.empty(),
                    valueSerializer = GSet.serializer(String.serializer()),
                    scope = backgroundScope,
                    config = QuilterConfig(antiEntropyInterval = ROUNDS, expectVirtualTime = true),
                    clock = MonotonicMillis { testScheduler.currentTime },
                    random = Random(100 + i),
                )
            }
        }
        runCurrent()
        return Line(quilters.map { requireNotNull(it) { "rig: the mesh did not form" } }, stalling)
    }
}
