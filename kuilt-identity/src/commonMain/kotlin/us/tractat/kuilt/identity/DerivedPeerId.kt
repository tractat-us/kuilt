package us.tractat.kuilt.identity

/**
 * The peer id [key] presents in a room it reaches by dialling [dialled]: one id per key and room,
 * the same on every run, and unrelated to the id the same key presents in any other room.
 *
 * The id is `kp-` and then base58btc of the first 16 bytes of
 *
 * ```
 * SHA-256("kuilt/peer-id/v1" ‖ point ‖ u16(len dialled) ‖ dialled)
 * ```
 *
 * where `point` is [key]'s 33-byte compressed point ([DidKey.compressedPoint]) and the length is
 * big-endian. That is a format: a room's other members see the id, and a device that re-derives it
 * after a restart must get the same one, so it changes only under a new domain string. The `kp-`
 * prefix keeps it apart from a fresh peer id, which is a UUID and never starts that way.
 *
 * What [dialled] holds is the caller's to define and keep stable. The room factory's encoding of a
 * pattern or a tag is in `:kuilt-session`.
 *
 * Plain, not `suspend`, so it runs on virtual time on every target.
 *
 * @throws IllegalArgumentException when [dialled] is longer than 65 535 bytes, which a `u16` cannot
 *   count.
 */
@IdentityInternalApi
public fun derivedPeerIdValue(key: DidKey, dialled: ByteArray): String {
    val digest = Sha256.digest(PEER_ID_DOMAIN + key.compressedPoint() + Layout.u16(dialled.size) + dialled)
    return PEER_ID_PREFIX + Base58.encode(digest.copyOfRange(0, PEER_ID_HASH_BYTES))
}

/** What every derived peer id starts with. */
private const val PEER_ID_PREFIX = "kp-"

/** How many bytes of the digest the id keeps: 128 bits, about 22 base58 characters. */
private const val PEER_ID_HASH_BYTES = 16

private val PEER_ID_DOMAIN = "kuilt/peer-id/v1".encodeToByteArray()
