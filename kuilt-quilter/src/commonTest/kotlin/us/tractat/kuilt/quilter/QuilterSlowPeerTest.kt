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
import us.tractat.kuilt.core.fabric.Flush
import us.tractat.kuilt.core.fabric.LinkTraits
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
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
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

    /** One peer never reads. The writer waits for it with the next announcement, and with nothing else. */
    @Test
    fun `a peer that never reads holds up announcements alone`() = besideAPeerThatNeverReads { room ->
        repeat(WRITES) {
            room.quilter.write(WRITER, "w$it")
            runCurrent()
        }
        val rows = room.rows()
        room.heard.clear()
        room.reader.sendTo(WRITER, codec.encode(codec.delta(ReplicaId(READER.value), seq = 1L, delta = Rga.empty<String>())))
        room.reader.sendTo(WRITER, codec.encode(QuiltMessage.Resend(ReplicaId(READER.value), ReplicaId(WRITER.value), fromSeq = 2L, toSeq = 3L)))
        runCurrent()
        val answers = room.heard.toList()
        val closing = backgroundScope.launch { room.quilter.drainAndClose() }
        runCurrent()

        assertAll(
            { assertEquals(listOf(1L), rows, "rig: the announcement after the first waits") },
            { assertEquals(WRITES, room.quilter.state.value.toList().size, "rig: all writes were made") },
            { assertEquals(WRITES.toLong(), room.newestDelta, "every delta went to the peer that reads") },
            { assertEquals(listOf(1L), answers.filterIsInstance<QuiltMessage.Ack>().map { it.seq }, "its own delta is acked") },
            { assertEquals(listOf(2L, 3L), answers.filterIsInstance<QuiltMessage.Delta>().map { it.seq }, "what it asks for again is sent") },
            { assertTrue(closing.isCompleted, "and the replica closes") },
            { assertEquals(room.startedAt, testScheduler.currentTime, "all with no time gone") },
        )
    }

    /** The interval is shorter than the mesh waits before it lets such a peer go, so it is the interval that ends the wait. */
    @Test
    fun `a peer that never reads costs the others all but one announcement for each interval`() =
        besideAPeerThatNeverReads(SHORT_INTERVAL) { room ->
            repeat(3) {
                room.quilter.write(WRITER, "a$it")
                runCurrent()
            }
            val before = room.rows()
            advanceTimeBy(SHORT_INTERVAL)
            runCurrent()

            assertAll(
                { assertTrue(STUCK in room.seam.peers.value, "rig: the peer is still there") },
                { assertEquals(listOf(1L), before, "rig: the wait was on") },
                { assertEquals(listOf(1L, 3L), room.rows(), "the newest goes out once the interval has passed") },
            )
        }

    /** Its link takes what is sent, so nothing piles up on this device, whatever that app has still to read. */
    @Test
    fun `an app that never reads holds up nothing while its link does`() =
        besideAPeerThatNeverReads(linkStops = false) { room ->
            repeat(WRITES) {
                room.quilter.write(WRITER, "w$it")
                runCurrent()
            }
            assertEquals((1L..WRITES).toList(), room.rows())
        }

    @Test
    fun `a peer that leaves ends the wait at once`() = besideAPeerThatNeverReads { room ->
        repeat(3) {
            room.quilter.write(WRITER, "a$it")
            runCurrent()
        }
        val before = room.rows()
        room.stuck.close()
        runCurrent()

        assertAll(
            { assertEquals(listOf(1L), before, "rig: the wait was on") },
            { assertFalse(STUCK in room.seam.peers.value, "rig: the peer has left") },
            { assertEquals(listOf(1L, 3L), room.rows(), "the newest follows") },
            { assertEquals(room.startedAt, testScheduler.currentTime, "with no time gone") },
        )
    }

    /** A spoke has no link to the other, and only the hub passes its frames on. */
    @Test
    fun `a room over a star overlay cleans its log up`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val star = backgroundScope.inMemoryStarOf(2)
            runCurrent()
            val quilters = (listOf(star.hub) + star.clients).mapIndexed { i, seam -> seam.selfId to quilter(seam, seed = i + 1) }
            quilters.forEach { (_, quilter) ->
                RgaGcCoordinator(quilter.state, quilter.cutFrontier, quilter::apply, scope = backgroundScope)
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

    private inner class Room(val seam: Seam, val quilter: Quilter<Rga<String>>, val reader: Seam, val stuck: Seam, val startedAt: Long) {
        /** What the peer that reads has had. */
        val heard = mutableListOf<QuiltMessage>()
        var newestDelta = 0L

        fun hear(message: QuiltMessage) {
            heard += message
            if (message is QuiltMessage.Delta) newestDelta = maxOf(newestDelta, message.seq)
        }

        fun rows(): List<Long> =
            heard.filterIsInstance<QuiltMessage.Delivered>().map { it.vector[ReplicaId(WRITER.value)] }
    }

    /** A mesh of the writer, a peer that reads, and one that never reads. The link to that one has stopped for good, if [linkStops]. */
    private fun besideAPeerThatNeverReads(interval: Duration = INTERVAL, linkStops: Boolean = true, body: suspend TestScope.(Room) -> Unit) =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val (toReader, fromReader) = connectionPair()
            val (toStuck, fromStuck) = connectionPair()
            val stopped = SlowConnection(toStuck)
            val hub = async { hubMesh(WRITER, listOf(toReader, stopped), dispatcher, Random(1)) }
            val reader = async { hubMesh(READER, listOf(fromReader), dispatcher, Random(2)) }
            val stuck = hubMesh(STUCK, listOf(fromStuck), dispatcher, Random(3))
            val seam = hub.await()
            val quilter = quilter(seam, seed = 1, interval)
            settle()
            if (linkStops) stopped.gate = CompletableDeferred()
            val room = Room(seam, quilter, reader.await(), stuck, testScheduler.currentTime)
            backgroundScope.launch { room.reader.incoming.collect { room.hear(codec.decode(it.toByteArray())) } }
            runCurrent()
            room.heard.clear()
            body(room)
        }

    private suspend fun TestScope.mesh(near: Connection, far: Connection): Pair<Seam, Seam> {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val hub = async { hubMesh(WRITER, listOf(near), dispatcher, Random(1)) }
        val spoke = hubMesh(READER, listOf(far), dispatcher, Random(2))
        return hub.await() to spoke
    }

    private fun TestScope.quilter(seam: Seam, seed: Int, interval: Duration = INTERVAL) = Quilter(
        replica = ReplicaId(seam.selfId.value),
        seam = seam,
        initial = Rga.empty(),
        stateSerializer = codec.stateSerializer,
        scope = backgroundScope,
        config = QuilterConfig(antiEntropyInterval = interval, fullStateRetryLimit = 0, expectVirtualTime = true),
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

    /** Takes no frame until [gate] completes. It cannot answer a flush, so the far end's reports do. */
    private class SlowConnection(private val inner: Connection) : Connection by inner {
        override val traits: LinkTraits = inner.traits.copy(flush = Flush.No("this rig's transport cannot tell"))
        var gate = CompletableDeferred(Unit)

        override suspend fun send(frame: ByteArray) {
            gate.await()
            inner.send(frame)
        }
    }

    private companion object {
        val WRITER = PeerId("writer")
        val READER = PeerId("reader")
        val STUCK = PeerId("stuck")
        val INTERVAL = 1.hours
        val SHORT_INTERVAL = 4.seconds
        val EPOCH = { Instant.fromEpochMilliseconds(0) }
        const val WRITES = 300
        const val HANDFUL = 3
        const val ROUNDS = 10
    }
}
