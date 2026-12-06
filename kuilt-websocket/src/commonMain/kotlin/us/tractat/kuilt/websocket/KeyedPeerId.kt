@file:OptIn(IdentityInternalApi::class) // the keyed id's format, written once in :kuilt-identity

package us.tractat.kuilt.websocket

import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Principal
import us.tractat.kuilt.core.fabric.LinkAdmission
import us.tractat.kuilt.identity.DidKey
import us.tractat.kuilt.identity.IdentityInternalApi
import us.tractat.kuilt.identity.KEYED_PEER_ID_SEPARATOR
import us.tractat.kuilt.identity.keyedPeerIdValue

/**
 * A hub peer id that belongs to one device key: `<did:key>/<label>`.
 *
 * A peer id is normally whatever a peer says it is, so on a hub anyone can announce someone else's
 * id and take its traffic. A keyed id names the key it belongs to, so a hub that knows which key
 * each link proved can refuse a link announcing an id under any other key. That is what
 * [LinkAdmission.Companion.keyed] does.
 *
 * The [label] is any string the device chooses, one per tab, so two tabs on one key keep distinct
 * ids. Two links announcing the same label under the same key are the same id, and the hub keeps
 * one of them, as for any duplicate. A label is never empty and never contains [SEPARATOR], so the
 * key and the label always split back apart the one way. A [DidKey] contains no `/` either.
 *
 * Keyed ids are for hub links. A room acting as a persona over a loom whose ids are keyed
 * (`TransportCapability.keyedPeerIds`, which a [KtorHubLinkLoom] built with `keyedHub = true` says)
 * presents one on its own: its derived `kp-…` id as the label under the persona's key. Otherwise a
 * room's ids are self-chosen.
 *
 * @sample us.tractat.kuilt.websocket.sampleKeyedPeerId
 */
public class KeyedPeerId(
    /** The device key this id belongs to. */
    public val key: DidKey,
    /** The device's own name for this link, such as a tab. Not empty; contains no [SEPARATOR]. */
    public val label: String,
) {
    /** Checked here: an empty label, or one containing [SEPARATOR], throws [IllegalArgumentException]. */
    private val value: String = keyedPeerIdValue(key, label)

    /** The id to announce, `<did:key>/<label>`. */
    public val peerId: PeerId get() = PeerId(value)

    override fun equals(other: Any?): Boolean =
        other is KeyedPeerId && other.key == key && other.label == label

    override fun hashCode(): Int = 31 * key.hashCode() + label.hashCode()

    override fun toString(): String = peerId.value

    public companion object {
        /** What separates the key from the label. */
        public const val SEPARATOR: Char = KEYED_PEER_ID_SEPARATOR

        /**
         * The keyed id [peerId] names: its `did:key` up to the first [SEPARATOR], then its label.
         * The key is read with [DidKey.parse], so it must be on the curve as well as well-formed.
         *
         * @throws IllegalArgumentException when [peerId] has no [SEPARATOR], its key is not a P-256
         *   `did:key`, or its label is empty or contains a [SEPARATOR].
         * @throws IllegalStateException when this platform's provider cannot decode a key at all.
         */
        public suspend fun parse(peerId: PeerId): KeyedPeerId {
            val value = peerId.value
            val at = value.indexOf(SEPARATOR)
            require(at >= 0) { "not a keyed peer id: no '$SEPARATOR' separates a key from a label" }
            val key = DidKey.parse(value.substring(0, at))
            return KeyedPeerId(key, value.substring(at + 1))
        }

        /** As [parse], but `null` for an id that is not keyed. A provider failure still throws. */
        public suspend fun parseOrNull(peerId: PeerId): KeyedPeerId? =
            try {
                parse(peerId)
            } catch (_: IllegalArgumentException) {
                // Not a supertype of CancellationException, so this cannot swallow one.
                null
            }
    }
}

/**
 * A [LinkAdmission] for a keyed hub: a link joins only when its principal names a device key and the
 * peer id it announced is a [KeyedPeerId] under that same key.
 *
 * The principal is the one [HubPrincipal.of] writes, put on the link by whatever proved the key when
 * the link was accepted: the key's `did:key` string, `Principal(key.value)`, for a device dialling as
 * itself, or `<persona id>/<did:key>` for a device proven one of a persona's. Either way the id is
 * bound to the key, never to the persona, so another device of the same persona cannot take this
 * device's id. A link announcing an id under another key is refused, so it never reaches the mesh's
 * duplicate-link tiebreak and cannot take that key's id over. An unattested link is refused, and so
 * is a link whose principal [HubPrincipal.parse] does not read, and a link announcing an id that is
 * not keyed at all.
 *
 * It binds ids to keys on a hub's links only. A room's peer ids stay self-chosen.
 *
 * @sample us.tractat.kuilt.websocket.sampleKeyedPeerId
 */
public fun LinkAdmission.Companion.keyed(): LinkAdmission = KeyedLinkAdmission

private val KeyedLinkAdmission = LinkAdmission { principal: Principal?, remoteId: PeerId ->
    val proven = principal?.let { HubPrincipal.parse(it) } ?: return@LinkAdmission false
    KeyedPeerId.parseOrNull(remoteId)?.key == proven.key
}
