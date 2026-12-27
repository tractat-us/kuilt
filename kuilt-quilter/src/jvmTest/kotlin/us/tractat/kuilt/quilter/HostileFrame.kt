package us.tractat.kuilt.quilter

import us.tractat.kuilt.test.assertAll
import kotlin.test.assertTrue

/**
 * CBOR for a sealed type's value whose type name nobody has: [HOSTILE_TYPE_NAME], 200 KB with a line break in it. The
 * decoder quotes the name when it refuses it, so its message is as long as the peer likes (#4628).
 */
internal fun hostileTypeNameFrame(): ByteArray {
    val name = HOSTILE_TYPE_NAME.encodeToByteArray()
    val length = ByteArray(4) { (name.size ushr (24 - 8 * it)).toByte() }
    return byteArrayOf(0x9F.toByte(), 0x7A) + length + name + byteArrayOf(0xBF.toByte(), -1, -1) // [_ name, {_ }]
}

internal const val HOSTILE_NAME_START: String = "nobody.has.this"

internal val HOSTILE_TYPE_NAME: String = "$HOSTILE_NAME_START\nERROR forged line " + "x".repeat(200_000)

/** Fails unless [line] quotes the start of the hostile name, which proves the frame got that far, and stays one short line. */
internal fun assertShortAndOnOneLine(line: String) = assertAll(
    { assertTrue(HOSTILE_NAME_START in line, "the rig: the refusal quotes the peer's type name: ${line.take(300)}") },
    { assertTrue(line.length < 1_000, "the line is ${line.length} characters long") },
    { assertTrue(line.none { it.isISOControl() }, "the line holds a control character: ${line.take(300)}") },
)
