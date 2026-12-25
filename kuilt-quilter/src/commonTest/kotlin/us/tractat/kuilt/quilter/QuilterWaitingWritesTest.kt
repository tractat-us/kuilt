@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class, kotlinx.serialization.ExperimentalSerializationApi::class)

package us.tractat.kuilt.quilter

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.cbor.Cbor
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.crdt.GCounter
import us.tractat.kuilt.crdt.LWWMap
import us.tractat.kuilt.crdt.Patch
import us.tractat.kuilt.crdt.Quilted
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.crdt.Rga
import us.tractat.kuilt.crdt.RgaId
import us.tractat.kuilt.crdt.piece
import us.tractat.kuilt.test.FakeSeam
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours

/**
 * How much a [Quilter] leaves waiting in a [Seam] whose `broadcast` waits for one peer that has
 * stopped reading (#4452).
 *
 * The seam is the shape `:kuilt-nw` has once that peer's queue is full: a broadcast reaches the peers
 * with room at once, and then waits for the stalled one. Two peers are linked, `reading` and `stalled`.
 *
 * The limit asserted is **twice the encoded state**, from the ruling on #4452 that a backlog heavier
 * than the snapshot is not worth sending: sends that weigh up to one state, and one more. What is held
 * back is one joined delta, which weighs no more than the state. Each test
 * first asserts that sends did wait, so a seam that let them through cannot pass it.
 *
 * The anti-entropy tick is an hour away and first-contact retries are off, so nothing here is timed.
 */
class QuilterWaitingWritesTest {
    private val self = ReplicaId("self")

