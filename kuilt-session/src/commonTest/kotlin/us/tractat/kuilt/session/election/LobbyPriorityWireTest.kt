package us.tractat.kuilt.session.election

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.cbor.Cbor
import kotlinx.serialization.decodeFromByteArray
import kotlinx.serialization.encodeToByteArray
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The [LobbyMessage.Priority] frame on the wire: what a receiver makes of a negative value, and what
 * a build that predates the frame makes of it.
 */
@OptIn(ExperimentalSerializationApi::class)
class LobbyPriorityWireTest {
    private val cbor = Cbor { ignoreUnknownKeys = true }

    /**
     * A sender-side stand-in for the frame with no range check, so a negative value can reach the
     * receiver at all: the real constructor refuses one before any bytes exist.
     */
    @Serializable
    private sealed interface Unchecked {
        @Serializable
        @SerialName("priority")
        data class Priority(val priority: Int) : Unchecked
    }

    /** The four lobby frames a build before the priority knew, decoded the way that build decodes. */
    @Serializable
    private sealed interface BeforePriority {
        @Serializable @SerialName("freeze")
        data class Freeze(val hostId: String, val roster: Set<String>, val epoch: Long) : BeforePriority

        @Serializable @SerialName("freeze-ack")
        data class FreezeAck(val hostId: String, val epoch: Long) : BeforePriority

        @Serializable @SerialName("commit")
        data class Commit(val hostId: String, val epoch: Long) : BeforePriority

        @Serializable @SerialName("reopen")
        data class Reopen(val epoch: Long) : BeforePriority
    }

    private fun framed(body: ByteArray) = byteArrayOf(LobbyMessage.PREFIX_BYTE) + body

    private fun unchecked(priority: Int) = framed(cbor.encodeToByteArray<Unchecked>(Unchecked.Priority(priority)))

    @Test
    fun surrogateWritesTheSameBytesAsTheRealFrame() {
        assertAll(
            { assertContentEquals(LobbyMessage.encode(LobbyMessage.Priority(5)), unchecked(5)) },
            { assertContentEquals(LobbyMessage.encode(LobbyMessage.Priority(0)), unchecked(0)) },
        )
    }

    @Test
    fun negativePriorityIsRefusedAtConstructionAndOnDecode() {
        assertAll(
            { assertFailsWith<IllegalArgumentException> { LobbyMessage.Priority(-1) } },
            { assertNull(LobbyMessage.decode(unchecked(-1)), "a negative priority off the wire decodes to nothing") },
            { assertNull(LobbyMessage.decode(unchecked(Int.MIN_VALUE))) },
            { assertEquals(LobbyMessage.Priority(Int.MAX_VALUE), LobbyMessage.decode(unchecked(Int.MAX_VALUE))) },
        )
    }

    /**
     * A build without the frame drops it: its decoder fails on the unknown kind and returns nothing,
     * the way [LobbyMessage.decode] does, so an older lobby ignores the frame and keeps the id rule.
     */
    @Test
    fun aBuildBeforeThePriorityDropsTheFrame() {
        fun decodeAsBefore(bytes: ByteArray): BeforePriority? =
            runCatchingCancellable { cbor.decodeFromByteArray<BeforePriority>(bytes.copyOfRange(1, bytes.size)) }.getOrNull()

        val freeze = LobbyMessage.encode(LobbyMessage.Freeze("aaa", setOf("aaa", "bbb"), 1L))
        assertAll(
            { assertNotNull(decodeAsBefore(freeze), "the stand-in reads a frame that build knew") },
            { assertNull(decodeAsBefore(LobbyMessage.encode(LobbyMessage.Priority(3)))) },
            { assertTrue(LobbyMessage.isLobbyFrame(LobbyMessage.encode(LobbyMessage.Priority(3)))) },
        )
    }
}
