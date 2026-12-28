@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package us.tractat.kuilt.quilter

import kotlinx.serialization.cbor.Cbor
import kotlinx.serialization.descriptors.elementNames
import us.tractat.kuilt.crdt.GCounter
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.crdt.VersionVector
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * The committed bytes of every message two [Quilter]s, or two [BoundedCounterTransferCoordinator]s,
 * send each other (#2557), in the `Cbor` a [Quilter] uses unless told otherwise.
 *
 * `QuiltMessageTest` round-trips each one through a single serializer, so it passes whatever the
 * bytes are. The encodings of the states inside are pinned in `:kuilt-crdt`'s
 * `CanonicalGoldenVectorTest`.
 *
 * That `Cbor` refuses a key it does not know. So a new field is unreadable to every older peer as
 * soon as a sender writes it, which is why [QuiltMessage] has grown by variants rather than fields.
 *
 * ## Changing a vector on purpose
 *
 * A red vector is a decision about versions, never a constant to regenerate. Ask what a peer on the
 * last release does with the new bytes, and what this build does with that release's. If they can
 * no longer read each other, the wire needs a new version or the change needs another shape. Only
 * then write the new vector, and keep the old bytes in the test beside it: as a form this build
 * still reads, or as one it refuses.
 */
class QuiltMessageGoldenVectorTest {

    private val serializer = QuiltMessage.serializer(GCounter.serializer())
    private val a = ReplicaId("peer-a")
    private val b = ReplicaId("peer-b")
    private val state = GCounter.of(a to 3L, b to 1_000L)
    private val vector = VersionVector.of(mapOf(a to 4L, b to 200L))

    private val messages: Map<String, QuiltMessage<GCounter>> = mapOf(
        DELTA to QuiltMessage.Delta(sender = a, seq = 7L, delta = state),
        ACK to QuiltMessage.Ack(acker = a, sender = b, seq = 300L),
        FULL_STATE to QuiltMessage.FullState(sender = a, state = state, upThrough = 7L),
        STATE_REPLY to QuiltMessage.StateReply(sender = a, state = state, upThrough = 7L),
        ROOT_DIGEST to QuiltMessage.RootDigest(sender = a, root = -0x0123456789ABCDEFL, upThrough = 9L),
        VECTOR_DIGEST to QuiltMessage.VectorDigest(sender = a, root = 0x0123456789ABCDEFL, seen = vector),
        FULL_STATE_REQUEST to QuiltMessage.FullStateRequest(requester = a, sender = b),
        RESEND to QuiltMessage.Resend(requester = a, sender = b, fromSeq = 3L, toSeq = 5L),
        DELIVERED to QuiltMessage.Delivered(sender = a, vector = vector),
    )

    private fun encoded(message: QuiltMessage<GCounter>): String =
        Cbor.encodeToByteArray(serializer, message).toHexString()

    private fun decoded(hex: String): QuiltMessage<GCounter> =
        Cbor.decodeFromByteArray(serializer, hex.hexToByteArray())

    @Test
    fun everyMessageEncodesToItsCommittedBytes() = assertAll(
        *messages.map { (hex, message) -> { assertEquals(hex, encoded(message), "${message::class.simpleName}") } }.toTypedArray(),
    )

    /** The messages have no value equality, so what was read is compared by the bytes it writes. */
    @Test
    fun everyCommittedMessageDecodesToTheMessageThatWroteIt() = assertAll(
        *messages.map { (hex, message) ->
            {
                val read = decoded(hex)
                assertEquals(message::class, read::class)
                assertEquals(hex, encoded(read), "${message::class.simpleName}")
            }
        }.toTypedArray(),
    )

    /** `upThrough` is the one optional field. A peer that has minted nothing leaves it out. */
    @Test
    fun aFullStateWithoutItsHighWaterReadsAsZero() {
        val read = assertIs<QuiltMessage.FullState<GCounter>>(decoded(SHORT_FULL_STATE))
        assertAll(
            { assertEquals(0L, read.upThrough) },
            { assertEquals(state, read.state) },
            { assertEquals(SHORT_FULL_STATE, encoded(QuiltMessage.FullState(sender = a, state = state))) },
        )
    }

    /** A new variant or field needs a vector, including a field whose default leaves the bytes alone. */
    @Test
    fun theVectorsWriteEveryFieldOfEveryMessage() = assertAll(
        {
            assertEquals(
                serializer.descriptor.getElementDescriptor(1).elementNames.toSet(),
                messages.keys.map { it.hexToByteArray().leadingTag() }.toSet(),
                "one vector for each variant",
            )
        },
        *messages.values.map { message ->
            { assertEquals(emptyList(), fieldsLeftOut(serializer, message), "${message::class.simpleName}") }
        }.toTypedArray(),
    )

    @Test
    fun aTransferRequestIsItsCommittedBytesBothWays() {
        val coord = BoundedCounterCoordMessage.serializer()
        val request = BoundedCounterCoordMessage.TransferRequest(requester = a, amount = 25L)
        val read = Cbor.decodeFromByteArray(coord, TRANSFER_REQUEST.hexToByteArray())
        assertAll(
            { assertEquals(TRANSFER_REQUEST, Cbor.encodeToByteArray(coord, request).toHexString()) },
            { assertEquals(TRANSFER_REQUEST, Cbor.encodeToByteArray(coord, read).toHexString()) },
            { assertEquals(emptyList(), fieldsLeftOut(coord, request)) },
            { assertEquals(listOf("transferRequest"), coord.descriptor.getElementDescriptor(1).elementNames.toList()) },
        )
    }

    /** `9f`, then the tag as a CBOR text string of under 24 bytes. */
    private fun ByteArray.leadingTag(): String = decodeToString(2, 2 + (this[1] - 0x60))

    private companion object {
        const val DELTA =
            "9f6564656c7461bf6673656e64657266706565722d6163736571076564656c7461bf66636f756e7473bf66706565722d" +
                "610366706565722d621903e8ffffffff"
        const val ACK =
            "9f6361636bbf6561636b657266706565722d616673656e64657266706565722d626373657119012cffff"
        const val FULL_STATE =
            "9f6966756c6c5374617465bf6673656e64657266706565722d61657374617465bf66636f756e7473bf66706565722d61" +
                "0366706565722d621903e8ffff6975705468726f75676807ffff"
        const val STATE_REPLY =
            "9f6a73746174655265706c79bf6673656e64657266706565722d61657374617465bf66636f756e7473bf66706565722d" +
                "610366706565722d621903e8ffff6975705468726f75676807ffff"
        const val ROOT_DIGEST =
            "9f6a726f6f74446967657374bf6673656e64657266706565722d6164726f6f743b0123456789abcdee6975705468726f" +
                "75676809ffff"
        const val VECTOR_DIGEST =
            "9f6c766563746f72446967657374bf6673656e64657266706565722d6164726f6f741b0123456789abcdef647365656e" +
                "bf67656e7472696573bf66706565722d610466706565722d6218c8ffffffff"
        const val FULL_STATE_REQUEST =
            "9f7066756c6c537461746552657175657374bf6972657175657374657266706565722d616673656e6465726670656572" +
                "2d62ffff"
        const val RESEND =
            "9f66726573656e64bf6972657175657374657266706565722d616673656e64657266706565722d626766726f6d536571" +
                "0365746f53657105ffff"
        const val DELIVERED =
            "9f6964656c697665726564bf6673656e64657266706565722d6166766563746f72bf67656e7472696573bf6670656572" +
                "2d610466706565722d6218c8ffffffff"
        const val SHORT_FULL_STATE =
            "9f6966756c6c5374617465bf6673656e64657266706565722d61657374617465bf66636f756e7473bf66706565722d61" +
                "0366706565722d621903e8ffffffff"
        const val TRANSFER_REQUEST =
            "9f6f7472616e7366657252657175657374bf6972657175657374657266706565722d6166616d6f756e741819ffff"
    }
}
