package us.tractat.kuilt.presence

import us.tractat.kuilt.gossip.RelayPolicy
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * How long a device may be shown for, and what a board will hold.
 *
 * Every device of a board should use the same [maxLease] and [maxValueBytes]. A device with a smaller
 * [maxValueBytes] neither shows nor passes on a longer value.
 *
 * @property lease how long others may show this device after each heartbeat. It sends one every third
 *   of this, so a row outlives one lost heartbeat and not two in a row.
 * @property maxLease the longest this device shows anyone for on one heartbeat, whatever lease it names.
 * @property maxValueBytes the longest value published or accepted.
 * @property forgetAfter how long an author's highest counter is kept after it last rose. A recording
 *   made before then is refused. At least twice [maxLease], so that nobody still shown is forgotten.
 * @property maxAuthors how many authors' counters are kept. Past it, a new author is refused.
 * @throws IllegalArgumentException when a value is out of range, or [lease] is longer than [maxLease].
 */
public class PresenceConfig(
    public val lease: Duration = 15.seconds,
    public val maxLease: Duration = 60.seconds,
    public val maxValueBytes: Int = DEFAULT_MAX_VALUE_BYTES,
    public val forgetAfter: Duration = RelayPolicy.NewestPerAuthor.DEFAULT_FORGET_AFTER,
    public val maxAuthors: Int = RelayPolicy.NewestPerAuthor.DEFAULT_MAX_AUTHORS,
) {
    init {
        require(lease >= MIN_LEASE) { "lease must be at least $MIN_LEASE (was $lease)" }
        require(lease <= maxLease) { "lease ($lease) is longer than maxLease ($maxLease), so readers would cut it short" }
        // A statement carries its lease as a 4-byte count of milliseconds.
        require(maxLease <= Int.MAX_VALUE.milliseconds) { "maxLease must be at most ${Int.MAX_VALUE.milliseconds} (was $maxLease)" }
        require(maxValueBytes in 0..MAX_FIELD_BYTES) { "maxValueBytes must be 0 to $MAX_FIELD_BYTES (was $maxValueBytes)" }
        require(forgetAfter >= maxLease * 2) { "forgetAfter ($forgetAfter) must be at least twice maxLease ($maxLease)" }
        require(maxAuthors > 0) { "maxAuthors must be positive (was $maxAuthors)" }
    }

    public companion object {
        /** Default for [maxValueBytes]. */
        public const val DEFAULT_MAX_VALUE_BYTES: Int = 1024

        /** The longest value a signed statement can carry. */
        private const val MAX_FIELD_BYTES = 65_535

        /** A third of it is a whole number of milliseconds to wait between heartbeats. */
        private val MIN_LEASE = 3.milliseconds
    }
}
