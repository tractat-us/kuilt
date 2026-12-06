package us.tractat.kuilt.session

import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Tag
import us.tractat.kuilt.identity.DidKey
import us.tractat.kuilt.identity.derivedPeerIdValue
import us.tractat.kuilt.identity.keyedPeerIdValue

/**
 * The peer id a room presents, derived from who it acts as and what it dials (#3954).
 *
 * A persona, or an ephemeral persona, presents `kp-…`: the identity module's derivation over its key
 * on this device and the dialled bytes below. So one persona presents one id per room, the same after
 * a restart, two personas in one room present two, and, except over a loom whose ids are keyed
 * (below), nothing in the id ties a persona's rooms together. [ActAs.Device] derives nothing and keeps the id the app gave its loom: `null`, as
 * [us.tractat.kuilt.core.Rendezvous.selfId] means it. "Presents" is the loom's to keep: every fabric
 * does except Multipeer, which shows its own id whatever the rendezvous chose (#4187).
 *
 * ## Over a loom whose ids are keyed
 *
 * A loom that says its ids are keyed ([us.tractat.kuilt.core.TransportCapability.keyedPeerIds]), a
 * hub link the app declared keyed, reaches a hub that admits an id only under the key the link
 * proved. There the room presents the derived id as a label under the same key it is derived from:
 * `<did:key>/kp-…`, the form `KeyedPeerId` writes. That key is the one a dial as the persona proves,
 * so the hub admits it. It is not free: the label differs in every room, but the key does not, and
 * on a mesh hub every spoke sees every other spoke's id, so one persona's rooms on that hub are
 * visibly one key's. That is why the loom says so only when the app declares it. A `kp-` id is
 * base58 and never contains the separator, so it is always a label.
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
    /** The id a room hosted or lobbied with [pattern] over [loom] presents, acting as [actAs]. */
    fun of(actAs: ActAs, pattern: Pattern, loom: Loom): PeerId? = keyOf(actAs)?.let { presented(it, dialled(pattern), loom) }

    /** The id a room joined through [tag] over [loom] presents, acting as [actAs]. */
    fun of(actAs: ActAs, tag: Tag, loom: Loom): PeerId? = keyOf(actAs)?.let { presented(it, dialled(tag), loom) }

    /** The derived id over [dialled], keyed under [key] when [loom] says its ids are keyed. */
    private fun presented(key: DidKey, dialled: ByteArray, loom: Loom): PeerId {
        val derived = derivedPeerIdValue(key, dialled)
        return PeerId(if (loom.capability().keyedPeerIds) keyedPeerIdValue(key, derived) else derived)
    }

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
