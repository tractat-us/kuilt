@file:OptIn(
    kotlinx.serialization.ExperimentalSerializationApi::class,
    kotlinx.coroutines.ExperimentalCoroutinesApi::class,
    us.tractat.kuilt.crdt.CrdtInternalApi::class,
)

package us.tractat.kuilt.quilter

import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.BinaryFormat
import kotlinx.serialization.SerializationException
import kotlinx.serialization.cbor.Cbor
import kotlinx.serialization.serializer
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.crdt.GSet
import us.tractat.kuilt.crdt.Patch
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.crdt.Rga
import us.tractat.kuilt.crdt.RgaId
import us.tractat.kuilt.crdt.VersionVector
import us.tractat.kuilt.test.FakeSeam
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours

/**
 * What one [Quilter] does with a state it cannot read: one that `needs` a newer build, or one that
 * the app's serializer refuses (#4572). [OlderMemberTest] puts such a member in a room.
 */
class QuilterUnreadableStateTest {

    private val self = PeerId("self")
    private val peer = PeerId("peer")
    private val author = ReplicaId(peer.value)
    private val codec = QuiltCodec(GSet.serializer(serializer<String>()))

    private class Rig(
        val seam: FakeSeam,
        val quilter: Quilter<GSet<String>>,
        private val scope: TestScope,
        private val codec: QuiltCodec<GSet<String>>,
        private val from: PeerId,
    ) {
        suspend fun receive(message: QuiltMessage) {
            seam.deliver(from, codec.encode(message))
            settle()
        }

        fun settle() = scope.runCurrent()

        val elements: Set<String> get() = quilter.state.value.elements
        val sent: List<QuiltMessage> get() = (seam.directed.map { it.second } + seam.broadcasts).map { codec.decode(it) }
        val acked: Long get() = sent.filterIsInstance<QuiltMessage.Ack>().maxOfOrNull { it.seq } ?: 0L
        val requests: Int get() = sent.count { it is QuiltMessage.FullStateRequest }
        val resends: List<LongRange> get() = sent.filterIsInstance<QuiltMessage.Resend>().map { it.fromSeq..it.toSeq }
    }

