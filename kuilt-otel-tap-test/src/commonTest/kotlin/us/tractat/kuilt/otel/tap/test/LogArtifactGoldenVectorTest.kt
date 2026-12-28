@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package us.tractat.kuilt.otel.tap.test

import kotlinx.io.bytestring.ByteString
import kotlinx.serialization.descriptors.elementNames
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.crdt.RgaId
import us.tractat.kuilt.otel.LogRecord
import us.tractat.kuilt.otel.tap.StampedLogRecord
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The committed text of a [StampedLogRecord] (#2557), which kuilt writes only as a line of a saved
 * log artifact. A collector may read lines from devices on several builds.
 *
 * A byte field of the record is a list of signed numbers here. `OtelRecordGoldenVectorTest` in
 * `:kuilt-otel` turns red on a new [LogRecord] field.
 *
 * ## Changing a vector on purpose
 *
 * A red vector is a decision about versions, never a constant to regenerate. Ask what a build of
 * the last release does with the new bytes, and what this one does with that release's. If they can
 * no longer read each other, the format needs a new version or the change needs another shape. Only
 * then write the new vector, and keep the old bytes in the test beside it: as a form this build
 * still reads, or as one it refuses.
 */
class LogArtifactGoldenVectorTest {

    private val stamped = StampedLogRecord(
        rgaId = RgaId(lamport = 300, replicaId = ReplicaId("phone"), seq = 7),
        record = LogRecord(
            recordId = ByteString(0x00, 0x17, 0x18, 0x7F, 0x80.toByte(), 0xFF.toByte(), 1, 2),
            severityNumber = 9,
            severityText = "INFO",
            body = "joined",
            attributes = linkedMapOf("logger" to "net", "seq" to "7"),
            timestampEpochNanos = 1_700_000_000_000_000_001,
            observedEpochNanos = 1_700_000_000_000_000_002,
            traceId = ByteString(ByteArray(16) { it.toByte() }),
            spanId = ByteString(ByteArray(8) { (0xF8 + it).toByte() }),
        ),
    )

    private val short = StampedLogRecord(stamped.rgaId, LogRecord(recordId = stamped.record.recordId))

    @Test
    fun aStampedRecordIsItsCommittedLineBothWays() = assertAll(
        { assertEquals(listOf(LINE, SHORT_LINE), stampedLogArtifactLines(listOf(stamped, short)).toList()) },
        { assertEquals(listOf(stamped, short), parseStampedLogArtifactLines(sequenceOf(LINE, SHORT_LINE))) },
    )

    /** Neither type has a field with a default today. One added later would leave the lines alone, so its name is pinned. */
    @Test
    fun theStampHasTheCommittedFields() = assertAll(
        { assertEquals(listOf("rgaId", "record"), StampedLogRecord.serializer().descriptor.elementNames.toList()) },
        { assertEquals(listOf("lamport", "replicaId", "seq"), RgaId.serializer().descriptor.elementNames.toList()) },
    )

    private companion object {
        const val STAMP = """{"rgaId":{"lamport":300,"replicaId":"phone","seq":7},"record":"""
        const val SHORT_LINE = STAMP + """{"recordId":[0,23,24,127,-128,-1,1,2]}}"""
        const val LINE = STAMP +
            """{"recordId":[0,23,24,127,-128,-1,1,2],"severityNumber":9,"severityText":"INFO","body":"joined",""" +
            """"attributes":{"logger":"net","seq":"7"},"timestampEpochNanos":1700000000000000001,""" +
            """"observedEpochNanos":1700000000000000002,"traceId":[0,1,2,3,4,5,6,7,8,9,10,11,12,13,14,15],""" +
            """"spanId":[-8,-7,-6,-5,-4,-3,-2,-1]}}"""
    }
}
