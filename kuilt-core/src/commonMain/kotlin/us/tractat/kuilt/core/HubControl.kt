package us.tractat.kuilt.core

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
 * server's id. So a 16 client says first what it reads, in a [Hello] carrying
 * [HubCapability.ROOM_IDS], and a hub refuses to admit a client that has not into a room hosted as a
 * chosen id. A room hosted as the server's own id needs no [RoomId], so an older client is admitted
 * to it exactly as before.
 *
 * ## Wire format
 *
 * A control frame is a [NamedFrame] whose name is empty: `[0x00][type:1][body]`.
 *
 * ```
 * HELLO    [0x00][0x01][capability bitset]                  client → hub, then hub → client
 * ROOM_ID  [0x00][0x02][nameLen:1][name][idLen_be32][id]    hub → client
 * ```
 *
 * A [Hello]'s bitset counts from the low bit: bit `n` is bit `n % 8` of body byte `n / 8`. At 16 both
 * ends send `00 01 01`, [HubCapability.ROOM_IDS] being bit 0. An empty body (`00 01`) claims nothing.
 *
 * ## The handshake
 *
 * - The client sends its [Hello] once per link, before its first channel frame, and never waits for
 *   an answer: a hub that never answers costs it nothing.
 * - The hub takes a [Hello] only as the link's first frame, and answers it with its own [Hello],
 *   exactly once, before it reads the link's next frame. So the answer is ahead of every [RoomId] and
 *   every room frame on the link. It never sends one unprompted, so a link to a client older than 16,
 *   or to a plain [NamedMux], carries no byte it did not carry before 16.
 * - A late or repeated [Hello] is ignored, never a tear: a link has one first frame.
 * - A client honours a [RoomId] only over a base with exactly one far side, as a hub link has
 *   ([HubLinkFraming]).
 *
 * No room's frames can look like a control frame: [NamedMux.channel] refuses an empty name, and from
 * 16 [MuxServerLoom.host] does too. A client older than 16 drops one unread, since its mux has no
 * channel view whose name is empty. A server older than 16 routes a frame by name to a hosted room, so
 * a room it hosted under an empty session name would take every 16 client's three-byte [Hello] as a
 * frame of its own. No [NamedMux] can open such a room, so no client could reach it on purpose.
 *
 * Only a [MuxClientLoom]'s mux sends or reads these ([HubLinkFraming]). A plain [NamedMux], the mux
 * of a mesh, does neither, so no peer on a mesh can rename itself with a [RoomId].
 *
 * ## Growing it
 *
 * Decoding never refuses. A type this build does not know is skipped, with no reply. A [Hello]'s
 * unknown bits and any bytes past the ones this build reads are ignored, and a byte a short body does
 * not carry reads as zero.
 *
 * So each new hub feature is **a new [HubCapability] bit**, and, if it needs bytes on the wire, **a
 * new control type**, sent only to a peer whose [Hello] advertised the bit. No body but [Hello]'s is
 * ever extended: [RoomId]'s decoder refuses a frame whose id does not end exactly at the frame's end,
 * so a field appended to it would make every 16 client drop the whole word. There is no
 * must-understand bit and no version byte: a feature a peer cannot read is one it did not advertise,
 * and a hub that needs it refuses that peer the way a room hosted as a chosen id refuses a client
 * without [HubCapability.ROOM_IDS].
 */
internal sealed interface HubControl {

    /**
     * Both ways, once per link: what this end reads. The client's is its link's first frame; the hub's
     * is its answer to it. [capabilities] holds the bits this build knows; a peer's other bits are
     * dropped on decode.
     */
    data class Hello(val capabilities: Set<HubCapability>) : HubControl {
        companion object {
            /** What this build reads, which is what it says in every [Hello] it sends. */
            val THIS_BUILD: Hello = Hello(setOf(HubCapability.ROOM_IDS))
        }
    }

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
        private const val HELLO: Byte = 0x01
        private const val ROOM_ID: Byte = 0x02

        /** `[0x00]`, the empty name, then the type. */
        private const val HEADER_BYTES = 2

