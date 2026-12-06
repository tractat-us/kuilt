package us.tractat.kuilt.identity

/**
 * The room a joiner's Hello asked for, checked so a host can echo it back in a [Challenge.signV2].
 *
 * The Hello is unsigned, so its target is whatever the sender wrote. The echo is written behind a
 * marker byte, so its UTF-8 can hold at most 65 534 bytes, one fewer than a plain string field
 * ([requireSignableText]). [ofOrNull] applies that rule, and [Challenge.signV2] takes only this type,
 * so a host refuses a target it cannot echo when the Hello arrives, and signing never throws on it.
 */
@IdentityInternalApi
public class EchoedTarget private constructor(
    /** The target room, as the Hello named it. */
    public val value: String,
) {
    override fun equals(other: Any?): Boolean = other is EchoedTarget && value == other.value

    override fun hashCode(): Int = value.hashCode()

    /** Never names [value]: a held echo equals the host's room key, on kuilt-nw the TLS bearer secret (#4122). */
    override fun toString(): String = "EchoedTarget(<redacted>)"

    public companion object {
        /**
         * [value] as a target a challenge can echo, or `null` when it cannot be signed: it holds an
         * unpaired surrogate, which has no UTF-8, or its UTF-8 is longer than 65 534 bytes. Never
         * throws.
         */
        public fun ofOrNull(value: String): EchoedTarget? {
            val utf8 = try {
                StatementCodec.text(value)
            } catch (_: IllegalArgumentException) {
                return null
            }
            return if (utf8.size <= MAX_UTF8_SIZE) EchoedTarget(value) else null
        }

        /** The longest UTF-8 an echo can hold: a layout field, less the marker byte in front of it. */
        internal const val MAX_UTF8_SIZE: Int = Layout.MAX_FIELD_SIZE - 1
    }
}
