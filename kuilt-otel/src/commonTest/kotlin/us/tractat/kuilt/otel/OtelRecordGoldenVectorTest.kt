@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package us.tractat.kuilt.otel

import kotlinx.coroutines.test.runTest
import kotlinx.io.bytestring.ByteString
import kotlinx.serialization.KSerializer
import kotlinx.serialization.cbor.Cbor
import kotlinx.serialization.descriptors.elementNames
import us.tractat.kuilt.crdt.Dot
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.store.StoreKey
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

/**
 * The committed bytes of a [LogRecord] and a [SpanRecord] (#2557), in the `Cbor` both exporters
 * store them with. A log tap sends a [LogRecord] in the same form, which `:kuilt-otel-tap` pins.
 * No kuilt module sends a [SpanRecord] as CBOR: these are the bytes an older build left on disk.
 *
 * The exporters keep their `Cbor` private. [theExportersStoreTheCommittedBytes] reads what they
 * wrote to a store, so a new codec there shows.
 *
 * ## Changing a vector on purpose
 *
 * A red vector is a decision about versions, never a constant to regenerate. Ask what a build of
 * the last release does with the new bytes, and what this one does with that release's. If they can
 * no longer read each other, the format needs a new version or the change needs another shape. Only
 * then write the new vector, and keep the old bytes in the test beside it: as a form this build
 * still reads, or as one it refuses.
 */
class OtelRecordGoldenVectorTest {

    private val cbor = Cbor { alwaysUseByteString = true }

    private val traceId = ByteString(ByteArray(16) { it.toByte() })
    private val spanId = ByteString(ByteArray(8) { (0xF8 + it).toByte() })
    private val parentSpanId = ByteString(ByteArray(8) { it.toByte() })

    private val log = LogRecord(
        recordId = ByteString(0x00, 0x17, 0x18, 0x7F, 0x80.toByte(), 0xFF.toByte(), 1, 2),
        severityNumber = 9,
        severityText = "INFO",
        body = "joined",
        attributes = linkedMapOf("logger" to "net", "seq" to "7"),
        timestampEpochNanos = 1_700_000_000_000_000_001,
        observedEpochNanos = 1_700_000_000_000_000_002,
        traceId = traceId,
        spanId = spanId,
    )

    private val span = SpanRecord(
        traceId = traceId,
        spanId = spanId,
        parentSpanId = parentSpanId,
        name = "dial",
        kind = SpanKind.CLIENT,
        startEpochNanos = 1_700_000_000_000_000_001,
        endEpochNanos = 1_700_000_000_000_000_002,
        attributes = linkedMapOf("logger" to "net", "seq" to "7"),
        status = SpanStatus.Error("refused"),
        causalStamp = CausalStamp(
            dot = Dot(ReplicaId("phone"), 24),
            predecessors = linkedSetOf(Dot(ReplicaId("phone"), 23), Dot(ReplicaId("laptop"), 300)),
        ),
    )

    /** A root span with every optional field at its default. */
    private val shortSpan = SpanRecord(
        traceId = traceId,
        spanId = spanId,
        parentSpanId = null,
        name = "tick",
        kind = SpanKind.INTERNAL,
        startEpochNanos = 1_700_000_000_000_000_001,
        endEpochNanos = 1_700_000_000_000_000_002,
    )

    @Test
    fun aLogRecordIsItsCommittedBytesBothWays() = assertAll(
        { assertBothWays(LOG, LogRecord.serializer(), log) },
        { assertBothWays(SHORT_LOG, LogRecord.serializer(), LogRecord(recordId = log.recordId)) },
        { assertEquals(emptyList(), fieldsLeftOut(LogRecord.serializer(), log), "a new field needs a vector") },
    )

    @Test
    fun aSpanRecordIsItsCommittedBytesBothWays() = assertAll(
        { assertBothWays(SPAN, SpanRecord.serializer(), span) },
        { assertBothWays(SHORT_SPAN, SpanRecord.serializer(), shortSpan) },
        { assertBothWays(OK_SPAN, SpanRecord.serializer(), shortSpan.copy(status = SpanStatus.Ok)) },
        { assertEquals(emptyList(), fieldsLeftOut(SpanRecord.serializer(), span), "a new field needs a vector") },
    )

    /** A kind is written as its name. `Unset` is the default status, so it is never written at all. */
    @Test
    fun theKindsAndStatusesAreTheCommittedNames() = assertAll(
        {
            assertEquals(
                listOf("INTERNAL", "SERVER", "CLIENT", "PRODUCER", "CONSUMER"),
                SpanKind.serializer().descriptor.elementNames.toList(),
            )
        },
        {
            assertEquals(
                setOf("Error", "Ok", "Unset").map { "us.tractat.kuilt.otel.SpanStatus.$it" }.toSet(),
                SpanStatus.serializer().descriptor.getElementDescriptor(1).elementNames.toSet(),
            )
        },
    )

    /**
     * Attributes and causal predecessors are written in their own order, so two equal records can
     * differ in bytes. Both read the same.
     */
    @Test
    fun equalRecordsAreWrittenInTheirOwnOrder() {
        val attributes = linkedMapOf("seq" to "7", "logger" to "net")
        val predecessors = linkedSetOf(Dot(ReplicaId("laptop"), 300), Dot(ReplicaId("phone"), 23))
        val otherLog = log.copy(attributes = attributes)
        val otherSpan = span.copy(attributes = attributes, causalStamp = span.causalStamp?.copy(predecessors = predecessors))
        assertAll(
            { assertEquals(log, otherLog) },
            { assertEquals(span, otherSpan) },
            { assertBothWays(LOG_OTHER_ORDER, LogRecord.serializer(), otherLog) },
            { assertBothWays(SPAN_OTHER_ORDER, SpanRecord.serializer(), otherSpan) },
        )
    }