    @Test
    fun `overwrites behind a stalled peer wait as no more than twice the state`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val rig = rig(LWWMap.empty(), MAP)
            repeat(WRITES) { rig.quilter.apply(overwrite(rig.quilter.state.value, it)) }
            testScheduler.runCurrent()
            rig.assertWaitingIsBounded()
        }

    @Test
    fun `increments behind a stalled peer wait as no more than twice the state`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val rig = rig(GCounter.ZERO, GCounter.serializer())
            repeat(WRITES) { rig.quilter.mutate { it.inc(self) } }
            testScheduler.runCurrent()
            rig.assertWaitingIsBounded()
        }

    /** A list also announces what it has delivered, so each write leaves two sends waiting. */
    @Test
    fun `one delivered announcement at most waits behind a stalled peer`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val rig = rig(Rga.empty(), Rga.wireSerializer(String.serializer()))
            repeat(LIST_WRITES) { i ->
                rig.quilter.mutate { list -> Patch(Rga.empty<String>().apply(list.insertAfter(self, RgaId.HEAD, "w$i").second)) }
            }
            testScheduler.runCurrent()
            val announcements = rig.waiting().count { rig.decode(it) is QuiltMessage.Delivered }
            assertAll(
                { assertEquals(LIST_WRITES, rig.quilter.state.value.toList().size, "rig: every write landed") },
                { assertTrue(announcements > 0, "rig: an announcement is waiting") },
                { assertTrue(announcements <= 1, "each announcement covers the last, yet $announcements wait") },
            )
        }

    /** Below the limit a stalled peer costs the others nothing. [QuilterHeldWritesTest] has what happens above it. */
    @Test
    fun `a stalled peer holds up nothing for a reading peer while what waits is lighter than the state`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            var full = LWWMap.empty<String, String>()
            repeat(KEYS) { full = full.piece(overwrite(full, it)) }
            val rig = rig(full, MAP)
            val writes = KEYS / 2
            repeat(writes) { rig.quilter.apply(overwrite(rig.quilter.state.value, KEYS + it)) }
            testScheduler.runCurrent()
            val received = rig.seam.reachedReading.mapNotNull { rig.decode(it) as? QuiltMessage.Delta }
            assertAll(
                { assertEquals(writes, rig.waiting().size, "rig: every send is waiting for the stalled peer") },
                { assertEquals((1L..writes).toList(), received.map { it.seq }, "the reading peer has every delta") },
            )
        }

    /** Above it, the reading peer waits too: `broadcast` is one call for both. Ruled on #4452. */
    @Test
    fun `a reading peer gets no more writes once what waits outweighs the state`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val rig = rig(LWWMap.empty(), MAP)
            repeat(WRITES) { rig.quilter.apply(overwrite(rig.quilter.state.value, it)) }
            testScheduler.runCurrent()
            val received = rig.seam.reachedReading.count { rig.decode(it) is QuiltMessage.Delta }
            assertAll(
                { assertEquals(rig.waiting().size, received, "it has what was sent") },
                { assertTrue(received < WRITES, "and the rest is held") },
                { assertEquals(1, rig.quilter.heldForTest.size, "as one delta") },
            )
        }

    /**
     * Writes joined into one delta before they are numbered need no new message. The
     * receiver takes them under one seq, acks it, and asks for nothing.
     */
    @Test
    fun `writes merged before they are numbered are an ordinary delta`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            var written = LWWMap.empty<String, String>()
            var merged = LWWMap.empty<String, String>()
            repeat(WRITES) {
                val patch = overwrite(written, it)
                written = written.piece(patch)
                merged = merged.piece(patch)
            }
            val rig = rig(LWWMap.empty(), MAP)
            testScheduler.runCurrent()
            val before = rig.seam.directedToReading.size
            val writer = ReplicaId(READING.value)
            val frame = Cbor.encodeToByteArray(rig.messages, QuiltMessage.Delta(writer, seq = 1L, delta = merged))
            rig.fake.deliver(READING, frame)
            testScheduler.runCurrent()
            val answers = rig.seam.directedToReading.drop(before).map(rig::decode)
            assertAll(
                { assertEquals(written, rig.quilter.state.value, "every write arrived") },
                { assertEquals(listOf(1L), answers.map { (it as? QuiltMessage.Ack)?.seq }, "one ack, and no Resend") },
                {
                    val state = rig.stateBytes()
                    assertTrue(frame.size <= state, "$WRITES writes merge into ${frame.size} bytes; the state is $state")
                },
            )
        }

    private fun overwrite(state: LWWMap<String, String>, i: Int): Patch<LWWMap<String, String>> =
        state.set(self, timestamp = i.toLong(), key = "k${i % KEYS}", value = "$i".padEnd(VALUE_CHARS, 'v'))

    private fun <S : Quilted<S>> TestScope.rig(initial: S, state: KSerializer<S>): Rig<S> {
        val fake = FakeSeam(selfId = PeerId(self.value), initialPeers = setOf(PeerId(self.value), READING, STALLED))
        val seam = OneStalledPeerSeam(fake)
        val messages = QuiltMessage.serializer(state)
        val quilter = Quilter(
            replica = self,
            seam = seam,
            initial = initial,
            messageSerializer = messages,
            scope = backgroundScope,
            config = QuilterConfig(antiEntropyInterval = 1.hours, fullStateRetryLimit = 0, expectVirtualTime = true),
            clock = MonotonicMillis { testScheduler.currentTime },
            random = Random(1),
        )
        testScheduler.runCurrent()
        return Rig(quilter, seam, fake, messages)
    }

    private class Rig<S : Quilted<S>>(
        val quilter: Quilter<S>,
        val seam: OneStalledPeerSeam,
        val fake: FakeSeam,
        val messages: KSerializer<QuiltMessage<S>>,
    ) {
        /** The broadcasts still inside the seam. First contact's directed sends are not a write's. */
        fun waiting(): List<ByteArray> = seam.waitingBroadcasts.toList()

        fun decode(bytes: ByteArray): QuiltMessage<S> = Cbor.decodeFromByteArray(messages, bytes)

        fun stateBytes(): Int =
            Cbor.encodeToByteArray(messages, QuiltMessage.FullState(quilter.replica, quilter.state.value, WRITES.toLong())).size

        fun assertWaitingIsBounded() {
            val sends = waiting().size
            val bytes = waiting().sumOf { it.size }
            val state = stateBytes()
            assertAll(
                { assertTrue(sends > 0, "rig: sends are waiting for the stalled peer") },
                { assertTrue(bytes <= 2 * state, "$sends sends wait, $bytes bytes, for a state of $state bytes") },
                { assertEquals(1, quilter.heldForTest.size, "the other writes are held as one delta") },
            )
        }
    }

    /** Reaches [READING] at once, then waits for [STALLED], which never takes anything. */
    private class OneStalledPeerSeam(private val inner: FakeSeam) : Seam by inner {
        private val never = CompletableDeferred<Unit>()
        val waitingBroadcasts = mutableListOf<ByteArray>()
        val reachedReading = mutableListOf<ByteArray>()
        val directedToReading: List<ByteArray> get() = inner.directed.filter { it.first == READING }.map { it.second }

        override suspend fun broadcast(payload: ByteArray) {
            reachedReading += payload
            waitingBroadcasts += payload
            try {
                never.await()
            } finally {
                waitingBroadcasts -= payload
            }
        }

        override suspend fun sendTo(peer: PeerId, payload: ByteArray) {
            if (peer == STALLED) never.await()
            inner.sendTo(peer, payload)
        }
    }

    private companion object {
        val READING = PeerId("reading")
        val STALLED = PeerId("stalled")
        val MAP = LWWMap.serializer(String.serializer(), String.serializer())
        const val WRITES = 4_000
        const val LIST_WRITES = 500
        const val KEYS = 40
        const val VALUE_CHARS = 1_000
    }
}
