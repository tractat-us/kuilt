package us.tractat.kuilt.identity

/**
 * One run of a host's room: [SIZE] random bytes the host draws when its room starts, so that a host that
 * restarts, under the same key and in the same room, does not have its new admission 1 taken for its old
 * one. Equal when the bytes are.
 *
 * @throws IllegalArgumentException when [bytes] is not [SIZE] bytes.
 */
@IdentityInternalApi
public class HostRun(bytes: ByteArray) {
    private val value = bytes.copyOf()

    init {
        require(value.size == SIZE) { "a host's run is $SIZE bytes, not ${value.size}" }
    }

    /** The random bytes: a copy. */
    public val bytes: ByteArray get() = value.copyOf()

    override fun equals(other: Any?): Boolean = other is HostRun && value.contentEquals(other.value)

    override fun hashCode(): Int = value.contentHashCode()

    override fun toString(): String = "HostRun(${value.toHexString()})"

    public companion object {
        /** How many bytes a run is. */
        public const val SIZE: Int = 16

        internal fun ofOrNull(bytes: ByteArray): HostRun? = if (bytes.size == SIZE) HostRun(bytes) else null
    }
}

/**
 * One admission to a room: the [number]th the host made in its [run], counting from 1. A member that
 * leaves and is admitted again has another, whatever peer id it sits under, so a signed statement that
 * names an admission says nothing of the one before it or after (#4425).
 *
 * @throws IllegalArgumentException when [number] is less than 1.
 */
@IdentityInternalApi
public data class AdmissionId(public val run: HostRun, public val number: Long) {
    init {
        require(number >= 1) { "admissions count from 1, not $number" }
    }

    internal companion object {
        /** The admission the two layout fields name, or `null` when either is not what [HostRun.bytes] and [StatementCodec.int64] write. */
        fun ofOrNull(run: ByteArray, number: ByteArray): AdmissionId? {
            val counted = StatementCodec.int64OrNull(number)?.takeIf { it >= 1 } ?: return null
            return AdmissionId(HostRun.ofOrNull(run) ?: return null, counted)
        }
    }
}

/**
 * An admission still live when a host signed a [HostWelcomeV3]: its [number] in the host's run, and the
 * number of the last [HostMemberNotice] the host made about it, 0 for none.
 *
 * @throws IllegalArgumentException when [number] is less than 1, or [lastNotice] is negative.
 */
@IdentityInternalApi
public data class LiveAdmission(public val number: Long, public val lastNotice: Int) {
    init {
        require(number >= 1) { "admissions count from 1, not $number" }
        require(lastNotice >= 0) { "a last notice is a notice's number, or 0 for none, not $lastNotice" }
    }

    internal companion object {
        private const val SIZE = Long.SIZE_BYTES + Int.SIZE_BYTES

        /** How many one layout field holds. */
        const val MAX_LISTED: Int = Layout.MAX_FIELD_SIZE / SIZE

        /** [live], back to back: each 8 bytes of number, then 4 of last notice. */
        fun encode(live: List<LiveAdmission>): ByteArray {
            val out = ByteArray(live.size * SIZE)
            live.forEachIndexed { i, admission ->
                StatementCodec.int64(admission.number).copyInto(out, i * SIZE)
                StatementCodec.int32(admission.lastNotice).copyInto(out, i * SIZE + Long.SIZE_BYTES)
            }
            return out
        }

        /** What [encode] wrote into [bytes], in whatever order it was written, or `null` for anything it could not have written. */
        fun decodeOrNull(bytes: ByteArray): List<LiveAdmission>? {
            if (bytes.size % SIZE != 0) return null
            return (0 until bytes.size / SIZE).map { i ->
                val at = i * SIZE
                val number = StatementCodec.int64OrNull(bytes.copyOfRange(at, at + Long.SIZE_BYTES)) ?: return null
                val lastNotice = StatementCodec.int32OrNull(bytes.copyOfRange(at + Long.SIZE_BYTES, at + SIZE)) ?: return null
                if (number < 1 || lastNotice < 0) return null
                LiveAdmission(number, lastNotice)
            }
        }
    }
}
