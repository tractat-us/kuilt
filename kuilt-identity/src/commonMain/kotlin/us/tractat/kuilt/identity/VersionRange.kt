package us.tractat.kuilt.identity

/**
 * The versions of a protocol one build speaks: every one from [oldest] to [newest], both included.
 *
 * Two builds can share a room when their ranges [meet][meets]. Nobody picks a version from a range: it
 * says what its holder understands.
 *
 * It cannot be made upside down: the constructor refuses an [oldest] above [newest]. Two numbers that a
 * peer sent go through [ofOrNull].
 *
 * @throws IllegalArgumentException when [oldest] is above [newest].
 */
public class VersionRange(public val oldest: Int, public val newest: Int) {
    init {
        require(oldest <= newest) { "a version range runs from the oldest to the newest, not from $oldest to $newest" }
    }

    /** Whether some version is in both ranges. */
    public fun meets(other: VersionRange): Boolean = oldest <= other.newest && other.oldest <= newest

    override fun equals(other: Any?): Boolean = other is VersionRange && oldest == other.oldest && newest == other.newest

    override fun hashCode(): Int = 31 * oldest + newest

    /** As `22..24`. */
    override fun toString(): String = "$oldest..$newest"

    public companion object {
        /** The range from [oldest] to [newest], or `null` when that is upside down. */
        public fun ofOrNull(oldest: Int, newest: Int): VersionRange? = if (oldest <= newest) VersionRange(oldest, newest) else null
    }
}