        fun encode(control: HubControl): ByteArray = when (control) {
            is Hello -> encodeHello(control)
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

        /** As few body bytes as hold the highest bit set: none for an empty set. */
        private fun encodeHello(hello: Hello): ByteArray {
            val bodyBytes = hello.capabilities.maxOfOrNull { it.bit / Byte.SIZE_BITS + 1 } ?: 0
            return ByteArray(HEADER_BYTES + bodyBytes).also { buf ->
                buf[1] = HELLO
                hello.capabilities.forEach { capability ->
                    val at = HEADER_BYTES + capability.bit / Byte.SIZE_BITS
                    buf[at] = (buf[at].toInt() or (1 shl capability.bit % Byte.SIZE_BITS)).toByte()
                }
            }
        }

        /** Whether [swatch] is a control frame: its name is empty. */
        fun isControl(swatch: Swatch): Boolean = swatch.payloadSize >= 1 && swatch.byteAt(0) == 0.toByte()

        /**
         * The control [swatch] carries, or `null` when it carries none this build reads: not a
         * control frame, a type this build does not know, or a malformed [RoomId].
         *
         * Never throws, since both ends decode on a link's single read loop, which a throw would
         * end. Reads [swatch] in place, so a body of any length costs only the bytes this build reads.
         */
        fun decode(swatch: Swatch): HubControl? {
            if (!isControl(swatch) || swatch.payloadSize < HEADER_BYTES) return null
            return when (swatch.byteAt(1)) {
                HELLO -> decodeHello(swatch)
                ROOM_ID -> decodeRoomId(swatch)
                else -> null
            }
        }

        private fun decodeHello(swatch: Swatch): Hello =
            Hello(HubCapability.entries.filterTo(mutableSetOf()) { swatch.helloBit(it.bit) })

        /** Bit [bit] of a [Hello]'s body, zero past the body's end. */
        private fun Swatch.helloBit(bit: Int): Boolean {
            val at = HEADER_BYTES + bit / Byte.SIZE_BITS
            return at < payloadSize && (byteAt(at).toInt() and (1 shl bit % Byte.SIZE_BITS)) != 0
        }

        private fun decodeRoomId(swatch: Swatch): RoomId? {
            val size = swatch.payloadSize
            if (size < HEADER_BYTES + 1) return null
            val nameLen = swatch.byteAt(HEADER_BYTES).toInt() and 0xFF
            val idLenAt = HEADER_BYTES + 1 + nameLen
            if (nameLen == 0 || size < idLenAt + Int.SIZE_BYTES) return null
            val idLen = swatch.intAt(idLenAt)
            val idAt = idLenAt + Int.SIZE_BYTES
            // Subtracted, not added: a declared length near Int.MAX_VALUE wraps an addition negative.
            if (idLen < 0 || size - idAt != idLen) return null
            val room = swatch.decodeRange(HEADER_BYTES + 1, idLenAt)
            val id = swatch.decodeRange(idAt, size)
            // The type's `init` is the width check, and it throws: a name of malformed UTF-8 decodes
            // to replacement characters that can re-encode past 255 bytes. Turned into `null` here.
            return try {
                RoomId(room, PeerId(id))
            } catch (_: IllegalArgumentException) {
                null
            }
        }

        /** The 4-byte big-endian [Int] at [at], read in place. */
        private fun Swatch.intAt(at: Int): Int =
            ((byteAt(at).toInt() and 0xFF) shl 24) or
                ((byteAt(at + 1).toInt() and 0xFF) shl 16) or
                ((byteAt(at + 2).toInt() and 0xFF) shl 8) or
                (byteAt(at + 3).toInt() and 0xFF)

        private fun Swatch.decodeRange(from: Int, to: Int): String = data.decodeToString(offset + from, offset + to)
    }
}

/**
 * One thing a hub link's end can read, advertised as one bit of its [HubControl.Hello]. A new hub
 * feature is a new entry here with a bit no entry has used, never a reused one: an older peer reads
 * the bit as the feature it meant when that peer was built.
 */
internal enum class HubCapability(val bit: Int) {
    /** Bit 0: reads [HubControl.RoomId], so it can be admitted to a room hosted as a chosen id. */
    ROOM_IDS(bit = 0),
}
