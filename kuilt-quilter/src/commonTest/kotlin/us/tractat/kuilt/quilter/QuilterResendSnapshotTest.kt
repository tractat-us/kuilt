@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package us.tractat.kuilt.quilter

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.BinaryFormat
import kotlinx.serialization.SerializationStrategy
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.cbor.Cbor
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PayloadTooLarge
import us.tractat.kuilt.core.PeerId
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
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/**
 * What a [QuiltMessage.Resend] is answered with while every delta it asks for is still buffered
 * (#4452): the deltas, or one [QuiltMessage.FullState] when the deltas weigh more than the state.
 *
 * Weight is the size of the frames, never their number. A one-element [GSet] delta costs its
 * envelope as well as its element, so many small writes outweigh the state they built ([WRITES]
 * from a tiny start), while a few of them weigh nothing beside a state that holds [bulk].
 *
 * The anti-entropy tick is an hour away and first-contact retries are off, so every whole state
 * past first contact is an answer to a Resend. Each test asserts that the range it asks for is
 * wholly buffered: a range with a hole was answered with a whole state before #4452 too.
 */
class QuilterResendSnapshotTest {

    private val msgSer = QuiltCodec(GSet.serializer(String.serializer()))
    private val self = PeerId("self")
    private val selfReplica = ReplicaId(self.value)
    private val peer = PeerId("peer-1")
    private val bulk = "b".repeat(20_000)

    private val config = QuilterConfig(
        antiEntropyInterval = 1.hours,
        fullStateRetryLimit = 0,
        resendRetryInterval = 30.seconds,
        expectVirtualTime = true,
    )

    private fun decoded(bytes: ByteArray): QuiltMessage = msgSer.decode(bytes)

    private fun isWholeState(bytes: ByteArray): Boolean = decoded(bytes).carriesWholeState()

    private fun resend(from: Long, to: Long): ByteArray =
        msgSer.encode(QuiltMessage.Resend(ReplicaId(peer.value), selfReplica, fromSeq = from, toSeq = to))

    private fun wholeStates(seam: FakeSeam): List<QuiltMessage.FullState> =
        seam.directed.filter { it.first == peer }.mapNotNull { decoded(it.second) as? QuiltMessage.FullState }

    private fun deltaSeqs(seam: FakeSeam): List<Long> =
        seam.broadcasts.mapNotNull { (decoded(it) as? QuiltMessage.Delta)?.seq }

    private fun TestScope.quilterOn(
        seam: Seam,
        initial: GSet<String> = GSet.of("x"),
        binaryFormat: BinaryFormat = Cbor,
    ) = Quilter(
        replica = ReplicaId(seam.selfId.value),
        seam = seam,
        initial = initial,
        stateSerializer = msgSer.stateSerializer,
        scope = backgroundScope,
        config = config,
        clock = MonotonicMillis { testScheduler.currentTime },
        binaryFormat = binaryFormat,
        random = Random(1),
    )

    /** Lets each write's send finish before the next, so each goes out as a delta of its own. */
    private fun TestScope.write(quilter: Quilter<GSet<String>>, count: Int) {
        repeat(count) {
            quilter.apply(Patch(GSet.of("w$it")))
            testScheduler.runCurrent()
        }
    }

    private suspend fun TestScope.ask(seam: FakeSeam, from: Long, to: Long) {
        seam.deliver(peer, resend(from, to))
        testScheduler.runCurrent()
    }

    @Test
    fun `a backlog heavier than the state is answered with one whole state and no delta`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val seam = FakeSeam(selfId = self, initialPeers = setOf(self, peer))
            val quilter = quilterOn(seam)
            testScheduler.runCurrent()
            write(quilter, WRITES)
            val buffered = quilter.pendingDeltasForTest.keys.toSet()
            val firstContact = wholeStates(seam).size
            val firstSends = deltaSeqs(seam)

            ask(seam, 1L, WRITES.toLong())
            val answers = wholeStates(seam).drop(firstContact)

