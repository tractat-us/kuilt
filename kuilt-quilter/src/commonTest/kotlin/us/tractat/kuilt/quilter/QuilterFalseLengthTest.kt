@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class, kotlinx.serialization.ExperimentalSerializationApi::class)

package us.tractat.kuilt.quilter

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.KSerializer
import kotlinx.serialization.cbor.Cbor
import kotlinx.serialization.encoding.Decoder
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.crdt.GCounter
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.test.FakeSeam
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A [Quilter] refuses a peer's false length before it decodes the state.
 *
 * The replicator drops a frame whatever its decode throws, so survival proves nothing: what is counted is whether the
 * state's serializer was reached, since that is where a list would be sized.
 */
class QuilterFalseLengthTest {
    @Test
    fun aDeltaClaimingTwoBillionItemsNeverReachesTheStateSerializer() = refusesAFalseLength { state, seam, scope, clock ->
        Quilter(ReplicaId("self"), seam, GCounter.ZERO, state, scope, config, clock, random = Random(1))
    }

    @Test
    fun norDoesItInACborTheCallerGave() = refusesAFalseLength { state, seam, scope, clock ->
        Quilter(
            ReplicaId("self"), seam, GCounter.ZERO, state, scope, config, clock,
            binaryFormat = Cbor { ignoreUnknownKeys = true },
            random = Random(1),
        )
    }

    private val config = QuilterConfig(expectVirtualTime = true)

    private fun refusesAFalseLength(
        quilter: (CountingSerializer, FakeSeam, CoroutineScope, MonotonicMillis) -> Quilter<GCounter>,
    ) = runTest(UnconfinedTestDispatcher()) {
        val other = PeerId("other")
        val seam = FakeSeam(PeerId("self"), setOf(PeerId("self"), other))
        val state = CountingSerializer()
        quilter(state, seam, backgroundScope, MonotonicMillis { testScheduler.currentTime })

        seam.deliver(other, delta(byteArrayOf(0xA0.toByte())))
        assertEquals(1, state.decodes, "rig: a delta whose state is an empty map reaches the serializer")

        seam.deliver(other, delta(byteArrayOf(0x9A.toByte(), 0x7F, -1, -1, -1)))
        assertEquals(1, state.decodes, "a false length reached the state's serializer")

        // The same lie one layer out: the byte string that holds the state claims two billion bytes.
        val honest = delta(byteArrayOf(0xA0.toByte()))
        val at = honest.toHexString().indexOf("41a0") / 2
        seam.deliver(other, honest.copyOf(at) + byteArrayOf(0x5A, 0x7F, -1, -1, -1) + honest.copyOfRange(at + 1, honest.size))
        assertEquals(1, state.decodes, "a false byte-string length reached the state's serializer")
    }

    /** A delta whose state is [state]. */
    private fun delta(state: ByteArray): ByteArray =
        QuiltCodec(GCounter.serializer()).encode(QuiltMessage.Delta(ReplicaId("other"), seq = 1L, delta = state))

    private class CountingSerializer(
        private val delegate: KSerializer<GCounter> = GCounter.serializer(),
    ) : KSerializer<GCounter> by delegate {
        var decodes = 0
            private set

        override fun deserialize(decoder: Decoder): GCounter {
            decodes++
            return delegate.deserialize(decoder)
        }
    }
}
