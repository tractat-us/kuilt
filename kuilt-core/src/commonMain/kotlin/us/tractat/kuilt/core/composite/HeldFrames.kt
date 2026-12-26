package us.tractat.kuilt.core.composite

/**
 * Frames of one [FarRun] that wait for an earlier one, in order of number. Guarded by the seam's lock.
 *
 * They mostly come in order, so a new one goes at the end. One that does not costs a move of up to half the line.
 */
internal class HeldFrames {
    private class Held(val number: Long, val payload: ByteArray)

    private val line = ArrayDeque<Held>()

    val size: Int get() = line.size

    /** What they count for: each payload and [OVERHEAD]. */
    var bytes = 0L
        private set

    /** The lowest number held, or `null` if there is none. */
    val next: Long? get() = line.firstOrNull()?.number

    /** The lowest few numbers, for a report. */
    fun numbers(): String = line.take(20).joinToString(prefix = "[", postfix = if (size > 20) ", … $size]" else "]") { it.number.toString() }

    /** A second copy of a frame changes nothing. */
    fun add(number: Long, payload: ByteArray) {
        val at = if (line.isEmpty() || number > line.last().number) line.size else -line.binarySearchBy(number) { it.number } - 1
        if (at < 0) return
        line.add(at, Held(number, payload))
        bytes += costOf(payload)
    }

    fun removeFirst(): ByteArray = line.removeFirst().payload.also { bytes -= costOf(it) }

    companion object {
        /** So that empty payloads cannot fill the memory. It is more than an entry takes on a 64-bit JVM. */
        const val OVERHEAD: Int = 64

        fun costOf(payload: ByteArray): Long = payload.size.toLong() + OVERHEAD
    }
}
