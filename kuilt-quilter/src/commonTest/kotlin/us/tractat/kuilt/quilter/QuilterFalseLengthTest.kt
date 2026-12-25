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
        Quilter(ReplicaId("self"), seam, GCounter.ZERO, QuiltMessage.serializer(state), scope, config, clock, random = Random(1))
    }

    @Test
    fun norDoesItInACborTheCallerGave() = refusesAFalseLength { state, seam, scope, clock ->
        Quilter(
            ReplicaId("self"), seam, GCounter.ZERO, QuiltMessage.serializer(state), scope, config, clock,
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
    }

    /** `["delta", {"delta": <value>}]`. */
    private fun delta(value: ByteArray): ByteArray {
        val name = byteArrayOf(0x65) + "delta".encodeToByteArray()
        return byteArrayOf(0x82.toByte()) + name + byteArrayOf(0xA1.toByte()) + name + value
    }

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
