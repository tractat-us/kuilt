package us.tractat.kuilt.otel.logging

import io.github.oshai.kotlinlogging.Appender
import io.github.oshai.kotlinlogging.KLoggingEvent
import io.github.oshai.kotlinlogging.KotlinLoggingConfiguration
import io.github.oshai.kotlinlogging.Level
import kotlinx.cinterop.ExperimentalForeignApi
import kuilt.oslog.kuilt_oslog_create
import kuilt.oslog.kuilt_oslog_debug
import kuilt.oslog.kuilt_oslog_default
import kuilt.oslog.kuilt_oslog_default_level
import kuilt.oslog.kuilt_oslog_error
import kuilt.oslog.kuilt_oslog_info

/**
 * An [Appender] that writes to the Apple unified logging system (`os_log`),
 * `%`-safe by construction.
 *
 * Each event is rendered to a string by the configured
 * [io.github.oshai.kotlinlogging.Formatter], then handed to `os_log` as the
 * single `%{public}s` **argument** — never as the format string. A raw `%` in the
 * message (e.g. `url=%20`, `100% done`) is therefore data, not a printf
 * specifier: it cannot trigger the format-string crash class and renders
 * literally. `%{public}` keeps the line visible in Console.app / `log` rather
 * than redacted as `<private>`.
 *
 * The log handle honours [KotlinLoggingConfiguration.subsystem] /
 * [KotlinLoggingConfiguration.category] when a subsystem is configured (so
 * Console output can be filtered), falling back to the default log otherwise. The
 * handle is created once and lives for the appender's lifetime.
 *
 * @param typeFor which `os_log` type a level is written with, and so whether the line can still be
 *   read after the fact; `null` writes nothing. Defaults to [defaultOSLogType].
 */
@OptIn(ExperimentalForeignApi::class)
internal class OSLogAppender(
    private val typeFor: (Level) -> OSLogType? = ::defaultOSLogType,
) : Appender {

    // The cinterop shim maps `const char*` parameters to Kotlin `String?` and the
    // opaque `void*` handle to `COpaquePointer?`, so no manual C-string marshalling
    // is needed.
    private val log = run {
        val subsystem = KotlinLoggingConfiguration.subsystem.value
        if (subsystem != null) {
            kuilt_oslog_create(subsystem, KotlinLoggingConfiguration.category.value ?: "")
        } else {
            kuilt_oslog_default()
        }
    }

    override fun log(loggingEvent: KLoggingEvent) {
        val type = typeFor(loggingEvent.level) ?: return
        val formatted = KotlinLoggingConfiguration.direct.formatter.formatMessage(loggingEvent)
        when (type) {
            OSLogType.DEBUG -> kuilt_oslog_debug(log, formatted)
            OSLogType.INFO -> kuilt_oslog_info(log, formatted)
            OSLogType.DEFAULT -> kuilt_oslog_default_level(log, formatted)
            OSLogType.ERROR -> kuilt_oslog_error(log, formatted)
        }
    }
}

/** The `os_log` types [OSLogAppender] writes with, named for what Apple does with each. */
internal enum class OSLogType {
    /** `OS_LOG_TYPE_DEBUG`: seen only by someone streaming the log at the time. */
    DEBUG,

    /** `OS_LOG_TYPE_INFO`: kept in a memory ring and evicted, so a later `log collect` rarely has it. */
    INFO,

    /** `OS_LOG_TYPE_DEFAULT`: written to the log store on disk. */
    DEFAULT,

    /** `OS_LOG_TYPE_ERROR`: written to the log store on disk. */
    ERROR,
}

/**
 * `INFO` and above persist; `DEBUG` and `TRACE` do not.
 *
 * `INFO` is where an app logs its state changes, and a sysdiagnose from the field is often the only
 * record of them, so it goes to [OSLogType.DEFAULT] rather than to Apple's own "info" (#2450).
 */
internal fun defaultOSLogType(level: Level): OSLogType? = when (level) {
    Level.TRACE, Level.DEBUG -> OSLogType.DEBUG
    Level.INFO, Level.WARN -> OSLogType.DEFAULT
    Level.ERROR -> OSLogType.ERROR
    Level.OFF -> null
}
