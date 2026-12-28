@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.otel.tap

import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.io.bytestring.ByteString
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.otel.LogRecord
import us.tractat.kuilt.otel.WarpLogRecordExporter
import us.tractat.kuilt.quilter.MonotonicMillis
import us.tractat.kuilt.quilter.QuilterConfig
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.test.FakeSeam
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The committed bytes of a [LogRecord] as a log tap sends it (#2557). `OtelRecordGoldenVectorTest`
 * in `:kuilt-otel` pins the same bytes in the store, and turns red on a new field.
 *
 * A `StampedLogRecord` never crosses a tap. The puller builds it from what it received, and it is
 * written only as a line of JSON, which `LogArtifactGoldenVectorTest` in `:kuilt-otel-tap-test` pins.
 *
 * ## Changing a vector on purpose
 *
 * A red vector is a decision about versions, never a constant to regenerate. Ask what a peer on the
 * last release does with the new bytes, and what this build does with that release's. If they can
 * no longer read each other, the wire needs a new version or the change needs another shape. Only
 * then write the new vector, and keep the old bytes in the test beside it: as a form this build
 * still reads, or as one it refuses.
 */
class LogTapGoldenVectorTest {

    private val log = LogRecord(
        recordId = ByteString(0x00, 0x17, 0x18, 0x7F, 0x80.toByte(), 0xFF.toByte(), 1, 2),
        severityNumber = 9,
        severityText = "INFO",
        body = "joined",
        attributes = linkedMapOf("logger" to "net", "seq" to "7"),
        timestampEpochNanos = 1_700_000_000_000_000_001,
        observedEpochNanos = 1_700_000_000_000_000_002,
        traceId = ByteString(ByteArray(16) { it.toByte() }),
        spanId = ByteString(ByteArray(8) { (0xF8 + it).toByte() }),
    )

    @Test
    fun aTappedRecordIsItsCommittedBytesBothWays() = assertAll(
        { assertEquals(LOG, TapCbor.encodeToByteArray(LogRecord.serializer(), log).toHexString()) },
        { assertEquals(log, TapCbor.decodeFromByteArray(LogRecord.serializer(), LOG.hexToByteArray())) },
    )

    @Test
    fun aHostSendsTheCommittedBytes() = runTest(UnconfinedTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val exporter = WarpLogRecordExporter(ReplicaId("phone"), InMemoryDurableStore())
        exporter.export(log)
        val seam = FakeSeam(selfId = PeerId("phone"))
        val host = LogTapHost(
            rawSeam = seam,
            exporter = exporter,
            parentScope = backgroundScope,
            config = LogTapConfig(quilterConfig = QuilterConfig(expectVirtualTime = true)),
            admission = LogTapAdmission.Open,
            clock = MonotonicMillis { testScheduler.currentTime },
            random = Random(1),
        )
        seam.addPeer(PeerId("laptop"))
        testScheduler.runCurrent()
        val frames = seam.broadcasts + seam.directed.map { it.second }
        assertTrue(frames.any { LOG in it.toHexString() }, "one of ${frames.size} frames must carry the record")
        host.close()
    }

    private companion object {
        const val LOG =
            "bf687265636f72644964480017187f80ff01026e73657665726974794e756d626572096c7365766572697479546578746449" +
            "4e464f64626f6479666a6f696e65646a61747472696275746573bf666c6f67676572636e6574637365716137ff7374696d65" +
            "7374616d7045706f63684e616e6f731b17979cfe362a0001726f6273657276656445706f63684e616e6f731b17979cfe362a" +
            "0002677472616365496450000102030405060708090a0b0c0d0e0f667370616e496448f8f9fafbfcfdfeffff"
    }
}
