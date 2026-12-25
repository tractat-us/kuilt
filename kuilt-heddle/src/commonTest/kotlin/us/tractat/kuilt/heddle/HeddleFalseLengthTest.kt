package us.tractat.kuilt.heddle

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlinx.serialization.SerializationException
import us.tractat.kuilt.test.assertAll

/** An array that states 2^31 - 1 items and holds none. */
private val FALSE_LENGTH = byteArrayOf(0x9A.toByte(), 0x7F, -1, -1, -1)

/**
 * A control entry or a peer's demand with a false length is refused, not allocated for.
 *
 * The refusal is told apart by its message: the plain format also throws, once it has made room for the items.
 */
class HeddleFalseLengthTest {
    @Test
    fun everyPeerDecodeRefusesAFalseLength() = assertAll(
        {
            val refusal = assertFailsWith<SerializationException> { decodeDemand(FALSE_LENGTH) }
            assertContains(refusal.message.orEmpty(), "refused CBOR")
        },
        { assertContains(assertIs<ControlEntry.Unreadable>(ControlLogCodec.decode(FALSE_LENGTH)).toString(), "refused CBOR") },
    )
}
