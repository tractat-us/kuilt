@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package us.tractat.kuilt.raft

import kotlinx.serialization.SerializationException
import kotlinx.serialization.decodeFromByteArray
import us.tractat.kuilt.raft.internal.RaftMessage
import us.tractat.kuilt.raft.internal.raftCbor
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

/**
 * An `AppendEntries` that states two billion entries is refused as a malformed frame, not allocated for.
 *
 * Asserted on the codec, because the engine drops a frame whatever its decode throws: [UndecodableFrameTest] would
 * pass on the `OutOfMemoryError` that ends a process started with `-XX:+ExitOnOutOfMemoryError`.
 */
class RaftFalseLengthTest {
    @Test
    fun appendEntriesClaimingTwoBillionEntriesIsRefused() {
        val frame = byteArrayOf(0x82.toByte(), 0x62) + "ae".encodeToByteArray() +
            byteArrayOf(0xA1.toByte(), 0x67) + "entries".encodeToByteArray() +
            byteArrayOf(0x9A.toByte(), 0x7F, -1, -1, -1)
        assertFailsWith<SerializationException> { raftCbor.decodeFromByteArray<RaftMessage>(frame) }
    }

    /** The table arrives inside a leader's snapshot. The plain format throws too, so the message tells them apart. */
    @Test
    fun aSessionTableWithAFalseLengthIsRefused() {
        val refusal = assertFailsWith<SerializationException> {
            ClientSessionTable.fromBytes(byteArrayOf(0x9A.toByte(), 0x7F, -1, -1, -1))
        }
        assertContains(refusal.message.orEmpty(), "refused CBOR")
    }
}
