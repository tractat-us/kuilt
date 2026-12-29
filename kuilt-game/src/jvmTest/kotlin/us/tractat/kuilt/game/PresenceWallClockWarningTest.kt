package us.tractat.kuilt.game

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.slf4j.LoggerFactory
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant

/** A clock that was never set gives two runs of a player the same count, and then the old entry stays (#4828). So the log says it. */
class PresenceWallClockWarningTest {

    @Test
    fun aClockThatWasNeverSetIsNamedOnce() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val before = warningsWithTheClockAt("2019-12-31T23:59:59Z")
        val after = warningsWithTheClockAt("2020-01-01T00:00:00Z")
        assertAll({ assertEquals(1, before) }, { assertEquals(0, after) })
    }

    private suspend fun TestScope.warningsWithTheClockAt(time: String): Int {
        val seam = seats(InMemoryLoom(), 1).single()
        val board = GamePresence(seam, backgroundScope, true, monotonic(), Random(1), { Instant.parse(time) }.asClock())
        val logger = LoggerFactory.getLogger("us.tractat.kuilt.game.GamePresence") as Logger
        val lines = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(lines)
        try {
            repeat(3) { board.declarePresent() }
        } finally {
            logger.detachAppender(lines)
        }
        return lines.list.count { it.level == Level.WARN && board.replica.value in it.formattedMessage }
    }
}
