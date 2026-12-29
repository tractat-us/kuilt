package us.tractat.kuilt.cluster

import kotlinx.serialization.SerializationException
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

/** A relayed payload that states two billion bytes is refused as a malformed frame, not allocated for. */
class ClusterFalseLengthTest {
    @Test
    fun aPayloadClaimingTwoBillionBytesIsRefused() = assertAll(
        { assertBounded { RaftRelay.decode(claimingTwoBillion("bytes")) } },
        { assertBounded { RoutingEnvelope.decode(claimingTwoBillion("payload")) } },
    )

    @Test
    fun aRosterClaimingTwoBillionPlayersIsRefused() {
        assertBounded { decodeRoster(byteArrayOf(0x9A.toByte(), 0x7F, -1, -1, -1)) }
    }

    /** The plain format can throw too, so the refusal is told apart by its message. */
    private fun assertBounded(read: () -> Any) {
        val refusal = assertFailsWith<SerializationException> { read() }
        assertContains(refusal.message.orEmpty(), "refused CBOR")
    }

    /** A map of one entry, [field], whose value is a byte string that states 2^31 - 1 bytes and holds none. */
    private fun claimingTwoBillion(field: String): ByteArray =
        byteArrayOf(0xA1.toByte(), (0x60 + field.length).toByte()) + field.encodeToByteArray() +
            byteArrayOf(0x5A, 0x7F, -1, -1, -1)
}