            assertAll(
                { assertEquals((1L..WRITES).toSet(), buffered, "rig: every delta asked for is still buffered") },
                { assertEquals((1L..WRITES).toList(), firstSends, "rig: each write was broadcast once") },
                { assertEquals(1, answers.size, "one whole state answers the Resend") },
                { assertEquals(quilter.state.value, msgSer.stateIn(answers.firstOrNull()), "it is the current state") },
                { assertEquals(WRITES.toLong(), answers.firstOrNull()?.upThrough, "it covers the whole backlog") },
                { assertEquals(firstSends, deltaSeqs(seam), "no delta is replayed beside it") },
            )
        }

    @Test
    fun `a gap lighter than the state is answered with its deltas alone`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val seam = FakeSeam(selfId = self, initialPeers = setOf(self, peer))
            val quilter = quilterOn(seam)
            testScheduler.runCurrent()
            write(quilter, WRITES)
            val buffered = quilter.pendingDeltasForTest.keys.toSet()
            val wholeStatesBefore = wholeStates(seam).size
            val sendsBefore = deltaSeqs(seam).size

            ask(seam, 7L, 8L)

            assertAll(
                { assertTrue(buffered.containsAll(listOf(7L, 8L)), "rig: both deltas asked for are still buffered") },
                { assertEquals(listOf(7L, 8L), deltaSeqs(seam).drop(sendsBefore), "the two deltas are replayed") },
                { assertEquals(wholeStatesBefore, wholeStates(seam).size, "and no whole state is sent") },
            )
        }

    /**
     * The state was last encoded at first contact, when it was tiny, and has grown since. Judged
     * against that old size the gap is heavier; against the state as it is, far lighter.
     */
    @Test
    fun `a state that has grown since it was last encoded is weighed as it is now`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val seam = FakeSeam(selfId = self, initialPeers = setOf(self, peer))
            val quilter = quilterOn(seam)
            testScheduler.runCurrent()
            write(quilter, WRITES)
            quilter.apply(Patch(GSet.of(bulk)))
            testScheduler.runCurrent()
            val buffered = quilter.pendingDeltasForTest.keys.toSet()
            val wholeStatesBefore = wholeStates(seam).size
            val sendsBefore = deltaSeqs(seam).size

            ask(seam, 1L, WRITES.toLong())

            assertAll(
                { assertEquals((1L..WRITES + 1).toSet(), buffered, "rig: every delta is still buffered") },
                { assertEquals(WRITES, deltaSeqs(seam).size - sendsBefore, "the range is replayed") },
                { assertEquals(wholeStatesBefore, wholeStates(seam).size, "and no whole state is sent") },
            )
        }

    /**
     * The seam refuses a frame the size of the state, so the snapshot could never arrive, and the
     * requester would ask for ever. Every delta fits, so they are what it gets, as before #4452.
     */
    @Test
    fun `a state too large for the seam to carry leaves the deltas to close the gap`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val fake = FakeSeam(selfId = self, initialPeers = setOf(self, peer))
            val seam = NarrowSeam(fake, maxPayloadBytes = 150)
            val quilter = quilterOn(seam)
            testScheduler.runCurrent()
            write(quilter, WRITES)
            val buffered = quilter.pendingDeltasForTest
            val rangeBytes = buffered.values.sumOf { it.encodedBytes }
            val stateBytes = msgSer.encode(msgSer.fullState(selfReplica, quilter.state.value, upThrough = WRITES.toLong()),
            ).size
            val sendsBefore = deltaSeqs(fake).size

            ask(fake, 1L, WRITES.toLong())

            assertAll(
                { assertEquals((1L..WRITES).toSet(), buffered.keys.toSet(), "rig: every delta is still buffered") },
                { assertTrue(rangeBytes > stateBytes, "rig: $rangeBytes B of deltas outweigh a $stateBytes B state") },
                { assertTrue(stateBytes > seam.maxPayloadBytes, "rig: which the seam cannot carry") },
                { assertEquals((1L..WRITES).toList(), deltaSeqs(fake).drop(sendsBefore), "the range is replayed") },
                { assertEquals(0, seam.refused, "and no whole state is tried") },
            )
        }

    /** The link holds the first answer. Every Resend after it asks for a state already on its way. */
    /** A replay goes to the whole room, so small Resends must not buy many of them, whoever sends them and however it cuts the range (#4572). */
    @Test
    fun `a delta is replayed once in a while however often it is asked for`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val seam = FakeSeam(selfId = self, initialPeers = setOf(self, peer))
            val quilter = quilterOn(seam)
            testScheduler.runCurrent()
            write(quilter, 50)
            suspend fun replays(during: suspend () -> Unit): Map<Long, Int> {
                val before = seam.broadcasts.size
                during()
                return seam.broadcasts.drop(before).mapNotNull { (decoded(it) as? QuiltMessage.Delta)?.seq }.groupingBy { it }.eachCount()
            }
            suspend fun asks(deltasOnly: Boolean) = repeat(100) { again ->
                val from = 1L + again % 10
                seam.deliver(peer, msgSer.encode(QuiltMessage.Resend(ReplicaId(peer.value), selfReplica, from, 50L, deltasOnly = deltasOnly)))
                testScheduler.runCurrent()
            }

            val atOnce = replays { asks(deltasOnly = true) }
            testScheduler.advanceTimeBy(REPLAY_PAUSE.inWholeMilliseconds)
            val later = replays { asks(deltasOnly = true) }
            testScheduler.advanceTimeBy(REPLAY_PAUSE.inWholeMilliseconds)
            val plain = replays { repeat(100) { ask(seam, 1L + it % 3, 3) } }

            assertAll(
                { assertEquals((1L..50L).associateWith { 1 }, atOnce, "each once") },
                { assertEquals((1L..50L).associateWith { 1 }, later, "and once more after a pause, since a replay can be lost") },
                { assertEquals((1L..3L).associateWith { 1 }, plain, "the same for a Resend that a whole state could answer") },
            )
        }

    @Test
    fun `repeated Resends hold one whole state in flight and one owed`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val fake = FakeSeam(selfId = self, initialPeers = setOf(self, peer))
            val seam = HeldWholeStates(fake, ::isWholeState)
            val quilter = quilterOn(seam)
            testScheduler.runCurrent()
            write(quilter, WRITES)
            val buffered = quilter.pendingDeltasForTest.keys.toSet()
            val firstContact = seam.started
            val sendsBefore = deltaSeqs(fake).size

            seam.held.value = true
            repeat(6) { ask(fake, 1L, WRITES.toLong()) }
            val startedWhileHeld = seam.started - firstContact
            seam.held.value = false
            testScheduler.runCurrent()

            assertAll(
                { assertEquals((1L..WRITES).toSet(), buffered, "rig: every delta asked for is still buffered") },
                { assertEquals(1, startedWhileHeld, "one whole state in flight, however often it is asked for") },
                { assertEquals(2, seam.started - firstContact, "then exactly one more for everything asked since") },
                { assertEquals(sendsBefore, deltaSeqs(fake).size, "and no delta is replayed") },
            )
        }

    /**
     * A peer can send Resends at will, and each is handled under the replicator's lock. A light one
     * on a busy, large state must not encode that state to find out that it is light, and one that
     * names an absurd range must stop at the first delta that does not exist.
     */
    @Test
    fun `a light Resend encodes no whole state and an endless range ends at the first missing delta`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val format = WholeStateCounter()
            val seam = FakeSeam(selfId = self, initialPeers = setOf(self, peer))
            val quilter = quilterOn(seam, initial = GSet.of(bulk), binaryFormat = format)
            testScheduler.runCurrent()
            val encodedBefore = format.wholeStates
            val sendsBefore = deltaSeqs(seam).size

            repeat(20) { i ->
                quilter.apply(Patch(GSet.of("w$i")))
                ask(seam, i + 1L, i + 1L)
            }
            val encodedByLight = format.wholeStates - encodedBefore
            val replayed = deltaSeqs(seam).size - sendsBefore - 20
            val wholeStatesBefore = wholeStates(seam).size
            ask(seam, 1L, Long.MAX_VALUE)

            assertAll(
                { assertEquals(20, replayed, "rig: each light Resend was answered with its delta") },
                { assertEquals(0, encodedByLight, "and none of them encoded the whole state") },
                { assertEquals(1, wholeStates(seam).size - wholeStatesBefore, "a range with a hole gets a whole state") },
            )
        }

    /** A heavy Resend repeated at one state measures it at most once; the rest are its answers. */
    @Test
    fun `a heavy Resend repeated at one state measures the state once`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val format = WholeStateCounter()
            val fake = FakeSeam(selfId = self, initialPeers = setOf(self, peer))
            val seam = HeldWholeStates(fake, ::isWholeState)
            val quilter = quilterOn(seam, binaryFormat = format)
            testScheduler.runCurrent()
            write(quilter, WRITES)
            val encodedBefore = format.wholeStates

            seam.held.value = true
            repeat(10) { ask(fake, 1L, WRITES.toLong()) }

            assertEquals(2, format.wholeStates - encodedBefore, "one encode to weigh the state and one to send it")
        }

    /**
     * The whole path between two replicas: B misses a backlog, one later delta reveals the gap, and
     * the whole state heals it. B's cursor has moved past the backlog and its buffer and retry are
     * gone: it acks everything, takes the next delta as contiguous, and never asks again.
     */
    @Test
    fun `a requester healed by a whole state is caught up and stops asking`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val rig = pairWithLostWrites(lost = WRITES)

            val resendsAtHeal = rig.toA.count { it is QuiltMessage.Resend }
            val statesAtHeal = rig.toB.count { it is QuiltMessage.FullState }
            val pendingAtHeal = rig.a.pendingDeltasForTest.keys.toSet()
            testScheduler.advanceTimeBy(config.resendRetryInterval * 5)
            testScheduler.runCurrent()
            rig.a.apply(Patch(GSet.of("after")))
            testScheduler.runCurrent()

            assertAll(
                { assertEquals((1L..WRITES + 1).toSet(), rig.bufferedAtGap, "rig: A held every lost delta") },
                { assertEquals(1, resendsAtHeal, "rig: the gap was asked for once") },
                { assertEquals(rig.statesBefore + 1, statesAtHeal, "one whole state answers it") },
                { assertEquals(emptySet(), pendingAtHeal, "B acked the state's high-water, so A's buffer is empty") },
                { assertEquals(rig.a.state.value, rig.b.state.value, "the two converge") },
                { assertEquals(emptySet(), rig.a.pendingDeltasForTest.keys.toSet(), "the next delta was contiguous at B") },
                { assertEquals(1, rig.toA.count { it is QuiltMessage.Resend }, "B's retry is gone: no second Resend") },
                { assertEquals(statesAtHeal, rig.toB.count { it is QuiltMessage.FullState }, "and no second whole state") },
            )
        }

    @Test
    fun `a requester with a small gap is healed by deltas`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val rig = pairWithLostWrites(lost = 2, initial = GSet.of(bulk))

            assertAll(
                { assertEquals(setOf(1L, 2L, 3L), rig.bufferedAtGap, "rig: A held every lost delta") },
                { assertEquals(1, rig.toA.count { it is QuiltMessage.Resend }, "rig: the gap was asked for once") },
                { assertEquals(rig.statesBefore, rig.toB.count { it is QuiltMessage.FullState }, "no whole state") },
                { assertEquals(rig.a.state.value, rig.b.state.value, "the two converge") },
                { assertEquals(emptySet(), rig.a.pendingDeltasForTest.keys.toSet(), "and B acked every delta") },
            )
        }

    private class Replicas(
        val a: Quilter<GSet<String>>,
        val b: Quilter<GSet<String>>,
        val toA: List<QuiltMessage>,
        val toB: List<QuiltMessage>,
        val statesBefore: Int,
        val bufferedAtGap: Set<Long>,
    )

    /** A and B in contact; [lost] writes of A's never reach B, then one more does, and all settles. */
    private suspend fun TestScope.pairWithLostWrites(lost: Int, initial: GSet<String> = GSet.of("x")): Replicas {
        val loom = InMemoryLoom()
        val toA = mutableListOf<QuiltMessage>()
        val toB = mutableListOf<QuiltMessage>()
        val seamA = LossySeam(loom.host(Pattern("resend-snapshot"))) { toB += decoded(it) }
        val seamB = LossySeam(loom.join(InMemoryTag("b"))) { toA += decoded(it) }
        val a = quilterOn(seamA, initial)
        val b = quilterOn(seamB, initial)
        testScheduler.runCurrent()
        val statesBefore = toB.count { it is QuiltMessage.FullState }

        seamA.dropBroadcasts = true
        write(a, lost)
        seamA.dropBroadcasts = false
        // Read inside the write's own turn, before B can answer the delta that reveals the gap.
        a.apply(Patch(GSet.of("reveals the gap")))
        val bufferedAtGap = a.pendingDeltasForTest.keys.toSet()
        testScheduler.runCurrent()
        return Replicas(a, b, toA, toB, statesBefore, bufferedAtGap)
    }

    private companion object {
        /** Enough one-element writes that their envelopes outweigh the state they build. */
        const val WRITES = 50
    }
}

