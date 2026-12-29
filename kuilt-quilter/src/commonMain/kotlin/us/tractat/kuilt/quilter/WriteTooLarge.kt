package us.tractat.kuilt.quilter

/**
 * A write to a [Quilter] that its connection cannot carry, refused before anything changed.
 *
 * The state is as it was, no peer was told, and the next write is not held up. Make the change in smaller writes, or
 * keep what is large somewhere else and write a reference to it. The same write fails again until the limit rises.
 *
 * @property frameBytes the size of the message that would carry the write, with the header of the [Quilter] in it.
 * @property limitBytes the largest message that the connection carries now, for all the peers on it.
 */
public class WriteTooLarge(
    public val frameBytes: Int,
    public val limitBytes: Int,
) : IllegalArgumentException("the write takes a message of $frameBytes bytes, and the connection carries $limitBytes at most")
