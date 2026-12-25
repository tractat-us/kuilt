package us.tractat.kuilt.presence

import us.tractat.kuilt.identity.DidKey

/**
 * One row of a presence board: a device that said it is here, and what it said about itself.
 *
 * Its signature was checked, so [author] did say this. It may have said it some time ago: see
 * [LeasedPresence] for what a row is worth.
 *
 * Two are equal when their [author] and the bytes of their [value] are.
 */
public class PresentDevice(
    /** The key that signed the row. */
    public val author: DidKey,
    value: ByteArray,
) {
    private val valueBytes = value.copyOf()

    /** What the device published, in the app's own bytes: a copy. */
    public val value: ByteArray get() = valueBytes.copyOf()

    override fun equals(other: Any?): Boolean =
        other is PresentDevice && author == other.author && valueBytes.contentEquals(other.valueBytes)

    override fun hashCode(): Int = 31 * author.hashCode() + valueBytes.contentHashCode()

    /** Gives the value's size only, since the value is the app's. */
    override fun toString(): String = "PresentDevice(author=${author.value}, value=${valueBytes.size} bytes)"
}
