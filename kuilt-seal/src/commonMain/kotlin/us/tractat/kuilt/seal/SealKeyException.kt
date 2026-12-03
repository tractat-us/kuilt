package us.tractat.kuilt.seal

/**
 * [SealPublicKey.decode] refused its bytes. [reason] says which way.
 *
 * It is an [IllegalArgumentException], as the key decoder's failures always were, so a caller that
 * catches that keeps working. Like [SealedBoxException] it has no [cause], and its message names
 * the reason and at most the key's first byte, which is public.
 */
public class SealKeyException internal constructor(
    public val reason: Reason,
    detail: String? = null,
) : IllegalArgumentException(if (detail == null) reason.summary else "${reason.summary} ($detail)") {

    /** Why [SealPublicKey.decode] refused a key. */
    public enum class Reason(internal val summary: String) {
        /**
         * The key's first byte names an algorithm this build does not read. A key written by a later
         * build, for an algorithm added since, is refused this way, whatever its length.
         */
        UNSUPPORTED_ALGORITHM("public key names an algorithm this build does not read"),

        /** The first byte names an algorithm this build reads, but the bytes are not such a key. */
        MALFORMED("public key is malformed"),
    }
}
