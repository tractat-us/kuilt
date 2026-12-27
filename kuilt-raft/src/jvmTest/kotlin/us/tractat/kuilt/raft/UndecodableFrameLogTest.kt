package us.tractat.kuilt.raft

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import kotlinx.coroutines.yield
import org.slf4j.LoggerFactory
import kotlin.test.Test

/** A frame that does not decode leaves one short DEBUG line, whatever text the peer put in it (#4628). */
class UndecodableFrameLogTest {
    @Test
    fun theEngineLogsAShortLine() = raftRunTest {
        val logger = LoggerFactory.getLogger("us.tractat.kuilt.raft.RaftEngine") as Logger
        val previousLevel = logger.level
        logger.level = Level.DEBUG
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        val self = NodeId("hostile-frame-self")
        val network = InMemoryRaftNetwork()
        try {
            backgroundScope.raftNode(ClusterConfig(voters = setOf(self)), network.transport(self), InMemoryRaftStorage(), fastRaftConfig())
                .awaitLeadership()
            network.deliver(from = NodeId("hostile-frame-peer"), to = self, bytes = hostileTypeNameFrame())
            repeat(10) { yield() }
        } finally {
            logger.detachAppender(appender)
            logger.level = previousLevel
        }
        assertShortAndOnOneLine(appender.list.map { it.formattedMessage }.single { "undecodable" in it && "hostile-frame-peer" in it })
    }
}
