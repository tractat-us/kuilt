package us.tractat.kuilt.mdns

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.spi.ThrowableProxyUtil
import ch.qos.logback.core.read.ListAppender
import org.slf4j.LoggerFactory

/** Runs [block] with every logger of this module captured at every level; answers each line, throwable included. */
internal inline fun capturingMdnsLogs(block: () -> Unit): List<String> {
    val logger = LoggerFactory.getLogger("us.tractat.kuilt.mdns") as Logger
    val previousLevel = logger.level
    logger.level = Level.ALL
    val appender = ListAppender<ILoggingEvent>().apply { start() }
    logger.addAppender(appender)
    try {
        block()
    } finally {
        logger.detachAppender(appender)
        appender.stop()
        logger.level = previousLevel
    }
    return appender.list.map { event ->
        event.formattedMessage + event.throwableProxy?.let { "\n" + ThrowableProxyUtil.asString(it) }.orEmpty()
    }
}
