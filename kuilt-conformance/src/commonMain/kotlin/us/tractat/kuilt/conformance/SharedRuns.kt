package us.tractat.kuilt.conformance

/** The app frame every member sends in [RoomConformanceSuite.twoPersonasOnOneDeviceSendNothingInCommon]. */
internal val TWO_PERSONA_APP_FRAME: ByteArray = "one app frame, the same from every member".encodeToByteArray()

/**
 * The window the comparison slides over two captures. A shared value shorter than this is seen only
 * when it sits beside framing both captures send, so the window fills with bytes they share.
 */
internal const val SHARED_RUN_BYTES: Int = 8

/**
 * How many bytes of a shared run must be the capture's own, not framing, for the run to count.
 *
 * Measured on the reference rig over 60 runs, with values of 2 to 8 bytes planted at the edge of a
 * field and in its interior: at 0 or 1 own byte, 16 of 60 clean runs red, on two random hex ids that
 * end in the same character beside a field name; at 2 and above, none did. At 4, every planted edge
 * value of 4, 6 or 8 bytes reds (60 of 60 each), a 3-byte one reds 5 times in 60 and a 2-byte one
 * never. Chance alone makes a false red here only when two random ids agree on 4 characters at an edge,
 * about once in 65,536 per edge for hex; at 2 that is once in 256, which a CI run would meet.
 */
internal const val SHARED_RUN_OWN_BYTES: Int = 4

/**
 * What two captures, [a] and [b], have in common that a third, [control], does not.
 *
 * A byte of [a] is **framing** when some [SHARED_RUN_BYTES]-byte run of [a] that covers it also
 * appears somewhere in [control]. A **shared run** is a run of [a], at any offset, that appears in [b],
 * does not appear in [control], and has at least [SHARED_RUN_OWN_BYTES] bytes that are not framing. Framing is
 * judged byte by byte, and a run that is mostly framing is let through, because a run can straddle the
 * edge of a random field: two random hex ids that end in the same character, one time in sixteen,
 * followed by the same seven bytes of field name, make a run that neither the control nor any
 * identifier explains.
 *
 * **What this cannot see.** A value [a] and [b] share is caught only when some
 * [SHARED_RUN_BYTES]-byte run holds it whole together with bytes both captures share, and at least
 * [SHARED_RUN_OWN_BYTES] of that run's bytes are not framing. So it misses:
 *  - a shared value shorter than [SHARED_RUN_BYTES] inside a field, between bytes that differ: no
 *    window holds it whole with shared bytes around it (planted 4 and 6 bytes deep in a device id,
 *    caught 0 and 1 times in 60);
 *  - a shared value shorter than [SHARED_RUN_OWN_BYTES] beside framing (2 bytes: 0 of 60; 3 bytes: 5 of 60);
 *  - the bytes at either edge of a longer shared value that the control also sends by chance.
 * A shared value of [SHARED_RUN_BYTES] bytes or more is seen unless the control happens to send most
 * of it, since one window lies wholly inside it: planted 8 bytes at an edge or inside a field, 60 of 60.
 *
 * [spans] coalesces the shared runs into the stretches of [a] they cover, in [a]'s order, each named
 * with where it sits in [a] and where its first run sits in [b]. [compared] counts the runs of [a]
 * examined; [runsA], [runsB] and [runsControl] the distinct runs each capture holds; [commonToAll] the
 * distinct runs [a] and [b] share that [control] holds too; and [straddling] the offsets of [a] whose run
 * [b] holds and [control] does not, but which are mostly framing, which is what the comparison set aside.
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
            "$commonToAll shared by A and B were also sent by the unrelated device, and $straddling more are mostly its framing"

    companion object {
        fun of(a: List<ByteArray>, b: List<ByteArray>, control: List<ByteArray>, ownBytes: Int = SHARED_RUN_OWN_BYTES): SharedRuns {
            val inControl = RunComparison.runsOf(control)
            val compared = RunComparison.of(a, b, inControl, ownBytes)
            return SharedRuns(
                compared.spans.map(::describe),
                compared.compared,
                compared.runsA,
                compared.runsB,
                inControl.size,
                compared.commonToAll,
                compared.straddling,
            )
        }

        private fun describe(span: SharedSpan): String =
            "  ${span.bytes.size} bytes at A frame ${span.frameInA} offset ${span.offsetInA} (in B frame ${span.frameInB} offset ${span.offsetInB}): " +
                "hex ${span.bytes.toHexString()} text \"${printable(span.bytes)}\""
    }
}

/** How much each role sent, for a message: a capture that came back short explains a pass by absence. */
internal fun captureSizes(a: List<ByteArray>, b: List<ByteArray>, control: List<ByteArray>): String =
    "A sent ${a.size} frames (${a.sumOf { it.size }} bytes), B ${b.size} (${b.sumOf { it.size }} bytes), " +
        "the unrelated device ${control.size} (${control.sumOf { it.size }} bytes)"
