@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class, kotlinx.serialization.ExperimentalSerializationApi::class)

package us.tractat.kuilt.quilter

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.serializer
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.fabric.Connection
import us.tractat.kuilt.core.fabric.LinkMemory
import us.tractat.kuilt.core.fabric.hubMesh
import us.tractat.kuilt.core.fabric.identified
import us.tractat.kuilt.crdt.Patch
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.crdt.Rga
import us.tractat.kuilt.crdt.RgaId
import us.tractat.kuilt.crdt.RgaOp
import us.tractat.kuilt.gossip.starOverlay
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.connectionPair
import us.tractat.kuilt.test.fabric.inMemoryStarOf
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * A peer that has stopped reading finds a handful of [QuiltMessage.Delivered] when it reads again, and not one for each
 * write (#4572). [QuilterNewestOnlyTest] has the same over a seam whose sends wait. Here the seams are real, and have a queue.
 */
class QuilterSlowPeerTest {
    private val codec = QuiltCodec(Rga.wireSerializer(String.serializer()))

    @Test
    fun `over a mesh`() = assertHandful { near, far -> mesh(near, far) }

    @Test
    fun `over a link of two`() = assertHandful { near, far ->
        val dispatcher = StandardTestDispatcher(testScheduler)
        identified(near, WRITER, READER, dispatcher) to identified(far, READER, WRITER, dispatcher)
    }

    @Test
    fun `over a star overlay`() = assertHandful { near, far ->
        val (hub, spoke) = mesh(near, far)
        backgroundScope.starOverlay(hub, Random(1), EPOCH) to backgroundScope.starOverlay(spoke, Random(2), EPOCH)
    }

    /** A spoke has no link to the other, and only the hub passes its frames on. */
    @Test
    fun `a room over a star overlay cleans its log up`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val star = backgroundScope.inMemoryStarOf(2)
            runCurrent()
            val quilters = (listOf(star.hub) + star.clients).mapIndexed { i, seam -> seam.selfId to quilter(seam, seed = i + 1) }
            quilters.forEach { (_, quilter) ->
                RgaGcCoordinator(quilter.state, quilter.cutFrontier, quilter.deliveredLocal, quilter::apply, scope = backgroundScope)
            }
            settle()

            repeat(ROUNDS) { round ->
                quilters.forEach { (id, quilter) ->
                    val written = quilter.write(id, "$round")
                    runCurrent()
                    quilter.apply(Patch(Rga.empty<String>().apply(RgaOp.Remove(id = written))))
                    runCurrent()
                }
            }
            settle()

            val states = quilters.map { (_, quilter) -> quilter.state.value }
            assertAll(
                { assertEquals(List(3) { ROUNDS * 3L }, quilters.map { (_, q) -> q.deliveredLocal.value.entries.values.sum() }, "rig: all have all writes") },
                { assertEquals(List(3) { 0 }, states.map { it.tombstones.size }, "removed elements that are still in the log") },
            )
        }

    private fun assertHandful(weave: suspend TestScope.(Connection, Connection) -> Pair<Seam, Seam>) =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val (near, far) = connectionPair()
            val slow = SlowConnection(near)
            val (seam, reader) = weave(slow, far)
            runCurrent()
            val received = mutableListOf<QuiltMessage>()
            backgroundScope.launch { reader.incoming.collect { received += codec.decode(it.toByteArray()) } }
            val quilter = quilter(seam, seed = 1)
            settle()
            received.clear()

            slow.gate = CompletableDeferred()
            repeat(WRITES) {
                quilter.write(WRITER, "w$it")
                runCurrent()
            }
            val whileStopped = received.size
            slow.gate.complete(Unit)
            settle()

            val rows = received.filterIsInstance<QuiltMessage.Delivered>().map { it.vector[ReplicaId(WRITER.value)] }
            assertAll(
                { assertEquals(0, whileStopped, "rig: nothing arrived while the link was stopped") },
                { assertTrue(rows.size <= HANDFUL, "${rows.size} announcements for $WRITES writes") },
                { assertEquals(WRITES.toLong(), rows.lastOrNull(), "the newest came last") },
            )
        }

    private suspend fun TestScope.mesh(near: Connection, far: Connection): Pair<Seam, Seam> {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val hub = async { hubMesh(LinkMemory(WRITER), listOf(near), dispatcher, Random(1)) }
        val spoke = hubMesh(LinkMemory(READER), listOf(far), dispatcher, Random(2))
        return hub.await() to spoke
    }

    private fun TestScope.quilter(seam: Seam, seed: Int) = Quilter(
        replica = ReplicaId(seam.selfId.value),
        seam = seam,
        initial = Rga.empty(),
        stateSerializer = codec.stateSerializer,
        scope = backgroundScope,
        config = QuilterConfig(antiEntropyInterval = 1.hours, fullStateRetryLimit = 0, expectVirtualTime = true),
        clock = MonotonicMillis { testScheduler.currentTime },
        random = Random(seed),
    )

    private fun Quilter<Rga<String>>.write(author: PeerId, value: String): RgaId {
        val (_, insert) = state.value.insertAfter(ReplicaId(author.value), RgaId.HEAD, value)
        apply(Patch(Rga.empty<String>().apply(insert)))
        return insert.id
    }

    /** Past what an overlay holds back at first sight, and long before the first anti-entropy round. */
    private fun TestScope.settle() {
        advanceTimeBy(10.seconds)
        runCurrent()
    }

    /** Takes no frame until [gate] completes. */
    private class SlowConnection(private val inner: Connection) : Connection by inner {
        var gate = CompletableDeferred(Unit)

        override suspend fun send(frame: ByteArray) {
            gate.await()
            inner.send(frame)
        }
    }

    private companion object {
        val WRITER = PeerId("writer")
        val READER = PeerId("reader")
        val EPOCH = { Instant.fromEpochMilliseconds(0) }
        const val WRITES = 300
        const val HANDFUL = 3
        const val ROUNDS = 10
    }
}
