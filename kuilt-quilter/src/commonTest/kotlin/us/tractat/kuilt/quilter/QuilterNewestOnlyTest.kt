@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class, kotlinx.serialization.ExperimentalSerializationApi::class)

package us.tractat.kuilt.quilter

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.cbor.Cbor
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.crdt.Patch
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.crdt.Rga
import us.tractat.kuilt.crdt.RgaId
import us.tractat.kuilt.test.FakeSeam
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours

/**
 * An acknowledgement and a [QuiltMessage.Delivered] announcement each cover the one before them, so
 * behind a peer that has stopped reading a [Quilter] needs one of each in the seam and one owed, the
 * newest (#4452). Whatever ends the send in flight, the one owed must still go.
 *
 * Every test asserts what waits *inside the seam*, whose sends wait at a gate the test opens. The
 * anti-entropy tick is an hour away and first-contact retries are off, so no other frame repairs a
 * lost one.
 */
class QuilterNewestOnlyTest {
    private val serializer = QuiltMessage.serializer(Rga.wireSerializer(String.serializer()))
    private val self = ReplicaId("self")

    @Test
    fun `one announcement waits however many writes were made and the newest follows it`() =
        test { rig ->
            repeat(WRITES) { rig.write(it) }
            runCurrent()
            val waiting = rig.seam.waiting.count { decode(it) is QuiltMessage.Delivered }
            rig.seam.open()
            runCurrent()
            val sent = rig.announced()
            assertAll(
                { assertEquals(1, waiting, "announcements waiting in the seam after $WRITES writes") },
                { assertEquals(WRITES.toLong(), sent.lastOrNull()?.get(self), "the newest was sent, and last") },
                { assertTrue(sent.size <= 2, "one in flight and one owed, yet ${sent.size} were sent") },
            )
        }

    @Test
    fun `one ack waits however many deltas arrived and the highest follows it`() =
        test { rig ->
            (1L..WRITES).forEach { rig.receive(PEER_REPLICA, it) }
            runCurrent()
            val waiting = rig.seam.waiting.count { decode(it) is QuiltMessage.Ack }
            rig.seam.open()
            runCurrent()
            val sent = rig.acks(PEER_REPLICA)
            assertAll(
                { assertEquals(1, waiting, "acks waiting in the seam after $WRITES deltas") },
                { assertEquals(WRITES.toLong(), sent.lastOrNull(), "the highest was sent, and last") },
                { assertTrue(sent.size <= 2, "one in flight and one owed, yet ${sent.size} were sent") },
            )
        }

    /** A peer may pass on another replica's deltas, and an ack names whose they were. */
    @Test
    fun `acks for two authors through one peer do not replace each other`() =
        test { rig ->
            (1L..3L).forEach { rig.receive(PEER_REPLICA, it) }
            (1L..5L).forEach { rig.receive(OTHER_REPLICA, it) }
            runCurrent()
            rig.seam.open()
            runCurrent()
            assertAll(
                { assertEquals(3L, rig.acks(PEER_REPLICA).lastOrNull(), "the peer's own") },
                { assertEquals(5L, rig.acks(OTHER_REPLICA).lastOrNull(), "the other author's") },
            )
        }

    @Test
    fun `a duplicate that is acked again does not lower the ack that is owed`() =
        test { rig ->
            rig.receive(PEER_REPLICA, 1L)
            runCurrent()
            (2L..5L).forEach { rig.receive(PEER_REPLICA, it) }
            rig.receive(PEER_REPLICA, 2L)
            runCurrent()
            rig.seam.open()
            runCurrent()
            assertEquals(5L, rig.acks(PEER_REPLICA).maxOrNull())
        }

    /** The first ack may have been lost, and only this one tells the sender to collect the delta. */
    @Test
    fun `a duplicate is acked again when nothing is waiting`() =
        test { rig ->
            rig.seam.open()
            rig.receive(PEER_REPLICA, 1L)
            runCurrent()
            rig.receive(PEER_REPLICA, 1L)
            runCurrent()
            assertEquals(listOf(1L, 1L), rig.acks(PEER_REPLICA))
        }

    @Test
    fun `what is owed is still sent when the send in flight fails`() =
        owedSurvives { error("the link refused the frame") }

    /** A seam's own time limit reaches the replicator as a cancellation, with nothing cancelled. */
    @Test
    fun `what is owed is still sent when the send in flight times out inside the seam`() =
        owedSurvives { withTimeout(Duration.ZERO) { awaitCancellation() } }

