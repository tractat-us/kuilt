@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package us.tractat.kuilt.session.election

import kotlin.test.assertNotNull
import kotlinx.serialization.cbor.Cbor
import kotlinx.serialization.descriptors.elementNames
import us.tractat.kuilt.session.assertUnknownFieldsAreSkipped
import us.tractat.kuilt.session.fieldsLeftOut
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The committed bytes of every [LobbyMessage], with every field set (#2557), written and read by
 * [LobbyMessage.encode] and [LobbyMessage.decode].
 *
 * `LobbyMessageTest` round-trips each one through a single serializer, so it passes whatever the
 * bytes are.
 *
 * ## Changing a vector on purpose
 *
 * A red vector is a decision about versions, never a constant to regenerate. Ask what a peer on the
 * last release does with the new bytes, and what this build does with that release's. If they can
 * no longer read each other, the wire needs a new version or the change needs another shape. Only
 * then write the new vector, and keep the old bytes in the test beside it: as a form this build
 * still reads, or as one it refuses.
 */
class LobbyMessageGoldenVectorTest {

    /** Every message, none of which has an optional field. */
    private val messages: Map<String, LobbyMessage> = mapOf(
        FREEZE to LobbyMessage.Freeze(hostId = "peer-a", roster = setOf("peer-b", "peer-a"), epoch = 7L),
        FREEZE_ACK to LobbyMessage.FreezeAck(hostId = "peer-a", epoch = 300L),
        COMMIT to LobbyMessage.Commit(hostId = "peer-a", epoch = 7L),
        REOPEN to LobbyMessage.Reopen(epoch = 7L),
        PRIORITY to LobbyMessage.Priority(priority = 1_000),
    )

    @Test
    fun everyMessageEncodesToItsCommittedBytes() = assertAll(
        *messages.map { (hex, message) ->
            { assertEquals(hex, LobbyMessage.encode(message).toHexString(), "$message") }
        }.toTypedArray(),
    )

    @Test
    fun everyCommittedMessageDecodesToTheMessageThatWroteIt() = assertAll(
        *messages.map { (hex, message) ->
            { assertEquals(message, LobbyMessage.decode(hex.hexToByteArray()), "$message") }
        }.toTypedArray(),
    )

    /**
     * A `Freeze` writes its roster in the set's own order, so two equal ones can differ on the wire.
     * A receiver reads either as the same message.
     */
    @Test
    fun aFreezeReadsTheSameWhateverOrderItsRosterCameIn() = assertAll(
        { assertEquals(messages[FREEZE], LobbyMessage.decode(FREEZE_OTHER_ORDER.hexToByteArray())) },
        {
            val freeze = LobbyMessage.Freeze(hostId = "peer-a", roster = setOf("peer-a", "peer-b"), epoch = 7L)
            assertEquals(FREEZE_OTHER_ORDER, LobbyMessage.encode(freeze).toHexString())
        },
    )

    /** A new variant or field needs a vector, including a field whose default leaves the bytes alone. */
    @Test
    fun theVectorsWriteEveryFieldOfEveryMessage() = assertAll(
        {
            assertEquals(
                LobbyMessage.serializer().descriptor.getElementDescriptor(1).elementNames.toSet(),
                messages.keys.map { it.hexToByteArray().leadingTag() }.toSet(),
                "one vector for each variant",
            )
        },
        *messages.values.map { message ->
            { assertEquals(emptyList(), fieldsLeftOut(LobbyMessage.serializer(), message), "$message") }
        }.toTypedArray(),
    )

    /** What a later build may add to any message, as long as this one can do without it (#4572). */
    @Test
    fun aFieldNobodyKnowsIsSkippedInEveryMessage() = assertUnknownFieldsAreSkipped(
        LobbyMessage.serializer(),
        messages.keys.map { it.hexToByteArray().withoutPrefix() },
        strict = Cbor,
        reread = { LobbyMessage.encode(assertNotNull(LobbyMessage.decode(byteArrayOf(LobbyMessage.PREFIX_BYTE) + it))).withoutPrefix() },
    )

    private fun ByteArray.withoutPrefix() = copyOfRange(1, size)

    /** The lobby's prefix byte, `9f`, then the tag as a CBOR text string of under 24 bytes. */
    private fun ByteArray.leadingTag(): String = decodeToString(3, 3 + (this[2] - 0x60))

    private companion object {
        // wire vectors: the messages of a lobby
        const val FREEZE =
            "659f66667265657a65bf66686f7374496466706565722d6166726f737465729f66706565722d6266706565722d61ff65" +
                "65706f636807ffff"
        const val FREEZE_OTHER_ORDER =
            "659f66667265657a65bf66686f7374496466706565722d6166726f737465729f66706565722d6166706565722d62ff65" +
                "65706f636807ffff"
        const val FREEZE_ACK = "659f6a667265657a652d61636bbf66686f7374496466706565722d616565706f636819012cffff"
        const val COMMIT = "659f66636f6d6d6974bf66686f7374496466706565722d616565706f636807ffff"
        const val REOPEN = "659f6672656f70656ebf6565706f636807ffff"
        const val PRIORITY = "659f687072696f72697479bf687072696f726974791903e8ffff"
        // end of wire vectors
    }
}
