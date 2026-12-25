package us.tractat.kuilt.otel.tap

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer

/** An array that states 2^31 - 1 items and holds none. */
private val FALSE_LENGTH = byteArrayOf(0x9A.toByte(), 0x7F, -1, -1, -1)

/**
 * A tap frame with a false length is refused, not allocated for.
 *
 * The refusal is told apart by its message: the plain format also throws, once it has made room for the items.
 */
class TapFalseLengthTest {
    @Test
    fun theTapCodecRefusesAFalseLength() =
        assertRefused { TapCbor.decodeFromByteArray(ListSerializer(String.serializer()), FALSE_LENGTH) }

    private fun assertRefused(decode: () -> Unit) =
        assertContains(assertFailsWith<SerializationException> { decode() }.message.orEmpty(), "refused CBOR")
}
