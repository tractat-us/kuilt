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
        { assertFailsWith<SerializationException> { RaftRelay.decode(claimingTwoBillion("bytes")) } },
        { assertFailsWith<SerializationException> { RoutingEnvelope.decode(claimingTwoBillion("payload")) } },
    )

    /** The plain format throws too, on reaching the end, so the refusal is told apart by its message. */
    @Test
    fun aRosterClaimingTwoBillionPlayersIsRefused() {
        val refusal = assertFailsWith<SerializationException> { decodeRoster(byteArrayOf(0x9A.toByte(), 0x7F, -1, -1, -1)) }
        assertContains(refusal.message.orEmpty(), "refused CBOR")
    }

    /** A map of one entry, [field], whose value is an array that states 2^31 - 1 items and holds none. */
    private fun claimingTwoBillion(field: String): ByteArray =
        byteArrayOf(0xA1.toByte(), (0x60 + field.length).toByte()) + field.encodeToByteArray() +
            byteArrayOf(0x9A.toByte(), 0x7F, -1, -1, -1)
}
