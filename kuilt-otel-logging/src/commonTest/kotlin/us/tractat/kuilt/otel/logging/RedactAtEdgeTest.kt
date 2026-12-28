package us.tractat.kuilt.otel.logging

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.otel.LogRecord
import us.tractat.kuilt.otel.WarpLogRecordExporter
import us.tractat.kuilt.store.InMemoryDurableStore
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.time.Clock
import kotlin.time.Instant

private const val SECRET = "k3y-0f-the-device"

/**
 * [CaptureConfig.redact] runs over every piece of text a record keeps, before the event is queued
 * (#3152). The logback and log4j2 edges have the same test beside their own appenders.
 */
class RedactAtEdgeTest {

    private val clock = object : Clock {
        override fun now(): Instant = Instant.fromEpochSeconds(1)
    }
    private val scrub: (String) -> String = { it.replace(SECRET, "***") }

    @Test
    fun aLineLoggedThroughKotlinLoggingIsScrubbedEverywhere() = runTest {
        val config = CaptureConfig(
            attributeMapper = { event -> defaultAttributeMapper(event) + ("mapped" to "app $SECRET") },
            redact = scrub,
        )

        val record = captured(config) {
            withLogContext("scoped" to "session $SECRET") {
                KotlinLogging.logger("com.example.Host").atWarn {
                    message = "join at http://host/?k=$SECRET"
                    cause = IllegalStateException("cannot dial http://host/?k=$SECRET")
                    payload = mapOf("url" to "http://host/?k=$SECRET")
                }
            }
        }

        assertAll(
            { assertEquals("join at http://host/?k=***", record.body) },
            { assertEquals("cannot dial http://host/?k=***", record.attributes[EXCEPTION_MESSAGE_ATTRIBUTE]) },
            { assertEquals("http://host/?k=***", record.attributes["url"]) },
            { assertEquals("app ***", record.attributes["mapped"], "what the mapper added") },
            { assertEquals("session ***", record.attributes["scoped"], "what withLogContext added") },
            { assertEquals("com.example.Host", record.attributes[LOGGER_NAME_ATTRIBUTE]) },
        )
    }

    /**
     * An `Error`, because that is what a runaway regular expression throws (`StackOverflowError` on the
     * JVM), and a `catch (Exception)` would let it into the application's `log()` call.
     */
    @Test
    fun aHookThatThrowsLosesTheTextButNotTheLineOrTheCaller() = runTest {
        val config = CaptureConfig(
            redact = { text -> if (SECRET in text) throw Error("choked on $text") else text },
        )

        val record = captured(config) {
            KotlinLogging.logger("com.example.Host").atError {
                message = "join at $SECRET"
                payload = mapOf("url" to "http://host/?k=$SECRET", "attempt" to "3")
            }
        }

        assertAll(
            { assertEquals(REDACTION_FAILED, record.body) },
            { assertEquals(REDACTION_FAILED, record.attributes["url"]) },
            { assertEquals("3", record.attributes["attempt"], "text the hook accepted is kept") },
            { assertEquals("ERROR", record.severityText) },
        )
    }

    /** The queue can hold an event for minutes, so what waits in it must already be scrubbed. */
    @Test
    fun theQueuedEventHoldsNoUnscrubbedText() {
        val exporter = WarpLogRecordExporter(ReplicaId("device-1"), InMemoryDurableStore())
        val capture = LogCapture(exporter, CaptureConfig(redact = scrub), clock, Random(1))

        val queued = capture.resolveAtEdge(
            NormalizedLogEvent(LogLevel.INFO, "com.example.Host", "join $SECRET", mapOf("url" to "u $SECRET")),
        )

        assertNotNull(queued)
        assertFalse(SECRET in "${queued.event} ${queued.resolvedAttributes}", "queued: ${queued.event}")
    }

    @Test
    fun aLineWithNoMessageStaysWithoutOne() = runTest {
        val record = captured(CaptureConfig(redact = { "scrubbed" })) {
            KotlinLogging.logger("com.example.Host").atInfo { payload = mapOf("attempt" to 3) }
        }

        assertAll(
            { assertEquals(null, record.body) },
            { assertEquals("scrubbed", record.attributes["attempt"]) },
        )
    }

    @Test
    fun withNoHookTheLineIsKeptAsLogged() = runTest {
        val record = captured(CaptureConfig()) {
            KotlinLogging.logger("com.example.Host").atInfo {
                message = "join $SECRET"
                payload = mapOf("url" to "u $SECRET")
            }
        }

        assertAll(
            { assertEquals("join $SECRET", record.body) },
            { assertEquals("u $SECRET", record.attributes["url"]) },
        )
    }

    private suspend fun TestScope.captured(config: CaptureConfig, log: suspend () -> Unit): LogRecord {
        val exporter = WarpLogRecordExporter(ReplicaId("device-1"), InMemoryDurableStore())
        return installLogCapture(exporter, config, clock, Random(1), backgroundScope).use {
            log()
            testScheduler.runCurrent()
            exporter.snapshot().toList().single()
        }
    }
}
