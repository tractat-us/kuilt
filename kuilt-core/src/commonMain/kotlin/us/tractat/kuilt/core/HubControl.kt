package us.tractat.kuilt.core

import us.tractat.kuilt.core.fabric.readInt
import us.tractat.kuilt.core.fabric.writeInt

/**
 * What a [NamedMux] client and a [MuxServerLoom] hub say about the link itself, rather than in any
 * one room: protocol 16 (#3954).
 *
 * A hub room can be hosted as a peer id the caller chose ([Rendezvous.selfId]), but every room on a
 * connection shares one link, and that link's handshake named the server's own id before any room
 * existed. So a client would credit every frame of the room to the server's id. A hub tells each
 * client that reads it the id a room presents as, in a [RoomId], before it admits the client to the
 * room, and the client's channel view presents the hub under it from then on. A room hosted as the
 * server's own id says so too, which puts back what an earlier room of its name told the link.
 *
 * A client older than 16 cannot read a [RoomId], and would go on crediting the room's frames to the
 * server's id. So a 16 client says first that it can ([ReadsRoomIds]), and a hub refuses to admit a
 * client that has not into a room hosted as a chosen id. A room hosted as the server's own id needs
 * no [RoomId], so an older client is admitted to it exactly as before.
 *
 * ## Wire format
 *
 * A control frame is a [NamedFrame] whose name is empty: `[0x00][type:1][body]`.
 *
 * ```
 * READS_ROOM_IDS  [0x00][0x01]                                    client → hub
 * ROOM_ID         [0x00][0x02][nameLen:1][name][idLen_be32][id]   hub → client
 * ```
 *
 * No room's frames can look like this: [NamedMux.channel] refuses an empty name, and from 16
 * [MuxServerLoom.host] does too. A client older than 16 drops one unread, since its mux has no
 * channel view whose name is empty. A server older than 16 routes a frame by name to a hosted room,
 * so a room it hosted under an empty session name would take every 16 client's [ReadsRoomIds] as a
 * frame of its own. No [NamedMux] can open such a room, so no client could reach it on purpose.
 *
 * Only a [MuxClientLoom]'s mux sends or reads these ([HubLinkFraming]). A plain [NamedMux], the mux
 * of a mesh, does neither, so no peer on a mesh can rename itself with a [RoomId].
 *
 * ## Adding to it
 *
 * A type this build does not know is skipped rather than refused, so a later version can add one.
 * [ReadsRoomIds]'s trailing bytes are reserved and ignored, so it can grow a body. [RoomId] cannot:
 * its decoder refuses a frame whose id does not end exactly at the frame's end, so a field
 * appended to it would make every 16 client drop the whole word. A later field it needs is sent
 * only to a client that said, in the trailing bytes of its [ReadsRoomIds], that it reads it.
 */
internal sealed interface HubControl {

    /** Client → hub, before its first room frame on a link: this client reads [RoomId]. */
    data object ReadsRoomIds : HubControl

    /**
     * Hub → client, before the hub admits the client to [room]: that room's hub presents as [id].
     *
     * Its widths are enforced here, on the type, so every decode path holds them: a [room] name
     * fits [NamedFrame]'s one-byte length and an [id] is not blank, as a [Rendezvous] requires.
     */
    data class RoomId(val room: String, val id: PeerId) : HubControl {
        init {
            require(room.encodeToByteArray().size in 1..NamedFrame.MAX_NAME_BYTES) {
                "a room name must encode to 1..${NamedFrame.MAX_NAME_BYTES} UTF-8 bytes"
            }
            require(id.value.isNotBlank()) { "a room's chosen id must not be blank" }
        }
    }

    companion object {
        private const val READS_ROOM_IDS: Byte = 0x01
        private const val ROOM_ID: Byte = 0x02

        /** `[0x00]`, the empty name, then the type. */
        private const val HEADER_BYTES = 2

        fun encode(control: HubControl): ByteArray = when (control) {
            ReadsRoomIds -> byteArrayOf(0x00, READS_ROOM_IDS)
            is RoomId -> {
                val name = control.room.encodeToByteArray()
                val id = control.id.value.encodeToByteArray()
                ByteArray(HEADER_BYTES + 1 + name.size + Int.SIZE_BYTES + id.size).also { buf ->
                    buf[0] = 0x00
                    buf[1] = ROOM_ID
                    buf[HEADER_BYTES] = name.size.toByte()
                    name.copyInto(buf, destinationOffset = HEADER_BYTES + 1)
                    buf.writeInt(id.size, offset = HEADER_BYTES + 1 + name.size)
                    id.copyInto(buf, destinationOffset = HEADER_BYTES + 1 + name.size + Int.SIZE_BYTES)
                }
            }
        }

        /** Whether [swatch] is a control frame: its name is empty. */
        fun isControl(swatch: Swatch): Boolean = swatch.payloadSize >= 1 && swatch.byteAt(0) == 0.toByte()

        /**
         * The control [swatch] carries, or `null` when it carries none this build reads: not a
         * control frame, a type this build does not know, or a malformed body.
         *
         * Never throws. Both ends decode on a link's single read loop, which a throw would end.
         */
        fun decode(swatch: Swatch): HubControl? {
            if (!isControl(swatch) || swatch.payloadSize < HEADER_BYTES) return null
            return when (swatch.byteAt(1)) {
                READS_ROOM_IDS -> ReadsRoomIds
                ROOM_ID -> decodeRoomId(swatch.toByteArray())
                else -> null
            }
        }

        private fun decodeRoomId(frame: ByteArray): RoomId? {
            if (frame.size < HEADER_BYTES + 1) return null
            val nameLen = frame[HEADER_BYTES].toInt() and 0xFF
            val idLenAt = HEADER_BYTES + 1 + nameLen
            if (nameLen == 0 || frame.size < idLenAt + Int.SIZE_BYTES) return null
            val idLen = frame.readInt(offset = idLenAt)
            val idAt = idLenAt + Int.SIZE_BYTES
            // Subtracted, not added: a declared length near Int.MAX_VALUE wraps an addition negative.
            if (idLen < 0 || frame.size - idAt != idLen) return null
            val room = frame.decodeToString(HEADER_BYTES + 1, idLenAt)
            val id = frame.decodeToString(idAt, frame.size)
            // The type's `init` is the width check, and it throws: a name of malformed UTF-8 decodes
            // to replacement characters that can re-encode past 255 bytes. Turned into `null` here.
            return try {
                RoomId(room, PeerId(id))
            } catch (_: IllegalArgumentException) {
                null
            }
        }
    }
}
