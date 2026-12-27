package us.tractat.kuilt.otel.logging

import io.github.oshai.kotlinlogging.KLoggingEvent
import io.github.oshai.kotlinlogging.Level
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The os_log appender must be immune to the printf-format-string crash class: a
 * raw `%` in a message must be written verbatim, never interpreted as a format
 * specifier. `OSLogAppender` passes the message as the `%{public}s` argument, so
 * emitting a `%`-bearing line must complete normally (no trap / crash) on a real
 * Apple target. What a line looks like once stored is checked on macOS only, by
 * `OSLogLevelReadBackTest`, so here the assertion is "it does not crash".
 */
class OSLogAppenderTest {

    private fun event(level: Level, message: String): KLoggingEvent = KLoggingEvent(
        level = level,
        marker = null,
        loggerName = "com.example.OsLog",
        message = message,
        cause = null,
        payload = null,
        timestamp = 0L,
    )

    /** `INFO` and above persist. `DEBUG` and `TRACE` must not, since that is what keeps the log small (#2450). */
    @Test
    fun onlyInfoAndAboveMapToATypeThatPersists() {
        assertEquals(
            mapOf(
                Level.TRACE to OSLogType.DEBUG,
                Level.DEBUG to OSLogType.DEBUG,
                Level.INFO to OSLogType.DEFAULT,
                Level.WARN to OSLogType.DEFAULT,
                Level.ERROR to OSLogType.ERROR,
                Level.OFF to null,
            ),
            Level.entries.associateWith(::defaultOSLogType),
        )
    }

    @Test
    fun percentBearingMessagesDoNotCrash() {
        val appender = OSLogAppender()
        assertAll(
            { appender.log(event(Level.TRACE, "trace 100% done")) },
            { appender.log(event(Level.DEBUG, "debug url=%20&q=%s")) },
            { appender.log(event(Level.INFO, "info %d %s %@ %%")) },
            { appender.log(event(Level.WARN, "warn 50% off")) },
            { appender.log(event(Level.ERROR, "error %n%n raw percents")) },
        )
    }
}
