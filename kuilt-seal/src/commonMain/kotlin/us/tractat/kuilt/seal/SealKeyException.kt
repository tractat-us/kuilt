package us.tractat.kuilt.seal

/**
 * [SealPublicKey.decode] refused its bytes. [reason] says which way.
 *
 * It is an [IllegalArgumentException], as the key decoder's failures always were, so a caller that
 * catches that keeps working. Like [SealedBoxException] it has no [cause]. Besides the reason, its
 * message carries at most the key's first byte, its length, or the class name of a provider
 * exception: nothing secret, since a public key is public, and never text the provider wrote.
 */
public class SealKeyException internal constructor(
    public val reason: Reason,
    detail: String? = null,
) : IllegalArgumentException(if (detail == null) reason.summary else "${reason.summary} ($detail)") {

    /**
     * Why [SealPublicKey.decode] refused a key.
     *
     * Entries may be added in a later version, so match on this with an `else` branch. One is likely:
     * when a hybrid post-quantum key arrives, a key for an algorithm this build knows but this
     * platform cannot run will need a decision on how it is reported.
     */
    public enum class Reason(internal val summary: String) {
        /**
         * The key's first byte names an algorithm this build does not read. A key written by a later
         * build, for an algorithm added since, is refused this way, whatever its length. So are
         * `0x02` and `0x03`, reserved for compressed P-256, which a later build may read.
         */
        UNSUPPORTED_ALGORITHM("public key names an algorithm this build does not read"),

        /**
         * The bytes are not a key: empty, starting with a byte no key can start with (`0x00`,
         * `0x06` or `0x07`), or naming P-256 but not a P-256 point in uncompressed form.
         */
        MALFORMED("public key is malformed"),
    }
}
