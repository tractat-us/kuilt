@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package us.tractat.kuilt.quilter

import kotlinx.serialization.SerializationException
import us.tractat.kuilt.crdt.GCounter
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.crdt.VersionVector
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

/**
 * The committed bytes of every message two [Quilter]s, or two [BoundedCounterTransferCoordinator]s,
 * send each other (#2557), with the state in the `Cbor` a [Quilter] uses unless told otherwise.
 *
 * `QuiltMessageTest` round-trips each one through a single serializer, so it passes whatever the
 * bytes are. The encodings of the states inside are pinned in `:kuilt-crdt`'s
 * `CanonicalGoldenVectorTest`.
 *
 * What an older build does with a message that grew is in [OlderMemberTest].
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

    private val codec = QuiltCodec(GCounter.serializer())
    private val a = ReplicaId("peer-a")
    private val b = ReplicaId("peer-b")
    private val state = GCounter.of(a to 3L, b to 1_000L)
    private val vector = VersionVector.of(mapOf(a to 4L, b to 200L))

    private val messages: Map<String, QuiltMessage> = mapOf(
        DELTA to QuiltMessage.Delta(sender = a, seq = 7L, delta = codec.encodeState(state), needs = 2),
        ACK to QuiltMessage.Ack(acker = a, sender = b, seq = 300L),
        FULL_STATE to QuiltMessage.FullState(sender = a, state = codec.encodeState(state), upThrough = 7L, needs = 2, collectedThrough = 4L),
        STATE_REPLY to QuiltMessage.StateReply(sender = a, state = codec.encodeState(state), upThrough = 7L, needs = 2, collectedThrough = 4L),
        VECTOR_DIGEST to QuiltMessage.VectorDigest(sender = a, root = 0x0123456789ABCDEFL, seen = vector),
        FULL_STATE_REQUEST to QuiltMessage.FullStateRequest(requester = a, sender = b),
        RESEND to QuiltMessage.Resend(requester = a, sender = b, fromSeq = 3L, toSeq = 5L, deltasOnly = true),
        DELIVERED to QuiltMessage.Delivered(sender = a, vector = vector),
    )

    private fun encoded(message: QuiltMessage): String =
        codec.encode(message).toHexString()

    private fun decoded(hex: String): QuiltMessage =
        codec.decode(hex.hexToByteArray())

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

    /** What this build sends: every state it writes needs nothing, and a field at 0 is left out. */
    @Test
    fun aStateThatNeedsNothingLeavesNeedsOut() {
        val written = mapOf(
            PLAIN_DELTA to codec.delta(sender = a, seq = 7L, delta = state),
            PLAIN_FULL_STATE to codec.fullState(sender = a, state = state, upThrough = 7L),
            PLAIN_STATE_REPLY to codec.stateReply(sender = a, state = state, upThrough = 7L),
        )
        assertAll(
            *written.flatMap { (hex, message) ->
                listOf(
                    { assertEquals(hex, encoded(message), "${message::class.simpleName}") },
                    { assertEquals(hex, encoded(decoded(hex)), "${message::class.simpleName} read back") },
                    { assertEquals(state, codec.stateIn(decoded(hex)), "${message::class.simpleName}'s state") },
                )
            }.toTypedArray(),
        )
    }

    @Test
    fun aResendThatTakesAWholeStateInPlaceOfTheDeltasLeavesDeltasOnlyOut() {
        val plain = QuiltMessage.Resend(requester = a, sender = b, fromSeq = 3L, toSeq = 5L)
        val read = assertIs<QuiltMessage.Resend>(decoded(PLAIN_RESEND))
        assertAll(
            { assertEquals(PLAIN_RESEND, encoded(plain)) },
            { assertEquals(false, read.deltasOnly) },
        )
    }

    /** A peer that has minted nothing leaves `upThrough` out too, and one that has all its deltas `collectedThrough`. */
    @Test
    fun aFullStateWithoutItsHighWaterReadsAsZero() {
        val read = assertIs<QuiltMessage.FullState>(decoded(SHORT_FULL_STATE))
        assertAll(
            { assertEquals(0L, read.upThrough) },
            { assertEquals(0, read.needs) },
            { assertEquals(0L, read.collectedThrough) },
            { assertEquals(state, codec.stateIn(read)) },
            { assertEquals(SHORT_FULL_STATE, encoded(codec.fullState(sender = a, state = state))) },
        )
    }

    /**
     * What builds before protocol 28 sent, before a state was a byte string. Refused whole, and not
     * read by halves. The room refuses those builds too, so none of this should arrive.
     */
    @Test
    fun theFormsFromBeforeStatesWereBytesAreRefused() = assertAll(
        *listOf(OLD_DELTA, OLD_FULL_STATE, OLD_STATE_REPLY, OLD_ROOT_DIGEST).map { hex ->
            { assertFailsWith<SerializationException>(hex) { decoded(hex) }; Unit }
        }.toTypedArray(),
    )

    /** A new variant or field needs a vector, including a field whose default leaves the bytes alone. */
    @Test
    fun theVectorsWriteEveryFieldOfEveryMessage() = assertAll(
        {
            assertEquals(
                namesOfKinds(QuiltMessage.serializer()),
                messages.keys.map { it.hexToByteArray().leadingTag() }.toSet(),
                "one vector for each variant",
            )
        },
        *messages.values.map { message ->
            { assertEquals(emptyList(), fieldsLeftOut(QuiltMessage.serializer(), message), "${message::class.simpleName}") }
        }.toTypedArray(),
    )

    @Test
    fun aTransferRequestIsItsCommittedBytesBothWays() {
        val coord = BoundedCounterCoordMessage.serializer()
        val request = BoundedCounterCoordMessage.TransferRequest(requester = a, amount = 25L)
        val read = ENVELOPE.decodeFromByteArray(coord, TRANSFER_REQUEST.hexToByteArray())
        assertAll(
            { assertEquals(TRANSFER_REQUEST, ENVELOPE.encodeToByteArray(coord, request).toHexString()) },
            { assertEquals(TRANSFER_REQUEST, ENVELOPE.encodeToByteArray(coord, read).toHexString()) },
            { assertEquals(emptyList(), fieldsLeftOut(coord, request)) },
            { assertEquals(setOf("transferRequest"), namesOfKinds(coord)) },
        )
    }

    internal companion object {
        /** One committed frame of every kind, each field of it written, by the name of its kind. */
        fun everyFrame(): Map<String, ByteArray> =
            listOf(DELTA, ACK, FULL_STATE, STATE_REPLY, VECTOR_DIGEST, FULL_STATE_REQUEST, RESEND, DELIVERED)
                .map { it.hexToByteArray() }.associateBy { it.leadingTag() }

        /** `9f`, then the tag as a CBOR text string of under 24 bytes. */
        private fun ByteArray.leadingTag(): String = decodeToString(2, 2 + (this[1] - 0x60))

        // wire vectors: the messages of a Quilter
        private const val DELTA =
            "9f6564656c7461bf6673656e64657266706565722d6163736571076564656c7461581dbf66636f756e7473bf66706565" +
                "722d610366706565722d621903e8ffff656e6565647302ffff"
        private const val FULL_STATE =
            "9f6966756c6c5374617465bf6673656e64657266706565722d61657374617465581dbf66636f756e7473bf6670656572" +
                "2d610366706565722d621903e8ffff6975705468726f75676807656e656564730270636f6c6c65637465645468726f7567" +
                "6804ffff"
        private const val STATE_REPLY =
            "9f6a73746174655265706c79bf6673656e64657266706565722d61657374617465581dbf66636f756e7473bf66706565" +
                "722d610366706565722d621903e8ffff6975705468726f75676807656e656564730270636f6c6c65637465645468726f" +
                "75676804ffff"
        private const val PLAIN_DELTA =
            "9f6564656c7461bf6673656e64657266706565722d6163736571076564656c7461581dbf66636f756e7473bf66706565" +
                "722d610366706565722d621903e8ffffffff"
        private const val PLAIN_FULL_STATE =
            "9f6966756c6c5374617465bf6673656e64657266706565722d61657374617465581dbf66636f756e7473bf6670656572" +
                "2d610366706565722d621903e8ffff6975705468726f75676807ffff"
        private const val PLAIN_STATE_REPLY =
            "9f6a73746174655265706c79bf6673656e64657266706565722d61657374617465581dbf66636f756e7473bf66706565" +
                "722d610366706565722d621903e8ffff6975705468726f75676807ffff"
        private const val SHORT_FULL_STATE =
            "9f6966756c6c5374617465bf6673656e64657266706565722d61657374617465581dbf66636f756e7473bf6670656572" +
                "2d610366706565722d621903e8ffffffff"
        private const val OLD_DELTA =
            "9f6564656c7461bf6673656e64657266706565722d6163736571076564656c7461bf66636f756e7473bf66706565722d" +
                "610366706565722d621903e8ffffffff"
        private const val ACK =
            "9f6361636bbf6561636b657266706565722d616673656e64657266706565722d626373657119012cffff"
        private const val OLD_FULL_STATE =
            "9f6966756c6c5374617465bf6673656e64657266706565722d61657374617465bf66636f756e7473bf66706565722d61" +
                "0366706565722d621903e8ffff6975705468726f75676807ffff"
        private const val OLD_STATE_REPLY =
            "9f6a73746174655265706c79bf6673656e64657266706565722d61657374617465bf66636f756e7473bf66706565722d" +
                "610366706565722d621903e8ffff6975705468726f75676807ffff"
        private const val OLD_ROOT_DIGEST =
            "9f6a726f6f74446967657374bf6673656e64657266706565722d6164726f6f743b0123456789abcdee6975705468726f" +
                "75676809ffff"
        private const val VECTOR_DIGEST =
            "9f6c766563746f72446967657374bf6673656e64657266706565722d6164726f6f741b0123456789abcdef647365656e" +
                "bf67656e7472696573bf66706565722d610466706565722d6218c8ffffffff"
        private const val FULL_STATE_REQUEST =
            "9f7066756c6c537461746552657175657374bf6972657175657374657266706565722d616673656e6465726670656572" +
                "2d62ffff"
        private const val RESEND =
            "9f66726573656e64bf6972657175657374657266706565722d616673656e64657266706565722d626766726f6d536571" +
                "0365746f536571056a64656c7461734f6e6c79f5ffff"
        private const val PLAIN_RESEND =
            "9f66726573656e64bf6972657175657374657266706565722d616673656e64657266706565722d626766726f6d536571" +
                "0365746f53657105ffff"
        private const val DELIVERED =
            "9f6964656c697665726564bf6673656e64657266706565722d6166766563746f72bf67656e7472696573bf6670656572" +
                "2d610466706565722d6218c8ffffffff"
        private const val TRANSFER_REQUEST =
            "9f6f7472616e7366657252657175657374bf6972657175657374657266706565722d6166616d6f756e741819ffff"
        // end of wire vectors
    }
}
