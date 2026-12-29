package us.tractat.kuilt.websocket

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.AppenderBase
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.slf4j.LoggerFactory

/** What [KtorServerLoom] logs while this is open. Name a peer that no other test has, and read only its lines. */
internal class ServerLog : AutoCloseable {
    val lines = MutableStateFlow(emptyList<String>())

    private val logger = LoggerFactory.getLogger("us.tractat.kuilt.websocket.KtorServerLoom") as Logger
    private val appender = object : AppenderBase<ILoggingEvent>() {
        override fun append(event: ILoggingEvent) = lines.update { it + event.formattedMessage }
    }.also {
        it.start()
        logger.addAppender(it)
    }

    fun linesAbout(name: String): List<String> = lines.value.filter { name in it }

    override fun close() {
        logger.detachAppender(appender)
        appender.stop()
    }
}
