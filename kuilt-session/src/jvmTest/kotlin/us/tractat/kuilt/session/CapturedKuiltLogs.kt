package us.tractat.kuilt.session

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.spi.ThrowableProxyUtil
import ch.qos.logback.core.read.ListAppender
import org.slf4j.LoggerFactory

/**
 * Runs [block] with every `us.tractat.kuilt` logger captured at DEBUG; answers its result and each line, throwable
 * included. Inline, so [block] may suspend where the caller may, and may be a whole `runTest` where it may not.
 */
internal inline fun <T> capturingKuiltLogs(block: () -> T): Pair<T, List<String>> {
    val logger = LoggerFactory.getLogger("us.tractat.kuilt") as Logger
    val previousLevel = logger.level
    logger.level = Level.DEBUG
    val appender = ListAppender<ILoggingEvent>().apply { start() }
    logger.addAppender(appender)
    val result = try {
        block()
    } finally {
        logger.detachAppender(appender)
        appender.stop()
        logger.level = previousLevel
    }
    val lines = appender.list.map { event ->
        event.formattedMessage + event.throwableProxy?.let { "\n" + ThrowableProxyUtil.asString(it) }.orEmpty()
    }
    return result to lines
}
