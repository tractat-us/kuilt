package us.tractat.kuilt.session.election

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.cbor.Cbor
import kotlinx.serialization.decodeFromByteArray
import kotlinx.serialization.encodeToByteArray
import us.tractat.kuilt.core.BoundedCbor
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.session.RoomFramePrefix

/**
 * Wire messages for the host-election freeze round (#1439). Sent over the raw lobby [seam], all but
 * `Commit` before any [us.tractat.kuilt.session.Room] adopts it. The host's room is already reading when
 * `Commit` goes out, and a room skips a lobby frame. So the framing is parallel to — and prefix-disjoint from —
 * [us.tractat.kuilt.session.admit.AdmitMessage].
 *
 * Freeze round: `Freeze` (host→all) → `FreezeAck` (each member→host) → `Commit` (host→all, adopt now)
 * or `Reopen` (host→all, abort). Before it, each peer announces its election priority in a
 * `Priority` frame. See `docs/host-election-design.md`.
 */
@Serializable
@OptIn(ExperimentalSerializationApi::class)
public sealed interface LobbyMessage {
    /** Host→all: "closing the lobby; [roster] are the members; ack if I'm your elected host." */
    @Serializable
    @SerialName("freeze")
    public data class Freeze(val hostId: String, val roster: Set<String>, val epoch: Long) : LobbyMessage

    /** Member→host: "agreed you're host, I'm ready." */
    @Serializable
    @SerialName("freeze-ack")
    public data class FreezeAck(val hostId: String, val epoch: Long) : LobbyMessage

    /** Host→all: "every member acked — adopt now." */
    @Serializable
    @SerialName("commit")
    public data class Commit(val hostId: String, val epoch: Long) : LobbyMessage

    /** Host→all: "freeze aborted — back to the lobby." */
    @Serializable
    @SerialName("reopen")
    public data class Reopen(val epoch: Long) : LobbyMessage

    /**
     * Peer→peer: "my election priority is [priority]." Each lobby sends it to every peer it sees, and
     * once more to a peer whose own first announcement it receives (`ProtocolVersion` 10). A build
     * before the frame cannot decode it and drops it, and is counted as priority 0 by those that can.
     *
     * Never negative, which the constructor enforces on every decode, so [decode] answers `null` for a
     * negative value off the wire. A peer that has not announced counts as 0, so an announcement can
     * only raise a peer, never lower it, and a receiving lobby never becomes the host because of one.
     */
    @Serializable
    @SerialName("priority")
    public data class Priority(val priority: Int) : LobbyMessage {
        init {
            require(priority >= 0) { "an election priority is never negative, got $priority" }
        }
    }

    public companion object {
        /** First byte of every lobby frame. Reserved by [RoomFramePrefix.Lobby] (#2007). */
        public val PREFIX_BYTE: Byte = RoomFramePrefix.Lobby.byte

        @OptIn(ExperimentalSerializationApi::class)
        internal val cbor = BoundedCbor(Cbor { ignoreUnknownKeys = true })

        /** Encode a [LobbyMessage] to bytes with the [PREFIX_BYTE] framing prefix. */
        @OptIn(ExperimentalSerializationApi::class)
        public fun encode(message: LobbyMessage): ByteArray {
            val encoded = cbor.encodeToByteArray(message)
            return ByteArray(encoded.size + 1).also { out ->
                out[0] = PREFIX_BYTE
                encoded.copyInto(out, destinationOffset = 1)
            }
        }

        /** Decode bytes as a [LobbyMessage]; null if the prefix mismatches or decoding fails. */
        @OptIn(ExperimentalSerializationApi::class)
        public fun decode(bytes: ByteArray): LobbyMessage? {
            if (bytes.isEmpty() || bytes[0] != PREFIX_BYTE) return null
            return runCatchingCancellable {
                cbor.decodeFromByteArray<LobbyMessage>(bytes.copyOfRange(1, bytes.size))
            }.getOrNull()
        }

        /** True if [bytes] looks like a lobby frame (starts with [PREFIX_BYTE]). */
        public fun isLobbyFrame(bytes: ByteArray): Boolean = bytes.isNotEmpty() && bytes[0] == PREFIX_BYTE
    }
}
