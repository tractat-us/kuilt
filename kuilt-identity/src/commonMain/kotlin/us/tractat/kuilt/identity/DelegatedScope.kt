package us.tractat.kuilt.identity

/**
 * One thing a [Delegation] lets its agent do for the person, named by the app: `board:write`, say.
 *
 * kuilt compares scopes and never reads them. What `board:write` allows is the app's to decide; kuilt
 * checks only that a scope an action asks for is one the delegation holds. A scope is text because
 * every app's scopes are names, and it is compared by its exact bytes: `Board:write` is another scope.
 *
 * On the wire a scope is its UTF-8, 1 to [MAX_BYTES] bytes. Scopes sort by those bytes, unsigned,
 * which is the order a delegation lists them in. That is code-point order, and not the order of
 * [String.compareTo], which compares UTF-16 code units.
 *
 * **Scopes starting [RESERVED_PREFIX] are kuilt's.** The constructor refuses one, so an app cannot
 * grant one by accident: only kuilt's own API mints a scope in that namespace. A reserved scope only
 * ever adds to what a delegation allows and never restricts it, a promise of the format, so a build
 * that meets a reserved scope it does not know can ignore it: it then honours less than the delegation
 * allows, never more. [Delegation.scopes] holds the app's scopes alone.
 *
 * Two scopes are equal when their text is.
 *
 * @throws IllegalArgumentException when [value] starts [RESERVED_PREFIX], is empty, holds an unpaired
 *   surrogate, or is longer than [MAX_BYTES] bytes of UTF-8.
 */
public class DelegatedScope private constructor(
    /** The scope's name, as the app wrote it. */
    public val value: String,
    private val utf8: ByteArray,
) : Comparable<DelegatedScope> {
    public constructor(value: String) : this(value, appScopeBytes(value))

    /** Whether this scope is in kuilt's namespace, [RESERVED_PREFIX]. Only a decoded one can be. */
    internal val isReserved: Boolean get() = isReserved(value)

    /** The UTF-8 a delegation's scope field carries, for this module's encoder, which never writes to it. */
    internal fun utf8Unsafe(): ByteArray = utf8

    /** By the UTF-8 bytes, unsigned: the order a delegation lists its scopes in. */
    override fun compareTo(other: DelegatedScope): Int = compareUnsigned(utf8, other.utf8)

    override fun equals(other: Any?): Boolean = other is DelegatedScope && value == other.value

    override fun hashCode(): Int = value.hashCode()

    override fun toString(): String = "DelegatedScope($value)"

    public companion object {
        /** The longest scope, in bytes of UTF-8: one `u8` length prefix. */
        public const val MAX_BYTES: Int = 255

        /** The namespace kuilt keeps for its own scopes. */
        public const val RESERVED_PREFIX: String = "kuilt/"

        /**
         * The scope whose UTF-8 is [bytes], reserved or not, or `null` unless [bytes] is 1 to
         * [MAX_BYTES] bytes of well-formed UTF-8. The decoder's way in: a delegation may carry a
         * reserved scope, and this build keeps it.
         */
        internal fun fromUtf8OrNull(bytes: ByteArray): DelegatedScope? {
            if (bytes.isEmpty() || bytes.size > MAX_BYTES) return null
            val value = StatementCodec.textOrNull(bytes) ?: return null
            return DelegatedScope(value, bytes.copyOf())
        }

        private fun isReserved(value: String): Boolean = value.startsWith(RESERVED_PREFIX)

        private fun appScopeBytes(value: String): ByteArray {
            require(!isReserved(value)) { "a scope starting \"$RESERVED_PREFIX\" is kuilt's own; an app cannot mint \"$value\"" }
            val utf8 = StatementCodec.text(value)
            require(utf8.size in 1..MAX_BYTES) { "a scope is 1 to $MAX_BYTES bytes of UTF-8, not ${utf8.size}" }
            return utf8
        }
    }
}