/** Records every directed frame it sends, and drops broadcasts while [dropBroadcasts]. */
private class LossySeam(private val delegate: Seam, private val onSendTo: (ByteArray) -> Unit) : Seam by delegate {
    var dropBroadcasts = false

    override suspend fun broadcast(payload: ByteArray) {
        if (!dropBroadcasts) delegate.broadcast(payload)
    }

    override suspend fun sendTo(peer: PeerId, payload: ByteArray) {
        onSendTo(payload)
        delegate.sendTo(peer, payload)
    }
}

/** A seam that carries no frame over [maxPayloadBytes], as [Seam.maxPayloadBytes] requires. */
private class NarrowSeam(private val delegate: Seam, override val maxPayloadBytes: Int) : Seam by delegate {
    var refused = 0
        private set

    override suspend fun broadcast(payload: ByteArray) {
        if (payload.size <= maxPayloadBytes) delegate.broadcast(payload)
    }

    override suspend fun sendTo(peer: PeerId, payload: ByteArray) {
        if (payload.size > maxPayloadBytes) {
            refused++
            throw PayloadTooLarge(payload.size, maxPayloadBytes, reservedBytes = 0)
        }
        delegate.sendTo(peer, payload)
    }
}

/** A seam whose whole-state sends wait while [held]; [started] counts them, waiting or not. */
private class HeldWholeStates(
    private val delegate: Seam,
    private val isWholeState: (ByteArray) -> Boolean,
) : Seam by delegate {
    val held = MutableStateFlow(false)
    var started = 0
        private set

    override suspend fun sendTo(peer: PeerId, payload: ByteArray) {
        if (isWholeState(payload)) {
            started++
            held.first { !it }
        }
        delegate.sendTo(peer, payload)
    }
}

/** Cbor, counting the whole states it encodes, whether to send, to weigh, or to hash. A delta here holds one element. */
private class WholeStateCounter(private val delegate: BinaryFormat = Cbor) : BinaryFormat by delegate {
    var wholeStates = 0
        private set

    override fun <T> encodeToByteArray(serializer: SerializationStrategy<T>, value: T): ByteArray {
        if (value is GSet<*> && value.elements.size > 1) wholeStates++
        return delegate.encodeToByteArray(serializer, value)
    }
}
