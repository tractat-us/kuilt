/**
 * The stable cut and the frontier that [Quilter.cutFrontier] publishes (#269). A [Quilter] over an
 * [Rga] derives them from its own [Quilter.deliveredLocal] and from what the live peers have told of:
 *
 * - `stableCut` is the min over live peers ∪ self, and never goes down,
 * - `frontierMax` is the max over live peers ∪ self.
 *
 * Peers' claimed delivery is injected as crafted [QuiltMessage.Delivered] frames so a
 * single replica's view can be driven deterministically (atomic [InMemoryLoom] broadcast
 * cannot otherwise produce "knows of a dot but has not delivered it").
 */
@file:OptIn(
    kotlinx.serialization.ExperimentalSerializationApi::class,
    kotlinx.coroutines.ExperimentalCoroutinesApi::class,
)

package us.tractat.kuilt.quilter

import kotlin.random.Random
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.cbor.Cbor
import kotlinx.serialization.serializer
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.crdt.Dot
import us.tractat.kuilt.crdt.Patch
import us.tractat.kuilt.crdt.Rga
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.crdt.RgaId
import us.tractat.kuilt.crdt.VersionVector
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

private val RGA_MSG_SER = QuiltCodec(Rga.wireSerializer(serializer<String>()))

private fun rgaRep(
    seam: Seam,
    scope: CoroutineScope,
    config: QuilterConfig = QuilterConfig(expectVirtualTime = true),
    clock: MonotonicMillis = FakeClock(), // frozen by default; eviction tests pass an advancing one
): Quilter<Rga<String>> =
    Quilter(
        replica = ReplicaId(seam.selfId.value),
        seam = seam,
        initial = Rga.empty(),
        stateSerializer = RGA_MSG_SER.stateSerializer,
        scope = scope,
        config = config,
        clock = clock,
        random = Random(1),
    )

private fun Quilter<Rga<String>>.insertHead(value: String) {
    val (_, op) = state.value.insertAfter(replica, RgaId.HEAD, value)
    apply(Patch(Rga.empty<String>().apply(op)))
}

/** Crafts a [QuiltMessage.Delivered] claiming [vector] and broadcasts it from [from]. */
private suspend fun craftDelivered(from: Seam, vector: VersionVector) {
    val msg = QuiltMessage.Delivered(sender = ReplicaId(from.selfId.value), vector = vector)
    from.broadcast(RGA_MSG_SER.encode(msg))
}

private class FakeClock(private var t: Long = 0L) : MonotonicMillis {
    override fun now(): Long = t
    fun advanceBy(ms: Long) { t += ms }
}

class QuilterStableCutTest {

    @Test
    fun stableCutIsMinOverLivePeers() = runTest(UnconfinedTestDispatcher()) {
        val loom = InMemoryLoom()
        val seamA = loom.host(Pattern("cut-min"))
        val rawB = loom.join(InMemoryTag("b"))
        val repA = rgaRep(seamA, backgroundScope)
        val a = repA.replica

        repA.insertHead("x"); repA.insertHead("y"); repA.insertHead("z") // self delivered[a] = 3
        // B claims it has only delivered A up to 2 — the laggard pins the cut.
        craftDelivered(rawB, VersionVector.of(mapOf(a to 2L)))
        testScheduler.advanceUntilIdle()

        assertEquals(VersionVector.of(mapOf(a to 2L)), repA.cutFrontier.value.stableCut)
    }

    @Test
    fun stableCutIsMonotonic() = runTest(UnconfinedTestDispatcher()) {
        val loom = InMemoryLoom()
        val seamA = loom.host(Pattern("cut-mono"))
        val rawB = loom.join(InMemoryTag("b"))
        val repA = rgaRep(seamA, backgroundScope)
        val a = repA.replica

        repA.insertHead("x"); repA.insertHead("y"); repA.insertHead("z") // self = 3
        craftDelivered(rawB, VersionVector.of(mapOf(a to 3L)))
        testScheduler.advanceUntilIdle()
        assertEquals(3L, repA.cutFrontier.value.stableCut[a])

        // A laggard re-gossip (claims only 1) must NOT lower the monotonic cut.
        craftDelivered(rawB, VersionVector.of(mapOf(a to 1L)))
        testScheduler.advanceUntilIdle()
        assertEquals(3L, repA.cutFrontier.value.stableCut[a], "stable cut is monotonic — never decreases")
    }

    @Test
    fun frontierMaxIsMaxOverLivePeers() = runTest(UnconfinedTestDispatcher()) {
        val loom = InMemoryLoom()
        val seamA = loom.host(Pattern("frontier-max"))
        val rawB = loom.join(InMemoryTag("b"))
        val repA = rgaRep(seamA, backgroundScope)
        val a = repA.replica

        repA.insertHead("x") // self = 1
        // B reports knowledge of A up to 5 (it relayed dots A has not yet re-derived locally).
        craftDelivered(rawB, VersionVector.of(mapOf(a to 5L)))
        testScheduler.advanceUntilIdle()

        assertEquals(5L, repA.cutFrontier.value.frontierMax[a], "F_live is the max over peers")
    }

    /**
     * B tells of a write (c,1) that A has not got. While B is here, A may still get it from B. Once B is evicted nobody
     * may have it, so A stops waiting (#4829), and starts again if B comes back and tells of it.
     */
    @Test
    fun `an evicted peer counts in the frontier no more until it is back`() = runTest(UnconfinedTestDispatcher()) {
        val loom = InMemoryLoom()
        val seamA = loom.host(Pattern("evict-forgets"))
        val rawB = loom.join(InMemoryTag("b"))
        val cDot = Dot(ReplicaId("c"), 1L)
        val controlledPeers = MutableStateFlow(loom.peers.value)
        val clock = FakeClock()
        val repA = rgaRep(
            PeersOverrideSeam(seamA, controlledPeers),
            backgroundScope,
            config = QuilterConfig(
                expectVirtualTime = true,
                evictionAfter = 100.milliseconds,
                antiEntropyInterval = 50.milliseconds,
            ),
            clock = clock,
        )
        controlledPeers.value = loom.peers.value // include B
        craftDelivered(rawB, VersionVector.of(mapOf(cDot.replica to 1L)))
        testScheduler.advanceUntilIdle()
        assertTrue(repA.cutFrontier.value.frontierMax.contains(cDot), "B is here and has told of (c,1)")

        controlledPeers.value = controlledPeers.value - PeerId(rawB.selfId.value)
        clock.advanceBy(150L)
        testScheduler.advanceTimeBy(60L)
        testScheduler.advanceUntilIdle()
        assertFalse(rawB.selfId in repA.knownPeersForTest, "B evicted")
        assertFalse(repA.cutFrontier.value.frontierMax.contains(cDot), "nobody who is here has told of (c,1)")

        controlledPeers.value = controlledPeers.value + PeerId(rawB.selfId.value)
        testScheduler.advanceUntilIdle()
        craftDelivered(rawB, VersionVector.of(mapOf(cDot.replica to 1L)))
        testScheduler.advanceUntilIdle()
        assertTrue(repA.cutFrontier.value.frontierMax.contains(cDot), "B is back and has told of (c,1) again")
    }
}
