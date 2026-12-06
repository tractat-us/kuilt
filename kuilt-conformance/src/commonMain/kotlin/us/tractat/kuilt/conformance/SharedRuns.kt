package us.tractat.kuilt.conformance

/** The app frame every member sends in [RoomConformanceSuite.twoPersonasOnOneDeviceSendNothingInCommon]. */
internal val TWO_PERSONA_APP_FRAME: ByteArray = "one app frame, the same from every member".encodeToByteArray()

/** How long a run two captures share must be before it counts: nothing that names a device is shorter. */
internal const val SHARED_RUN_BYTES: Int = 8

/**
 * What two captures, [a] and [b], have in common that a third, [control], does not.
 *
 * A byte of [a] is **framing** when some [SHARED_RUN_BYTES]-byte run of [a] that covers it also
 * appears somewhere in [control]. A **shared run** is a run of [a], at any offset, that appears in [b]
 * and covers no framing byte at all. Framing is judged byte by byte rather than run by run because a
 * run can straddle the edge of a random field: two random hex ids that end in the same character, one
 * time in sixteen, followed by the same seven bytes of field name, make a run that neither the control
 * nor any identifier explains. Judged run by run, that red one run in eight on the reference rig.
 * A shared identifier of eight bytes or more still reds, since the control never sends its bytes;
 * at most the odd byte at each edge is lost to framing, by the same chance.
 *
 * [spans] coalesces the shared runs into the stretches of [a] they cover, in [a]'s order, each named
 * with where it sits in [a] and where its first run sits in [b]. [compared] counts the runs of [a]
 * examined; [runsA], [runsB] and [runsControl] the distinct runs each capture holds; [commonToAll] the
 * distinct runs [a] and [b] share that [control] holds too; and [straddling] the offsets of [a] whose run
 * [b] holds and [control] does not, but which cover framing, which is what the byte-by-byte judgement
 * set aside.
 */
internal class SharedRuns(
    val spans: List<String>,
    val compared: Int,
    val runsA: Int,
    val runsB: Int,
    val runsControl: Int,
    val commonToAll: Int,
    val straddling: Int,
) {
    /** The counts, for a message: how much was compared, and how much of it was framing. */
    fun counts(): String =
        "$compared $SHARED_RUN_BYTES-byte runs of A compared; distinct runs: A $runsA, B $runsB, unrelated $runsControl; " +
            "$commonToAll shared by A and B were also sent by the unrelated device, and $straddling more cover its framing"

    companion object {
        fun of(a: List<ByteArray>, b: List<ByteArray>, control: List<ByteArray>): SharedRuns {
            val inA = firstPlaces(a)
            val inB = firstPlaces(b)
            val inControl = firstPlaces(control)
            val spans = mutableListOf<String>()
            var compared = 0
            var straddling = 0
            a.forEachIndexed { frame, bytes ->
                val framing = BooleanArray(bytes.size)
                for (offset in 0..bytes.size - SHARED_RUN_BYTES) {
                    if (bytes.runAt(offset) in inControl) framing.fill(true, offset, offset + SHARED_RUN_BYTES)
                }
                var start = -1
                var end = -1
                for (offset in 0..bytes.size - SHARED_RUN_BYTES) {
                    compared++
                    val run = bytes.runAt(offset)
                    if (run !in inB || run in inControl) continue
                    if ((offset until offset + SHARED_RUN_BYTES).any { framing[it] }) {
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
            val commonToAll = inA.keys.count { it in inB && it in inControl }
            return SharedRuns(spans, compared, inA.size, inB.size, inControl.size, commonToAll, straddling)
        }

        private fun span(bytes: ByteArray, frame: Int, start: Int, end: Int, inB: Map<Long, Place>): String {
            val run = bytes.copyOfRange(start, end)
            val inBAt = inB.getValue(bytes.runAt(start))
            return "  ${run.size} bytes at A frame $frame offset $start (in B frame ${inBAt.frame} offset ${inBAt.offset}): " +
                "hex ${run.toHexString()} text \"${run.printable()}\""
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

        private fun ByteArray.printable(): String =
            joinToString("") { byte -> byte.toInt().let { if (it in 0x20..0x7e) it.toChar().toString() else "." } }
    }

    /** Where a run first appears: frame [frame] of a capture, at byte [offset]. */
    private class Place(val frame: Int, val offset: Int)
}

/** How much each role sent, for a message: a capture that came back short explains a pass by absence. */
internal fun captureSizes(a: List<ByteArray>, b: List<ByteArray>, control: List<ByteArray>): String =
    "A sent ${a.size} frames (${a.sumOf { it.size }} bytes), B ${b.size} (${b.sumOf { it.size }} bytes), " +
        "the unrelated device ${control.size} (${control.sumOf { it.size }} bytes)"
