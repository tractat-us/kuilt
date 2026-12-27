package us.tractat.kuilt.otel.logging

import io.github.oshai.kotlinlogging.KLoggingEvent
import io.github.oshai.kotlinlogging.KotlinLoggingConfiguration
import io.github.oshai.kotlinlogging.Level
import kotlinx.cinterop.ExperimentalForeignApi
import platform.OSLog.OSLogEntryLog
import platform.OSLog.OSLogEntryLogLevel
import platform.OSLog.OSLogStore
import platform.OSLog.OSLogStoreCurrentProcessIdentifier
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Reads lines back out of the unified log to see which `os_log` type each one was written with.
 *
 * The type decides whether a line can still be read later: Apple keeps `OS_LOG_TYPE_INFO` in a memory
 * ring and evicts it, and stores `OS_LOG_TYPE_DEFAULT` (which `OSLogStore` calls *notice*) on disk (#2450).
 *
 * The store is opened for the current process only, so the test reads nothing but its own lines.
 */
@OptIn(ExperimentalForeignApi::class)
class OSLogLevelReadBackTest {

    private val previousSubsystem = KotlinLoggingConfiguration.subsystem.value

    @BeforeTest fun useOwnSubsystem() { KotlinLoggingConfiguration.subsystem.value = SUBSYSTEM }

    @AfterTest fun restoreSubsystem() { KotlinLoggingConfiguration.subsystem.value = previousSubsystem }

    @Test
    fun infoIsWrittenWithTheTypeThatPersists() {
        val levels = levelsWrittenBy(OSLogAppender())
        assertAll(
            { assertEquals(OSLogEntryLogLevel.OSLogEntryLogLevelNotice, levels[Level.INFO], "INFO") },
            { assertEquals(OSLogEntryLogLevel.OSLogEntryLogLevelNotice, levels[Level.WARN], "WARN") },
            { assertEquals(OSLogEntryLogLevel.OSLogEntryLogLevelError, levels[Level.ERROR], "ERROR") },
        )
    }

    @Test
    fun theMappingIsTheCallersToReplace() {
        val levels = levelsWrittenBy(OSLogAppender { if (it == Level.INFO) OSLogType.INFO else null })
        assertEquals(mapOf(Level.INFO to OSLogEntryLogLevel.OSLogEntryLogLevelInfo), levels)
    }

    /** Logs one line per level through [appender], then looks each up; a level it did not write is absent. */
    private fun levelsWrittenBy(appender: OSLogAppender): Map<Level, OSLogEntryLogLevel> {
        val sent = listOf(Level.INFO, Level.WARN, Level.ERROR)
        val run = Random.nextLong().toString()
        sent.forEach { appender.log(event(it, run)) }
        val written = ownEntries()
        return sent.mapNotNull { level ->
            written.lastOrNull { messageFor(level, run) in it.composedMessage }?.let { level to it.level }
        }.toMap()
    }

    private fun ownEntries(): List<OSLogEntryLog> {
        val store = checkNotNull(OSLogStore.storeWithScope(OSLogStoreCurrentProcessIdentifier, error = null))
        val entries = checkNotNull(store.entriesEnumeratorAndReturnError(null))
        return generateSequence { entries.nextObject() }
            .filterIsInstance<OSLogEntryLog>()
            .filter { it.subsystem == SUBSYSTEM }
            .toList()
    }

    private fun messageFor(level: Level, run: String) = "read-back probe $run ${level.name}"

    private fun event(level: Level, run: String) = KLoggingEvent(
        level = level,
        marker = null,
        loggerName = "com.example.OsLog",
        message = messageFor(level, run),
        cause = null,
        payload = null,
        timestamp = 0L,
    )

    private companion object {
        const val SUBSYSTEM = "us.tractat.kuilt.test.oslog-read-back"
    }
}
