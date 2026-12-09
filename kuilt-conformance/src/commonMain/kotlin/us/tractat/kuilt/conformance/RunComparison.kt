package us.tractat.kuilt.conformance

/**
 * The comparison behind [SharedRuns] and [TwoWorldComparison]: the [SHARED_RUN_BYTES]-byte runs of
 * [a] that [b] also holds, that [framing] does not, and that have at least [ownBytes] bytes no run of
 * [framing] covers. [framing] is a set of runs as [runAt] packs them; the two callers differ only in
 * how they build it.
 *
 * A byte of [a] is framing when some run of [a] covering it is in [framing]. Framing is judged byte by
 * byte, and a run that is mostly framing is let through, because a run can straddle the edge of a
 * random field: two random hex ids that end in the same character, followed by the same seven bytes
 * of field name, make a run that nothing explains. [SharedRuns] has the measurements behind
 * [SHARED_RUN_OWN_BYTES].
 */
internal class RunComparison(
    /** The shared runs, coalesced into the stretches of [a] they cover, in [a]'s order. */
    val spans: List<SharedSpan>,
    /** How many runs of [a] were examined. */
    val compared: Int,
    /** The distinct runs [a] holds. */
    val runsA: Int,
    /** The distinct runs [b] holds. */
    val runsB: Int,
    /** The distinct runs [a] and [b] share that are framing too. */
    val commonToAll: Int,
    /** The offsets of [a] whose run [b] holds and framing does not, but which are mostly framing. */
    val straddling: Int,
) {
    companion object {
        fun of(a: List<ByteArray>, b: List<ByteArray>, framing: Set<Long>, ownBytes: Int = SHARED_RUN_OWN_BYTES): RunComparison {
            val inA = firstPlaces(a)
            val inB = firstPlaces(b)
            val spans = mutableListOf<SharedSpan>()
            var compared = 0
            var straddling = 0
            a.forEachIndexed { frame, bytes ->
                val isFraming = BooleanArray(bytes.size)
                for (offset in 0..bytes.size - SHARED_RUN_BYTES) {
                    if (bytes.runAt(offset) in framing) isFraming.fill(true, offset, offset + SHARED_RUN_BYTES)
                }
                var start = -1
                var end = -1
                for (offset in 0..bytes.size - SHARED_RUN_BYTES) {
                    compared++
                    val run = bytes.runAt(offset)
                    if (run !in inB || run in framing) continue
                    if ((offset until offset + SHARED_RUN_BYTES).count { !isFraming[it] } < ownBytes) {
                        straddling++
                        continue
                    }
                    if (start >= 0 && offset <= end) {
                        end = offset + SHARED_RUN_BYTES
                    } else {
                        if (start >= 0) spans += span(bytes, frame, start, end, inB)
                        start = offset
                        end = offset + SHARED_RUN_BYTES
                    }
                }
                if (start >= 0) spans += span(bytes, frame, start, end, inB)
            }
            val commonToAll = inA.keys.count { it in inB && it in framing }
            return RunComparison(spans, compared, inA.size, inB.size, commonToAll, straddling)
        }

        /** Every distinct run in [frames]. */
        fun runsOf(frames: List<ByteArray>): Set<Long> = firstPlaces(frames).keys

        private fun span(bytes: ByteArray, frame: Int, start: Int, end: Int, inB: Map<Long, Place>): SharedSpan {
            val inBAt = inB.getValue(bytes.runAt(start))
            return SharedSpan(bytes.copyOfRange(start, end), frame, start, inBAt.frame, inBAt.offset)
        }

        /** Every distinct run in [frames], with where it first appears. */
        private fun firstPlaces(frames: List<ByteArray>): Map<Long, Place> {
            val places = HashMap<Long, Place>()
            frames.forEachIndexed { frame, bytes ->
                for (offset in 0..bytes.size - SHARED_RUN_BYTES) places.getOrPut(bytes.runAt(offset)) { Place(frame, offset) }
            }
            return places
        }

        private fun ByteArray.runAt(offset: Int): Long {
            var run = 0L
            for (i in 0 until SHARED_RUN_BYTES) run = (run shl 8) or (this[offset + i].toLong() and 0xff)
            return run
        }
    }

    /** Where a run first appears: frame [frame] of a capture, at byte [offset]. */
    private class Place(val frame: Int, val offset: Int)
}

/** A stretch of one capture, [bytes], that a run of another also holds: where it sits in each. */
internal class SharedSpan(val bytes: ByteArray, val frameInA: Int, val offsetInA: Int, val frameInB: Int, val offsetInB: Int)

/** [bytes] as text, with every byte outside printable ASCII shown as a dot. */
internal fun printable(bytes: ByteArray): String =
    bytes.joinToString("") { byte -> byte.toInt().let { if (it in 0x20..0x7e) it.toChar().toString() else "." } }
