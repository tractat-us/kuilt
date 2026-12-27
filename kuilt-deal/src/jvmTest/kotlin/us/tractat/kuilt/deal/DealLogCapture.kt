package us.tractat.kuilt.deal

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.slf4j.LoggerFactory
import us.tractat.kuilt.core.PeerId

/** Lines at [level] that name [peer]. Prefix peer ids per test, so a sibling test stays out of the count. */
internal fun ListAppender<ILoggingEvent>.namingIn(level: Level, peer: PeerId): List<String> =
    list.filter { it.level == level }.map { it.formattedMessage }.filter { it.contains(peer.value) }

internal fun ListAppender<ILoggingEvent>.dump(): String =
    list.joinToString("\n") { "${it.level} ${it.formattedMessage}" }.ifEmpty { "<nothing was logged>" }

/** Runs [block] with everything `:kuilt-deal` logs, at DEBUG and above, going to its appender. */
internal inline fun withDealLogCapture(block: (ListAppender<ILoggingEvent>) -> Unit) {
    @Suppress("CastNullableToNonNullableType") // SLF4J returns non-null; Logback is the bound implementation
    val logger = LoggerFactory.getLogger("us.tractat.kuilt.deal") as Logger
    val previousLevel = logger.level
    logger.level = Level.DEBUG // so a DEMOTED line is still captured — and then fails the level count
    val appender = ListAppender<ILoggingEvent>().apply { start() }
    logger.addAppender(appender)
    try {
        block(appender)
    } finally {
        logger.detachAppender(appender)
        appender.stop()
        logger.level = previousLevel
    }
}
