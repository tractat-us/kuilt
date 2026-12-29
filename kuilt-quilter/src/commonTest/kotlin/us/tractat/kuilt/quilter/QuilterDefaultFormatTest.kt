@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.quilter

import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ByteArraySerializer
import kotlinx.serialization.cbor.Cbor
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.crdt.HyperLogLog
import us.tractat.kuilt.crdt.LWWRegister
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.test.FakeSeam
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * How a [Quilter] writes a [ByteArray] in its state when the app gives it no format: as a byte string, and before protocol 31 as a
 * list of numbers, at up to twice the size. A `HyperLogLog` holds one, and so may an app's own value.
 */
class QuilterDefaultFormatTest {

    private val self = PeerId("self")
    private val peer = PeerId("peer")
    private val sketches = HyperLogLog.serializer()
    private val empty = HyperLogLog.empty(precision = 4)

    private val today = QuiltCodec(sketches)

    /** The one that every build before protocol 31 had by default. */
    private val before = QuiltCodec(sketches, Cbor)

    @Test
    fun aSketchGoesOutAsAByteStringFromEitherWayToMakeAQuilter() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        assertAll(
            *listOf(::byConstructor, ::byFactory).map { make ->
                val seam = FakeSeam(self, setOf(self, peer))
                val quilter = make(this, seam)
                quilter.mutate { it.add("ada") }
                runCurrent()
                val sent = seam.broadcasts.map(today::decode).filterIsInstance<QuiltMessage.Delta>().map { it.delta.toHexString() }
                val check = { assertEquals(listOf(ADA), sent, make.name) }
                check
            }.toTypedArray(),
        )
        assertEquals(ADA_BEFORE, before.encodeState(empty.add("ada").delta).toHexString(), "rig: what an older build sends")
    }

    /** The room keeps such builds apart. Where there is no room, a state is refused and never read wrongly. */
    @Test
    fun aBuildFromBeforeAndThisOneRefuseEachOthersByteArrays() {
        val blobs = LWWRegister.serializer(ByteArraySerializer())
        val noBytes = LWWRegister.empty<ByteArray>().set(ReplicaId("a"), 1L, ByteArray(0))
        assertAll(
            { assertRefused { today.decodeState(ADA_BEFORE.hexToByteArray()) } },
            { assertRefused { before.decodeState(ADA.hexToByteArray()) } },
            { assertRefused { QuiltCodec(blobs).decodeState(QuiltCodec(blobs, Cbor).encodeState(noBytes)) } },
            { assertRefused { QuiltCodec(blobs, Cbor).decodeState(QuiltCodec(blobs).encodeState(noBytes)) } },
        )
    }

    @Test
    fun aDeltaFromBeforeIsNeitherAppliedNorAcked() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val old = before.encode(before.delta(ReplicaId(peer.value), seq = 1L, delta = empty.add("ada").delta))
        val new = today.encode(today.delta(ReplicaId(peer.value), seq = 1L, delta = empty.add("ada").delta))
        val (afterOld, acksOfOld) = after(old)
        val (afterNew, acksOfNew) = after(new)
        assertAll(
            { assertEquals(empty, afterOld) },
            { assertEquals(0, acksOfOld) },
            { assertEquals(empty.piece(empty.add("ada").delta), afterNew, "rig: today's is applied") },
            { assertEquals(1, acksOfNew, "rig: and acked") },
        )
    }

    /** The state of a new [Quilter] that heard [frame], and how many acks it sent. */
    private suspend fun TestScope.after(frame: ByteArray): Pair<HyperLogLog, Int> {
        val seam = FakeSeam(self, setOf(self, peer))
        val quilter = byConstructor(this, seam)
        runCurrent()
        seam.deliver(peer, frame)
        runCurrent()
        val sent = (seam.broadcasts + seam.directed.map { it.second }).map(today::decode)
        return quilter.state.value to sent.count { it is QuiltMessage.Ack }
    }

    private fun byConstructor(scope: TestScope, seam: FakeSeam): Quilter<HyperLogLog> = Quilter(
        replica = ReplicaId(self.value), seam = seam, initial = empty, stateSerializer = sketches, scope = scope.backgroundScope,
        config = QuilterConfig(expectVirtualTime = true), clock = virtualClock(scope), random = Random(1),
    )

    private fun byFactory(scope: TestScope, seam: FakeSeam): Quilter<HyperLogLog> = Quilter(
        seam = seam, initial = empty, valueSerializer = sketches, scope = scope.backgroundScope,
        config = QuilterConfig(expectVirtualTime = true), clock = virtualClock(scope), random = Random(1),
    )

    private fun assertRefused(read: () -> Any) {
        assertFailsWith<SerializationException> { read() }
    }

    private companion object {
        // wire vectors: a byte array in the state of a Quilter
        const val ADA = "bf69707265636973696f6e04697265676973746572734c0000000000400000000000006b737061727365496e64657806ff"

        // not wire vectors: from before the floor
        const val ADA_BEFORE =
            "bf69707265636973696f6e04697265676973746572739f00000000001840000000000000ff6b737061727365496e64657806ff"
    }
}
