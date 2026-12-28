@file:OptIn(
    kotlinx.serialization.ExperimentalSerializationApi::class,
    kotlinx.coroutines.ExperimentalCoroutinesApi::class,
)

package us.tractat.kuilt.quilter

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.cbor.Cbor
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.crdt.GSet
import us.tractat.kuilt.crdt.Patch
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.test.FakeSeam
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

private val MSG_SER = QuiltMessage.serializer(GSet.serializer(String.serializer()))

private fun encodeMsg(msg: QuiltMessage<GSet<String>>): ByteArray = Cbor.encodeToByteArray(MSG_SER, msg)

private fun decodeMsg(bytes: ByteArray): QuiltMessage<GSet<String>> = Cbor.decodeFromByteArray(MSG_SER, bytes)

/**
 * A new [Quilter] under a [ReplicaId] an earlier one used numbers its deltas from 1 again (#3692).
 * A peer still holding the earlier one's receive cursor used to take them for duplicates, ack them
 * and drop them, so they reached it only through anti-entropy.
 *
 * Anti-entropy and the first-contact retry are off in every test, so nothing here can be healed by
 * a timer: what arrives, arrived through the deltas.
 */
class QuilterRestartedReplicaTest {

    private val quiet = QuilterConfig(antiEntropyInterval = 24.hours, fullStateRetryLimit = 0, expectVirtualTime = true)

    private val reused = ReplicaId("reused")
    private val self = PeerId("self")
    private val peer = PeerId("rejoiner")

    private fun TestScope.quilterOn(
        seam: Seam,
        replica: ReplicaId = ReplicaId(seam.selfId.value),
        scope: CoroutineScope = backgroundScope,
    ) = Quilter(
        replica = replica,
        seam = seam,
        initial = GSet.empty(),
        messageSerializer = MSG_SER,
        scope = scope,
        config = quiet,
        clock = MonotonicMillis { testScheduler.currentTime },
        random = Random(7),
    )

    /** Counts what [delegate] sends, so a test can tell a settled pair from one still talking. */
    private class CountingSeam(private val delegate: Seam) : Seam by delegate {
        val sent = mutableListOf<QuiltMessage<GSet<String>>>()

        override suspend fun broadcast(payload: ByteArray) {
            sent += decodeMsg(payload)
            delegate.broadcast(payload)
        }

        override suspend fun sendTo(peer: PeerId, payload: ByteArray) {
            sent += decodeMsg(payload)
            delegate.sendTo(peer, payload)
        }

        fun wholeStates(): Int = sent.count { it is QuiltMessage.FullState || it is QuiltMessage.StateReply }
    }

    private fun Quilter<GSet<String>>.add(vararg elements: String) = elements.forEach { apply(Patch(GSet.of(it))) }

    private fun TestScope.settle() {
        testScheduler.advanceTimeBy(1.seconds)
        testScheduler.runCurrent()
    }

    private fun delta(seq: Long, element: String): ByteArray =
        encodeMsg(QuiltMessage.Delta(sender = reused, seq = seq, delta = GSet.of(element)))

    /** Delivers each frame and lets its answer leave, since acks that wait together are sent as one. */
    private suspend fun TestScope.deliverEach(seam: FakeSeam, frames: Iterable<ByteArray>) = frames.forEach {
        seam.deliver(peer, it)
        settle()
    }

    private fun FakeSeam.received(): List<QuiltMessage<GSet<String>>> = directed.map { decodeMsg(it.second) }

    private fun List<QuiltMessage<GSet<String>>>.acks(): List<Long> =
        mapNotNull { (it as? QuiltMessage.Ack)?.seq }

    private fun List<QuiltMessage<GSet<String>>>.resends(): List<LongRange> =
        mapNotNull { msg -> (msg as? QuiltMessage.Resend)?.let { it.fromSeq..it.toSeq } }