    private fun withPeer(body: suspend Rig.() -> Unit) =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) { rig().body() }

    private fun TestScope.rig(format: BinaryFormat = Cbor): Rig {
        val seam = FakeSeam(self, setOf(self, peer))
        val quilter = Quilter(
            replica = ReplicaId(self.value),
            seam = seam,
            initial = GSet.empty(),
            stateSerializer = codec.stateSerializer,
            scope = backgroundScope,
            config = QuilterConfig(
                antiEntropyInterval = 1.hours,
                fullStateRetryLimit = 0,
                staleDigestSkipLimit = 0,
                expectVirtualTime = true,
            ),
            clock = MonotonicMillis { testScheduler.currentTime },
            binaryFormat = format,
            random = Random(3),
        )
        runCurrent()
        return Rig(seam, quilter, this, codec, peer)
    }

    private fun delta(seq: Long, element: String, needs: Int = 0) =
        QuiltMessage.Delta(author, seq, codec.encodeState(GSet.of(element)), needs)

    private fun whole(vararg elements: String, upThrough: Long, needs: Int = 0) =
        QuiltMessage.FullState(author, codec.encodeState(GSet.of(*elements)), upThrough, needs)

    private fun digest(root: Long, seq: Long) = QuiltMessage.VectorDigest(author, root, VersionVector.of(mapOf(author to seq)))

    /** Whatever the app's format skips: `needs` decides before the state is read at all. */
    @Test
    fun everyKindThatNeedsMoreIsLeftUnreadAndNamesItsSender() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val state = stateWithUnknownField(codec.encodeState(GSet.of("new")))
        suspend fun after(message: QuiltMessage): Rig = rig(Cbor { ignoreUnknownKeys = true }).apply { receive(message) }
        suspend fun each(needs: Int): Map<String, Rig> = mapOf(
            "delta" to after(QuiltMessage.Delta(author, 1L, state, needs)),
            "fullState" to after(QuiltMessage.FullState(author, state, 1L, needs)),
            "stateReply" to after(QuiltMessage.StateReply(author, state, 1L, needs)),
        )
        val tooNew = each(needs = KNOWN_NEEDS + 1)
        val known = each(needs = KNOWN_NEEDS)

        assertAll(
            *tooNew.flatMap { (kind, rig) ->
                listOf(
                    { assertEquals(emptySet(), rig.elements, "$kind: nothing of it is applied") },
                    { assertEquals(0L, rig.acked, "$kind: nor acked") },
                    { assertEquals(setOf(peer), rig.quilter.peersAhead.value, "$kind: its sender is ahead") },
                )
            }.toTypedArray(),
            *known.flatMap { (kind, rig) ->
                listOf(
                    { assertEquals(setOf("new"), rig.elements, "rig: this format reads the state in $kind") },
                    { assertEquals(emptySet(), rig.quilter.peersAhead.value, "and $kind names nobody") },
                )
            }.toTypedArray(),
        )
    }

    /** The deltas before it are still asked for. Those after it can never be applied in turn. */
    @Test
    fun anUnreadableDeltaStopsItsAuthorThereAndCostsNoRequests() = withPeer {
        receive(delta(1L, "one"))
        receive(delta(3L, "three", needs = KNOWN_NEEDS + 1))
        val askedForTheGap = resends
        receive(delta(2L, "two"))
        receive(delta(4L, "four"))
        receive(delta(5L, "five"))

        assertAll(
            { assertEquals(listOf(2L..2L), askedForTheGap, "what is missing before it is asked for, and it is not") },
            { assertEquals(setOf("one", "two"), elements) },
            { assertEquals(2L, acked) },
            { assertEquals(listOf(2L..2L), resends, "the later ones ask for nothing") },
            { assertEquals(0, requests) },
        )
    }

    /** A whole state that this build can read puts everything right, later deltas included. */
    @Test
    fun aReadableWholeStateEndsIt() = withPeer {
        receive(delta(1L, "one", needs = KNOWN_NEEDS + 1))
        val stopped = elements
        receive(whole("one", "two", upThrough = 2L))
        receive(delta(3L, "three"))

        assertAll(
            { assertEquals(emptySet(), stopped, "rig: it had stopped") },
            { assertEquals(setOf("one", "two", "three"), elements) },
            { assertEquals(3L, acked) },
            { assertEquals(setOf(peer), quilter.peersAhead.value, "the peer still runs a newer build") },
        )
    }

    /** The digest of the very state that could not be read asks for nothing. Another state may be readable. */
    @Test
    fun aWholeStateThatCouldNotBeReadIsNotAskedForAgain() = withPeer {
        val unreadable = whole("new", upThrough = 1L, needs = KNOWN_NEEDS + 1)
        receive(digest(root = 1L, seq = 0L)) // the first digest on a link holds no bound
        val before = requests
        receive(unreadable)
        repeat(5) { receive(digest(fnv1a64(unreadable.state), seq = 1L)) }
        val forTheSame = requests - before
        receive(delta(1L, "one", needs = KNOWN_NEEDS + 1))
        receive(digest(root = 2L, seq = 1L))
        val forAnother = requests - before - forTheSame

        assertAll(
            { assertEquals(0, forTheSame) },
            { assertEquals(1, forAnother, "rig: another root does ask, for the whole state and not by Resend") },
        )
    }

    /** What the app's own serializer refuses is dropped in the same way, but is no newer kuilt. */
    @Test
    fun aStateTheAppRefusesNamesNobodyAhead() = withPeer {
        receive(QuiltMessage.Delta(author, 1L, stateWithUnknownField(codec.encodeState(GSet.of("one")))))
        receive(delta(2L, "two"))

        assertAll(
            { assertEquals(emptySet(), elements) },
            { assertEquals(0L, acked) },
            { assertEquals(emptyList(), resends) },
            { assertEquals(emptySet(), quilter.peersAhead.value) },
        )
    }

    /** Local writes go on. */
    @Test
    fun aMemberLeftBehindStillWrites() = withPeer {
        receive(whole("new", upThrough = 1L, needs = KNOWN_NEEDS + 1))
        quilter.apply(Patch(GSet.of("mine")))
        settle()

        assertAll(
            { assertEquals(setOf("mine"), elements) },
            { assertEquals(listOf(1L), sent.filterIsInstance<QuiltMessage.Delta>().map { it.seq }) },
        )
    }

    /**
     * Why a state is read strictly. This [Rga] has purged an entry. Reading its record of that under a
     * name nobody knows, as a later build might write it, a codec that skips the field gets the entry
     * back from any replica that still holds it.
     */
    @Test
    fun aStateWithAFieldNobodyKnowsIsRefusedAndNotReadByHalves() {
        val lines = Rga.wireSerializer(serializer<String>())
        val (full, _) = Rga.empty<String>().insertAfter(author, RgaId.HEAD, "purged")
        val purged = checkNotNull(full.dropAllOwn(author)).first
        val known = "compactedBelow".encodeToByteArray().toHexString()
        val renamed = "compactedUnder".encodeToByteArray().toHexString()
        val hex = Cbor.encodeToByteArray(lines, purged).toHexString()
        val later = hex.replace(known, renamed).hexToByteArray()
        val skipped = Cbor { ignoreUnknownKeys = true }.decodeFromByteArray(lines, later)

        assertAll(
            { assertTrue(known in hex, "rig: the record is in the bytes") },
            { assertFailsWith<SerializationException> { QuiltCodec(lines).decodeState(later) } },
            { assertFailsWith<SerializationException> { QuiltCodec(lines).decodeState(stateWithUnknownField(hex.hexToByteArray())) } },
            { assertEquals(emptyList(), purged.piece(full).toList(), "read whole, the entry stays purged") },
            { assertEquals(listOf("purged"), skipped.piece(full).toList(), "rig: a codec that skips takes it back") },
        )
    }
}
