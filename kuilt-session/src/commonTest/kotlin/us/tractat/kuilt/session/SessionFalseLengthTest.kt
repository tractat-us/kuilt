package us.tractat.kuilt.session

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith
import kotlinx.serialization.SerializationException
import kotlinx.serialization.decodeFromByteArray
import us.tractat.kuilt.session.election.LobbyMessage
import us.tractat.kuilt.test.assertAll

/** An array that states 2^31 - 1 items and holds none. */
private val FALSE_LENGTH = byteArrayOf(0x9A.toByte(), 0x7F, -1, -1, -1)

/**
 * A lobby or relay frame with a false length is refused, not allocated for. `decode` answers null for any failure, so the codec is asked.
 *
 * The refusal is told apart by its message: the plain format also throws, once it has made room for the items.
 */
class SessionFalseLengthTest {
    @Test
    fun theLobbyAndRelayCodecsRefuseAFalseLength() = assertAll(
        { assertRefused { LobbyMessage.cbor.decodeFromByteArray<LobbyMessage>(FALSE_LENGTH) } },
        { assertRefused { RelayEnvelope.cbor.decodeFromByteArray<RelayEnvelope>(FALSE_LENGTH) } },
    )

    private fun assertRefused(decode: () -> Unit) =
        assertContains(assertFailsWith<SerializationException> { decode() }.message.orEmpty(), "refused CBOR")
}
