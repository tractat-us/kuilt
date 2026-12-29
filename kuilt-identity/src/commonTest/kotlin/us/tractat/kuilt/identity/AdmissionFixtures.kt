@file:OptIn(IdentityInternalApi::class)

package us.tractat.kuilt.identity

import us.tractat.kuilt.test.assertAll
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

// wire vectors: the run and the signature in the statements of a host
/** A run of sixteen bytes, each visible in a vector. */
internal const val RUN_HEX: String = "101112131415161718191a1b1c1d1e1f"

/** The seventh admission of [RUN_HEX]. */
internal val ADMISSION: AdmissionId = AdmissionId(HostRun(RUN_HEX.hexToByteArray()), 7)

/** A second key, syntactically good, that signs nothing here. */
internal const val OTHER_POINT_HEX: String = "02bb5e9f71cd43e4452723479973d0326f901ed963fee59f419bba6cd8649ffb17"

/** A signer list of one: [GENERATOR_KEY]'s [PLACEHOLDER_SIGNATURE], as P-256. Written out, never derived. */
internal val SOLE_SIGNER_HEX: String = "0001" + GENERATOR_COMPRESSED_HEX + "01" + "0040" + "5a".repeat(64)
// end of wire vectors

/** This, with its one [old] replaced by [new]. Throws when there is not exactly one, so no row tests the control twice. */
internal fun String.swap(old: String, new: String): String {
    check(split(old).size == 2) { "\"$old\" is in the vector ${split(old).size - 1} times, not once" }
    return replace(old, new)
}

/**
 * Asserts that the signature on [wire] covers each field in [changes]: with that field replaced, [verdict]
 * reads the statement (it is not `null`, so a refusal of the form is not taken for the signature's) and finds
 * it not signed. The control is [wire] itself, which is.
 */
internal suspend fun assertEachChangeUnsigns(
    wire: ByteArray,
    tag: String,
    version: Int,
    fieldCount: Int,
    changes: Map<Int, ByteArray>,
    verdict: suspend (ByteArray) -> Boolean?,
) {
    val end = assertNotNull(Layout.prefixLength(wire, fieldCount))
    val fields = assertNotNull(Layout.decode(wire.copyOfRange(0, end), tag, version, fieldCount))
    val signers = wire.copyOfRange(end, wire.size)
    val control = verdict(wire)
    val verdicts = changes.map { (index, change) ->
        index to verdict(Layout.encode(tag, version, fields.withField(index, change)) + signers)
    }
    assertAll(
        { assertEquals(true, control, "the control: untouched, it verifies") },
        *verdicts.map { (index, answer) -> { assertEquals(false, answer, "field $index changed: null is unreadable, true is unsigned") } }.toTypedArray(),
    )
}
