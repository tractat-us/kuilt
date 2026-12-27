@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.otel.tap.admit

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.slf4j.LoggerFactory
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import kotlin.test.Test
import kotlin.test.assertEquals

/** The reason a host gives for a refusal is that host's own text, so the log holds a bounded, single line of it (#4651). */
class RejectReasonLogTest {
    @Test
    fun `a refusal's reason is cut and escaped in the log`() = runTest(UnconfinedTestDispatcher()) {
        val loom = InMemoryLoom()
        val host = loom.host(Pattern("gate-test"))
        val gate = loom.join(InMemoryTag("puller")).tokenGated(GateRole.Prover("CODE"), backgroundScope)
        val logger = LoggerFactory.getLogger("us.tractat.kuilt.otel.tap.admit.TokenGatedSeam") as Logger
        val previousLevel = logger.level
        logger.level = Level.DEBUG
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            host.sendTo(gate.selfId, TapAdmitMessage.encode(TapAdmitMessage.Reject("no\nforged line " + "x".repeat(5_000))))
        } finally {
            logger.detachAppender(appender)
            appender.stop()
            logger.level = previousLevel
        }

        val refusals = appender.list.map { it.formattedMessage }.filter { "refused" in it }
        val shown = "no\\nforged line " + "x".repeat(185) + "… (5015 characters)"
        assertEquals(listOf("admission refused by ${host.selfId}: $shown"), refusals)
    }
}