    @Test
    fun theExportersStoreTheCommittedBytes() = runTest {
        val store = InMemoryDurableStore()
        WarpLogRecordExporter(ReplicaId("phone"), store).export(log)
        spanExporterWritingAs(ReplicaId("phone"), store).export(span)
        val logs = store.read(StoreKey("otel.logs.seg.0"))?.toHexString().orEmpty()
        val spans = store.read(StoreKey("otel.spans"))?.toHexString().orEmpty()
        assertAll(
            { assertContains(logs, LOG) },
            { assertContains(spans, SPAN) },
        )
    }

    private fun <T> assertBothWays(hex: String, serializer: KSerializer<T>, value: T) = assertAll(
        { assertEquals(hex, cbor.encodeToByteArray(serializer, value).toHexString(), "$value") },
        { assertEquals(value, cbor.decodeFromByteArray(serializer, hex.hexToByteArray())) },
    )

    private companion object {
        // wire vectors: the stored records
        const val LOG =
            "bf687265636f72644964480017187f80ff01026e73657665726974794e756d626572096c7365766572697479546578746449" +
            "4e464f64626f6479666a6f696e65646a61747472696275746573bf666c6f67676572636e6574637365716137ff7374696d65" +
            "7374616d7045706f63684e616e6f731b17979cfe362a0001726f6273657276656445706f63684e616e6f731b17979cfe362a" +
            "0002677472616365496450000102030405060708090a0b0c0d0e0f667370616e496448f8f9fafbfcfdfeffff"
        const val LOG_OTHER_ORDER =
            "bf687265636f72644964480017187f80ff01026e73657665726974794e756d626572096c7365766572697479546578746449" +
            "4e464f64626f6479666a6f696e65646a61747472696275746573bf637365716137666c6f67676572636e6574ff7374696d65" +
            "7374616d7045706f63684e616e6f731b17979cfe362a0001726f6273657276656445706f63684e616e6f731b17979cfe362a" +
            "0002677472616365496450000102030405060708090a0b0c0d0e0f667370616e496448f8f9fafbfcfdfeffff"
        const val SHORT_LOG = "bf687265636f72644964480017187f80ff0102ff"
        const val SPAN =
            "bf677472616365496450000102030405060708090a0b0c0d0e0f667370616e496448f8f9fafbfcfdfeff6c706172656e7453" +
            "70616e4964480001020304050607646e616d65646469616c646b696e6466434c49454e546f737461727445706f63684e616e" +
            "6f731b17979cfe362a00016d656e6445706f63684e616e6f731b17979cfe362a00026a61747472696275746573bf666c6f67" +
            "676572636e6574637365716137ff667374617475739f782675732e747261637461742e6b75696c742e6f74656c2e5370616e" +
            "5374617475732e4572726f72bf676d6573736167656772656675736564ffff6b63617573616c5374616d70bf63646f74bf67" +
            "7265706c6963616570686f6e65637365711818ff6c7072656465636573736f72739fbf677265706c6963616570686f6e6563" +
            "73657117ffbf677265706c696361666c6170746f706373657119012cffffffff"
        const val SPAN_OTHER_ORDER =
            "bf677472616365496450000102030405060708090a0b0c0d0e0f667370616e496448f8f9fafbfcfdfeff6c706172656e7453" +
            "70616e4964480001020304050607646e616d65646469616c646b696e6466434c49454e546f737461727445706f63684e616e" +
            "6f731b17979cfe362a00016d656e6445706f63684e616e6f731b17979cfe362a00026a61747472696275746573bf63736571" +
            "6137666c6f67676572636e6574ff667374617475739f782675732e747261637461742e6b75696c742e6f74656c2e5370616e" +
            "5374617475732e4572726f72bf676d6573736167656772656675736564ffff6b63617573616c5374616d70bf63646f74bf67" +
            "7265706c6963616570686f6e65637365711818ff6c7072656465636573736f72739fbf677265706c696361666c6170746f70" +
            "6373657119012cffbf677265706c6963616570686f6e656373657117ffffffff"
        const val SHORT_SPAN =
            "bf677472616365496450000102030405060708090a0b0c0d0e0f667370616e496448f8f9fafbfcfdfeff6c706172656e7453" +
            "70616e4964f6646e616d65647469636b646b696e6468494e5445524e414c6f737461727445706f63684e616e6f731b17979c" +
            "fe362a00016d656e6445706f63684e616e6f731b17979cfe362a0002ff"
        const val OK_SPAN =
            "bf677472616365496450000102030405060708090a0b0c0d0e0f667370616e496448f8f9fafbfcfdfeff6c706172656e7453" +
            "70616e4964f6646e616d65647469636b646b696e6468494e5445524e414c6f737461727445706f63684e616e6f731b17979c" +
            "fe362a00016d656e6445706f63684e616e6f731b17979cfe362a0002667374617475739f782375732e747261637461742e6b" +
            "75696c742e6f74656c2e5370616e5374617475732e4f6bbfffffff"
        // end of wire vectors
    }
}
