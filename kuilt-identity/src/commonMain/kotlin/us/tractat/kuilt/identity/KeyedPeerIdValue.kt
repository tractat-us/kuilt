package us.tractat.kuilt.identity

/**
 * The hub peer id that belongs to [key] under [label]: [key]'s `did:key`, then
 * [KEYED_PEER_ID_SEPARATOR], then [label]. A hub that knows which key a link proved admits only an id
 * under that key. A [DidKey] contains no separator, and a label must not either, so the two always
 * split back apart the one way.
 *
 * The format is written here, beside [DidKey], so that `:kuilt-websocket`'s `KeyedPeerId` and
 * `:kuilt-session`'s derived peer ids write it once. Plain, not `suspend`.
 *
 * @throws IllegalArgumentException when [label] is empty or contains [KEYED_PEER_ID_SEPARATOR].
 */
@IdentityInternalApi
public fun keyedPeerIdValue(key: DidKey, label: String): String {
    require(label.isNotEmpty()) { "a KeyedPeerId's label is empty" }
    require(KEYED_PEER_ID_SEPARATOR !in label) { "a KeyedPeerId's label contains '$KEYED_PEER_ID_SEPARATOR': $label" }
    return "${key.value}$KEYED_PEER_ID_SEPARATOR$label"
}

/** What separates the key from the label in [keyedPeerIdValue]. */
@IdentityInternalApi
public const val KEYED_PEER_ID_SEPARATOR: Char = '/'
