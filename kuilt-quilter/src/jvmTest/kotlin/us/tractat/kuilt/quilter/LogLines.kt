package us.tractat.kuilt.quilter

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.slf4j.LoggerFactory

/** What [name] logs while [block] runs, debug lines included. */
internal inline fun linesOf(name: String, block: () -> Unit): List<ILoggingEvent> {
    val logger = LoggerFactory.getLogger(name) as Logger
    val previousLevel = logger.level
    logger.level = Level.DEBUG
    val appender = ListAppender<ILoggingEvent>().apply { start() }
    logger.addAppender(appender)
    try {
        block()
    } finally {
        logger.detachAppender(appender)
        logger.level = previousLevel
    }
    return appender.list.toList()
}
