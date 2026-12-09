package us.tractat.kuilt.session

import us.tractat.kuilt.core.DerivedIdScope
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Tag
import us.tractat.kuilt.identity.DidKey
import us.tractat.kuilt.identity.derivedPeerIdValue
import us.tractat.kuilt.identity.keyedPeerIdValue
import us.tractat.kuilt.identity.requireSignableText

/**
 * The peer id a room presents, derived from who it acts as and what it dials (#3954).
 *
 * A persona, or an ephemeral persona, presents `kp-…`: the identity module's derivation over its key
 * on this device and the dialled bytes below, with the factory's instance name when it has one. So
 * one persona presents one id per room and instance, the same after
 * a restart, two personas in one room present two, and, except over a loom whose ids are keyed
 * (below), nothing in the id ties a persona's rooms together. [ActAs.Device] derives nothing and keeps the id the app gave its loom: `null`, as
 * [us.tractat.kuilt.core.Rendezvous.selfId] means it. "Presents" is the loom's to keep, and every
 * fabric keeps it.
 *
 * ## Over a loom whose ids are keyed
 *
 * A loom that says its ids are keyed ([us.tractat.kuilt.core.TransportCapability.keyedPeerIds]), a
 * hub link the app declared keyed, reaches a hub that admits an id only under the key the link
 * proved. There the room presents the derived id as a label under the same key it is derived from:
 * `<did:key>/kp-…`, the form `KeyedPeerId` writes. That key is the one a dial as the persona proves,
 * so the hub admits it. It is not free: the label differs in every room (or, per hub, is one), but the key does not, and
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
 * ## Over a loom whose ids are per hub
 *
 * A loom that says its derived ids reach every room on one hub
 * ([us.tractat.kuilt.core.TransportCapability.derivedIdScope] is [DerivedIdScope.PerHub]), a hub
 * link the app declared so, gives a stored persona ([ActAs.Persona]) one id on that hub: the
 * derivation runs over the hub's name in place of the room's bytes (#4283). Every room the persona
 * joins or hosts there presents that id, so a `MuxClientLoom` carries them all on one link, and two
 * hubs give two ids. The key is still the persona's own, so two personas never share an id.
 *
 * Only a stored persona. An ephemeral one ([ActAs.Ephemeral]) derives per room on every loom, since
 * anonymous play rests on no two of its rooms sharing an id; the device ([ActAs.Device]) derives
 * nothing. A peer fabric never says per hub, so on one a stored persona stays per room too.
 *
 * ```
 * hub:  03 ‖ hub
 * ```
 *
 * The leading byte differs from a room's, so no hub's bytes are a room's. A keyed hub keys the
 * per-hub id as it keys any other: `<did:key>/kp-…`.
 *
 * ## The instance
 *
 * Two processes that share one `DeviceKeyStore`, such as two browser tabs on one origin, hold one
 * persona's one key, so over the bytes above they derive one id, and in one room each takes the
 * other's seat (#4256). A factory given an instance name (`SeamRoomFactory(instance = …)`) adds the
 * name after the room's bytes, behind a present byte; a factory given none adds nothing:
 *
 * ```
 * no instance:  pattern, tag or hub, as above
 * instance:     pattern, tag or hub ‖ 01 ‖ instance
 * ```
 *
 * So a factory given no instance derives the id it derived before instances existed, byte for byte.
 * Each encoding above reads to its end with nothing left over, so no room with an instance gives the
 * bytes of a room without one.
 *
 * The name enters the hash rather than being appended to the id. The id keeps its form, `kp-` and 22
 * base58 characters, so it is still a label under a keyed hub's key with no separator to refuse in a
 * caller's name, and the name itself, a tab id the app keeps, is never shown to the room.
 *
 * A changed encoding is a changed id for every persona in every room, so it is pinned by golden
 * vectors (`PeerIdDerivationTest`).
 */
internal object PeerIdDerivation {
    /**
     * The id a room hosted or lobbied with [pattern] over [loom] presents, acting as [actAs], from a
     * factory given [instance].
     *
     * [instance] is required here and in [dialled], with `null` written out where there is none:
     * whether a call site passes it decides which id its room presents, so leaving it out by default
     * would be a wrong id that compiles.
     */
    fun of(actAs: ActAs, pattern: Pattern, loom: Loom, instance: String?): PeerId? =
        keyOf(actAs)?.let { presented(it, perHub(actAs, loom, instance) ?: dialled(pattern, instance), loom) }

    /** The id a room joined through [tag] over [loom] presents, acting as [actAs], from a factory given [instance]. */
    fun of(actAs: ActAs, tag: Tag, loom: Loom, instance: String?): PeerId? =
        keyOf(actAs)?.let { presented(it, perHub(actAs, loom, instance) ?: dialled(tag, instance), loom) }

    /**
     * The hub's bytes when [actAs] is a stored persona and [loom] says its derived ids are per hub, and
     * otherwise `null`, for the room's own bytes. An ephemeral persona is never per hub.
     */
    private fun perHub(actAs: ActAs, loom: Loom, instance: String?): ByteArray? {
        if (actAs !is ActAs.Persona) return null
        val scope = loom.capability().derivedIdScope as? DerivedIdScope.PerHub ?: return null
        return dialled(scope, instance)
    }

    /**
     * Refuses an instance name: an empty one, since a caller that meant no name passes `null`, and one
     * that is not well-formed text, which UTF-8 would encode the same as another name.
     */
    fun requireInstance(instance: String) {
        require(instance.isNotEmpty()) { "instance: an instance name is never empty; pass null for none" }
        requireSignableText(instance, "instance")
    }

    /** The derived id over [dialled], keyed under [key] when [loom] says its ids are keyed. */
    private fun presented(key: DidKey, dialled: ByteArray, loom: Loom): PeerId {
        val derived = derivedPeerIdValue(key, dialled)
        return PeerId(if (loom.capability().keyedPeerIds) keyedPeerIdValue(key, derived) else derived)
    }

    fun dialled(pattern: Pattern, instance: String?): ByteArray =
        byteArrayOf(HOSTED) + field(pattern.sessionName) + optional(pattern.roomKey) + trailer(instance)

    fun dialled(tag: Tag, instance: String?): ByteArray =
        byteArrayOf(JOINED) + field(tag.sessionName) + field(tag.peerKey) + optional(tag.roomKey) + trailer(instance)

    fun dialled(hub: DerivedIdScope.PerHub, instance: String?): ByteArray =
        byteArrayOf(HUB) + field(hub.hub) + trailer(instance)

    /** Nothing for no instance, so an id derived without one is the id derived before instances existed. */
    private fun trailer(instance: String?): ByteArray {
        if (instance == null) return byteArrayOf()
        requireInstance(instance)
        return byteArrayOf(PRESENT) + field(instance)
    }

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
    private const val HUB: Byte = 0x03
    private const val ABSENT: Byte = 0x00
    private const val PRESENT: Byte = 0x01
    private const val MAX_FIELD = 0xFFFF
}