    private fun owedSurvives(end: suspend () -> Unit) =
        test { rig ->
            rig.write(0)
            rig.receive(PEER_REPLICA, 1L)
            runCurrent()
            val inFlight = rig.seam.waiting.map { decode(it)::class }.toSet()
            rig.seam.endWaitingWith(end)
            rig.write(1)
            rig.receive(PEER_REPLICA, 2L)
            runCurrent()
            rig.seam.open()
            runCurrent()
            val written = rig.quilter.deliveredLocal.value
            assertAll(
                {
                    assertTrue(
                        inFlight.containsAll(setOf(QuiltMessage.Delivered::class, QuiltMessage.Ack::class)),
                        "rig: one of each was in flight, was $inFlight",
                    )
                },
                { assertEquals(written, rig.announced().lastOrNull(), "the newest announcement") },
                { assertEquals(2L, rig.acks(PEER_REPLICA).lastOrNull(), "the highest ack") },
            )
        }

    /** The seam never ends the old link's send, so only the departure can free its place. */
    @Test
    fun `a peer that comes back is acked although its old ack never ended`() =
        test { rig ->
            rig.receive(PEER_REPLICA, 1L)
            runCurrent()
            val stuck = rig.seam.waiting.count { decode(it) is QuiltMessage.Ack }
            rig.fake.removePeer(PEER)
            runCurrent()
            rig.fake.addPeer(PEER)
            rig.seam.holding = false
            runCurrent()
            rig.receive(PEER_REPLICA, 2L)
            runCurrent()
            assertAll(
                { assertEquals(1, stuck, "rig: an ack was waiting when the peer left") },
                { assertEquals(listOf(2L), rig.acks(PEER_REPLICA)) },
            )
        }

    private fun test(body: suspend TestScope.(Rig) -> Unit) =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) { body(rig()) }

    private fun decode(bytes: ByteArray): QuiltMessage<Rga<String>> = Cbor.decodeFromByteArray(serializer, bytes)

    private fun TestScope.rig(): Rig {
        val fake = FakeSeam(selfId = PeerId(self.value), initialPeers = setOf(PeerId(self.value), PEER))
        val seam = GatedSeam(fake)
        val quilter = Quilter(
            replica = self,
            seam = seam,
            initial = Rga.empty(),
            messageSerializer = serializer,
            scope = backgroundScope,
            config = QuilterConfig(antiEntropyInterval = 1.hours, fullStateRetryLimit = 0, expectVirtualTime = true),
            clock = MonotonicMillis { testScheduler.currentTime },
            random = Random(1),
        )
        runCurrent()
        return Rig(quilter, seam, fake)
    }

    private inner class Rig(val quilter: Quilter<Rga<String>>, val seam: GatedSeam, val fake: FakeSeam) {
        fun write(i: Int) = quilter.mutate { insert(it, self, i) }

        /** [author]'s delta number [seq], handed over by [PEER]. */
        suspend fun receive(author: ReplicaId, seq: Long) {
            val delta = Rga.empty<String>()
            fake.deliver(PEER, Cbor.encodeToByteArray(serializer, QuiltMessage.Delta(author, seq, delta)))
        }

        fun announced() = fake.broadcasts.mapNotNull { (decode(it) as? QuiltMessage.Delivered)?.vector }

        fun acks(author: ReplicaId): List<Long> =
            fake.directed.mapNotNull { decode(it.second) as? QuiltMessage.Ack }.filter { it.sender == author }.map { it.seq }

        private fun insert(list: Rga<String>, author: ReplicaId, i: Int) =
            Patch(Rga.empty<String>().apply(list.insertAfter(author, RgaId.HEAD, "w$i").second))
    }

    /** Holds every send until [open], then lets it and every later one through to [inner]. */
    private class GatedSeam(private val inner: FakeSeam) : Seam by inner {
        private val gate = CompletableDeferred<Unit>()
        private var doomed = emptyList<ByteArray>()
        private var end: suspend () -> Unit = {}
        val waiting = mutableListOf<ByteArray>()

        /** `false` lets later sends through and leaves the ones already waiting where they are. */
        var holding = true

        fun open() {
            holding = false
            gate.complete(Unit)
        }

        /** Once the gate opens, the sends that wait now run [end], which throws, and are not sent. */
        fun endWaitingWith(end: suspend () -> Unit) {
            doomed = waiting.toList()
            this.end = end
        }

        override suspend fun broadcast(payload: ByteArray) {
            hold(payload)
            inner.broadcast(payload)
        }

        override suspend fun sendTo(peer: PeerId, payload: ByteArray) {
            hold(payload)
            inner.sendTo(peer, payload)
        }

        private suspend fun hold(payload: ByteArray) {
            if (!holding) return
            waiting += payload
            try {
                gate.await()
                if (doomed.any { it === payload }) end()
            } finally {
                waiting -= payload
            }
        }
    }

    private companion object {
        val PEER = PeerId("peer")
        val PEER_REPLICA = ReplicaId("peer")
        val OTHER_REPLICA = ReplicaId("other")
        const val WRITES = 300
    }
}
