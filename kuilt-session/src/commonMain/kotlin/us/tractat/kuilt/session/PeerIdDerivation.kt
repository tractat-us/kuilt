package us.tractat.kuilt.session

import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Tag
import us.tractat.kuilt.identity.DidKey
import us.tractat.kuilt.identity.derivedPeerIdValue

/**
 * The peer id a room presents, derived from who it acts as and what it dials (#3954).
 *
 * A persona, or an ephemeral persona, presents `kp-…`: the identity module's derivation over its key
 * on this device and the dialled bytes below. So one persona presents one id per room, the same after
 * a restart, two personas in one room present two, and nothing in the id ties a persona's rooms
 * together. [ActAs.Device] derives nothing and keeps the id the app gave its loom: `null`, as
 * [us.tractat.kuilt.core.Rendezvous.selfId] means it. "Presents" is the loom's to keep: every fabric
 * does except Multipeer, which shows its own id whatever the rendezvous chose (#4187).
 *
 * ## The dialled bytes
 *
 * The value the caller weaves, before any weave, so it is known before the room exists. Strings are
 * UTF-8 behind a big-endian `u16` byte count; an absent room key is `00`, a present one `01` and the
 * string.
 *
 * ```
 * pattern (host, lobby): 01 ‖ sessionName ‖ roomKey?
 * tag (join):            02 ‖ sessionName ‖ peerKey ‖ roomKey?
 * ```
 *
 * These are the fields [Pattern] and [Tag] themselves declare, because [Tag] is open and a fabric's
 * own fields (a URL, an address) are not visible here. [Pattern.maxPeers] is left out: it is a limit
 * on the room, not its name, so changing it does not change who a persona is in that room. A tag's
 * [Tag.peerKey] is in: without it, two hosts' rooms advertised under one session name would give a
 * persona one id in both. The cost is that a fabric whose peer key changes between browses, such as
 * Nearby's endpoint id, gives a new id on each.
 *
 * A changed encoding is a changed id for every persona in every room, so it is pinned by golden
 * vectors (`PeerIdDerivationTest`).
 */
internal object PeerIdDerivation {
    fun of(actAs: ActAs, pattern: Pattern): PeerId? = keyOf(actAs)?.let { PeerId(derivedPeerIdValue(it, dialled(pattern))) }

    fun of(actAs: ActAs, tag: Tag): PeerId? = keyOf(actAs)?.let { PeerId(derivedPeerIdValue(it, dialled(tag))) }

    fun dialled(pattern: Pattern): ByteArray =
        byteArrayOf(HOSTED) + field(pattern.sessionName) + optional(pattern.roomKey)

    fun dialled(tag: Tag): ByteArray =
        byteArrayOf(JOINED) + field(tag.sessionName) + field(tag.peerKey) + optional(tag.roomKey)

    /** The key whose point the id is derived over: the one the room signs with, for those that derive. */
    private fun keyOf(actAs: ActAs): DidKey? = when (actAs) {
        ActAs.Device -> null
        is ActAs.Persona -> actAs.persona.key.id
        is ActAs.Ephemeral -> actAs.persona.key.id
    }

    private fun field(value: String): ByteArray {
        val bytes = value.encodeToByteArray()
        require(bytes.size <= MAX_FIELD) { "a dialled name is ${bytes.size} bytes of UTF-8; a peer id derives over at most $MAX_FIELD" }
        return byteArrayOf((bytes.size ushr 8).toByte(), bytes.size.toByte()) + bytes
    }

    private fun optional(value: String?): ByteArray = if (value == null) byteArrayOf(ABSENT) else byteArrayOf(PRESENT) + field(value)

    private const val HOSTED: Byte = 0x01
    private const val JOINED: Byte = 0x02
    private const val ABSENT: Byte = 0x00
    private const val PRESENT: Byte = 0x01
    private const val MAX_FIELD = 0xFFFF
}