    @Test
    fun aNewInstanceBesideTheOldOneIsHeardAtOnce() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val loom = InMemoryLoom()
            val host = CountingSeam(loom.host(Pattern("restart")))
            val hostQuilter = quilterOn(host)
            val old = quilterOn(loom.join(InMemoryTag("old")), replica = reused)
            settle()
            old.add("a", "b", "c")
            settle()
            assertEquals(setOf("a", "b", "c"), hostQuilter.state.value.elements, "rig: the host heard the old instance")

            val freshSeam = CountingSeam(loom.join(InMemoryTag("new")))
            val fresh = quilterOn(freshSeam, replica = reused)
            settle()
            val statesBefore = host.wholeStates() + freshSeam.wholeStates()
            fresh.add("d")
            settle()
            val afterFirst = hostQuilter.state.value.elements
            fresh.add("e", "f", "g")
            settle()
            val framesWhenSettled = host.sent.size + freshSeam.sent.size
            testScheduler.advanceTimeBy(10.minutes)

            assertAll(
                { assertEquals(setOf("a", "b", "c", "d"), afterFirst, "the first write") },
                { assertEquals(setOf("a", "b", "c", "d", "e", "f", "g"), hostQuilter.state.value.elements, "later writes") },
                { assertEquals(statesBefore, host.wholeStates() + freshSeam.wholeStates(), "no whole state was needed") },
                { assertEquals(framesWhenSettled, host.sent.size + freshSeam.sent.size, "the pair goes quiet") },
            )
        }

    @Test
    fun aNewInstanceAfterTheOldOneClosedIsHeardAtOnce() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val loom = InMemoryLoom()
            val host = CountingSeam(loom.host(Pattern("restart")))
            val hostQuilter = quilterOn(host)
            val oldSeam = loom.weave(Rendezvous.Existing(InMemoryTag("old"), selfId = peer))
            val old = quilterOn(oldSeam, replica = reused)
            settle()
            old.add("a", "b", "c")
            settle()
            assertEquals(setOf("a", "b", "c"), hostQuilter.state.value.elements, "rig: the host heard the old instance")
            old.close()
            oldSeam.close()
            settle()

            val freshSeam = CountingSeam(loom.weave(Rendezvous.Existing(InMemoryTag("new"), selfId = peer)))
            val fresh = quilterOn(freshSeam, replica = reused)
            settle()
            fresh.add("d")
            settle()
            val afterFirst = hostQuilter.state.value.elements
            fresh.add("e", "f", "g")
            settle()
            val framesWhenSettled = host.sent.size + freshSeam.sent.size
            testScheduler.advanceTimeBy(10.minutes)

            assertAll(
                { assertEquals(setOf("a", "b", "c", "d"), afterFirst, "the first write") },
                { assertEquals(setOf("a", "b", "c", "d", "e", "f", "g"), hostQuilter.state.value.elements, "later writes") },
                { assertEquals(emptySet(), fresh.pendingDeltasForTest.keys, "every delta was acked and collected") },
                { assertEquals(4L, fresh.universalAckFlow.value, "through the new numbering") },
                { assertEquals(framesWhenSettled, host.sent.size + freshSeam.sent.size, "the pair goes quiet") },
            )
        }

    /**
     * The first delta heard from the new instance is its third. Acking 3 would let it collect 1 and
     * 2, which never arrived, so the gap is asked for and only then acked.
     */
    @Test
    fun aRestartHeardPartWayAsksForWhatCameBeforeAndAcksNothingUntilThen() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val seam = FakeSeam(selfId = self, initialPeers = setOf(self, peer))
            val quilter = quilterOn(seam)
            settle()
            deliverEach(seam, (1L..5L).map { delta(it, "old-$it") })
            val before = seam.received().size
            assertEquals(listOf(1L, 2L, 3L, 4L, 5L), seam.received().acks(), "rig: the old numbering reached 5")

            seam.deliver(peer, delta(3L, "new-3"))
            settle()
            val onThird = seam.received().drop(before)
            deliverEach(seam, listOf(delta(1L, "new-1"), delta(2L, "new-2")))
            val all = seam.received().drop(before)
            val old = (1..5).map { "old-$it" }.toSet()

            assertAll(
                { assertEquals(listOf(1L..2L), onThird.resends(), "asks for the two it never heard") },
                { assertEquals(emptyList(), onThird.acks(), "acks nothing while they are missing") },
                { assertEquals(old + setOf("new-1", "new-2", "new-3"), quilter.state.value.elements) },
                { assertEquals(listOf(1L, 3L), all.acks(), "then acks 1, and 3 once 2 closed the gap") },
                { assertEquals(1, all.resends().size, "and asks only once") },
            )
        }

    @Test
    fun duplicatesAndReorderedDeltasDrawOnlyAcks() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val seam = FakeSeam(selfId = self, initialPeers = setOf(self, peer))
            val quilter = quilterOn(seam)
            settle()
            val before = seam.received().size
            // 3 overtakes 2, so one Resend is due; the late 2 closes that gap.
            deliverEach(seam, listOf(1L, 3L, 2L, 4L, 5L).map { delta(it, "e-$it") })
            val inOrder = seam.received().drop(before)
            repeat(20) { deliverEach(seam, (5L downTo 1L).map { delta(it, "e-$it") }) }
            val again = seam.received().drop(before + inOrder.size)

            assertAll(
                { assertEquals(listOf(2L..2L), inOrder.resends(), "rig: the reorder opened one gap") },
                { assertEquals(100, again.size, "one frame for each duplicate") },
                { assertEquals(100, again.acks().size, "and that frame is an ack") },
                { assertEquals((1..5).map { "e-$it" }.toSet(), quilter.state.value.elements) },
            )
            seam.deliver(peer, delta(6L, "e-6"))
            settle()
            assertEquals(6L, seam.received().acks().last(), "the cursor stayed where it was")
        }

    /** An ack meant for the instance before, naming a seq this one never minted, collects nothing. */
    @Test
    fun anAckForTheEarlierInstanceCollectsNothing() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val seam = FakeSeam(selfId = self, initialPeers = setOf(self, peer))
            val quilter = quilterOn(seam, replica = reused)
            settle()
            quilter.add("a")
            settle()
            fun ack(seq: Long) = encodeMsg(QuiltMessage.Ack(acker = ReplicaId(peer.value), sender = reused, seq = seq))

            seam.deliver(peer, ack(5L))
            quilter.add("b")
            settle()
            val afterStale = quilter.pendingDeltasForTest.keys.toSet()
            val watermarkAfterStale = quilter.universalAckFlow.value
            seam.deliver(peer, ack(2L))
            settle()

            assertAll(
                { assertEquals(setOf(1L, 2L), afterStale, "both writes stay buffered") },
                { assertEquals(0L, watermarkAfterStale, "and the watermark does not claim them") },
                { assertEquals(emptySet(), quilter.pendingDeltasForTest.keys, "its own ack still collects") },
            )
        }

    /**
     * An ack for the old numbering is owed behind a send that has not ended when the new numbering
     * starts. The two share a slot that keeps the highest, so the new one's ack would be lost to it.
     */
    @Test
    fun anAckOwedToTheOldNumberingDoesNotReplaceTheNewOnes() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val fake = FakeSeam(selfId = self, initialPeers = setOf(self, peer))
            val gate = CompletableDeferred<Unit>()
            val seam = object : Seam by fake {
                override suspend fun sendTo(peer: PeerId, payload: ByteArray) {
                    if (decodeMsg(payload) is QuiltMessage.Ack) gate.await()
                    fake.sendTo(peer, payload)
                }
            }
            quilterOn(seam)
            settle()
            fake.deliver(peer, delta(1L, "old-1"))
            settle()
            (2L..5L).forEach { fake.deliver(peer, delta(it, "old-$it")) }
            fake.deliver(peer, delta(1L, "new-1"))
            settle()
            assertEquals(emptyList(), fake.received().acks(), "rig: the first ack is still being sent")
            gate.complete(Unit)
            settle()

            assertEquals(listOf(1L, 1L), fake.received().acks(), "the ack owed is the new numbering's")
        }
}
