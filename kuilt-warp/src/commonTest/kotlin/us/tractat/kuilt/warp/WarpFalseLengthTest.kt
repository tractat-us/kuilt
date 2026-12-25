package us.tractat.kuilt.warp

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith
import kotlinx.serialization.SerializationException
import us.tractat.kuilt.core.Swatch
import us.tractat.kuilt.test.assertAll

/** An array that states 2^31 - 1 items and holds none. */
private val FALSE_LENGTH = byteArrayOf(0x9A.toByte(), 0x7F, -1, -1, -1)

/**
 * A warp peer's frame with a false length is refused, not allocated for.
 *
 * The refusal is told apart by its message: the plain format also throws, once it has made room for the items.
 */
class WarpFalseLengthTest {
    @Test
    fun everyPeerDecodeRefusesAFalseLength() = assertAll(
        { assertRefused { CompileRequest.decode(FALSE_LENGTH) } },
        { assertRefused { decodeFetchMessage(Swatch(FALSE_LENGTH)) } },
        { assertRefused { decodeCapabilities(FALSE_LENGTH) } },
    )

    private fun assertRefused(decode: () -> Unit) =
        assertContains(assertFailsWith<SerializationException> { decode() }.message.orEmpty(), "refused CBOR")
}
