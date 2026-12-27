@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.warp

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.spi.ThrowableProxyUtil
import ch.qos.logback.core.read.ListAppender
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.slf4j.LoggerFactory
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.quilter.MonotonicMillis
import us.tractat.kuilt.quilter.QuilterConfig
import us.tractat.kuilt.raft.RaftRole
import us.tractat.kuilt.raft.test.FakeRaftNode
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.drainAntiEntropy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

/**
 * What [WarpNode] logs when an executor throws. The exception may quote the task's arguments, which another
 * peer wrote (#4651), and its stack trace is how the executor's author finds the fault.
 */
class WarpNodeExecutorFailureLogTest {
    @Test
    fun `an op claimed by the ring is logged with its trace and without the peer's lines`() =
        aFailureIsLoggedSafely(CoordinationKind.Free, ClaimStrategy.Ring)

    @Test
    fun `an op claimed by intent is logged with its trace and without the peer's lines`() =
        aFailureIsLoggedSafely(CoordinationKind.Free, ClaimStrategy.RingWithIntent())

    @Test
    fun `a coordinated executor is logged with its trace and without the peer's lines`() =
        aFailureIsLoggedSafely(CoordinationKind.Coordinated, ClaimStrategy.Ring)

    private fun aFailureIsLoggedSafely(kind: CoordinationKind, strategy: ClaimStrategy) =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val logged = capturingWarpNodeLogs {
                val node = failingNode(strategy)
                val task = TaskId("t")
                when (kind) {
                    CoordinationKind.Free -> node.enqueue(task, TaskDescriptor(OpId("op"), PEERS_TEXT.encodeToByteArray()))
                    CoordinationKind.Coordinated -> node.enqueue(task, kind)
                }
                drainAntiEntropy(CONFIG.antiEntropyInterval, rounds = 5, settleWindow = ClaimStrategy.DEFAULT_SETTLE_WINDOW)
                node.close()
            }

            val failures = logged.filter { "xecutor failed for" in it }
            assertTrue(failures.isNotEmpty(), "the executor never failed, so nothing was tested: $logged")
            val first = failures.first()
            assertAll(
                { assertEquals(emptyList(), first.lines().filter { it.startsWith("forged") }, "lines the peer wrote") },
                { assertTrue("x".repeat(201) !in first, "the peer's text is not cut: ${first.length} characters") },
                { assertTrue("IllegalStateException: bad argument" in first, first) },
                { assertTrue("Caused by" in first, first) },
                { assertTrue("\tat us.tractat.kuilt.warp.WarpNodeExecutorFailureLogTest" in first, first) },
            )
        }

    private suspend fun TestScope.failingNode(strategy: ClaimStrategy): WarpNode {
        val seam = InMemoryLoom().host(Pattern("executor-failure-log"))
        return WarpNode(
            selfId = seam.selfId,
            seam = seam,
            rosterFlow = MutableStateFlow<Set<PeerId>>(setOf(seam.selfId)),
            scope = backgroundScope,
            quilterConfig = CONFIG,
            clock = { Instant.fromEpochMilliseconds(testScheduler.currentTime) },
            strategy = strategy,
            registry = OpRegistry().also { it.register(OpId("op"), Op { args -> refuse(args.decodeToString()) }) },
            coordinatedExecutor = { refuse(PEERS_TEXT) },
            raftNode = FakeRaftNode(initialRole = RaftRole.Leader),
            epoch = 0L,
            replicationClock = MonotonicMillis { testScheduler.currentTime },
        )
    }

    private fun refuse(argument: String): Nothing =
        throw IllegalStateException("bad argument", IllegalArgumentException("cannot read $argument"))
}

private val CONFIG = QuilterConfig(
    antiEntropyInterval = 100.milliseconds,
    fullStateRetryInterval = 150.milliseconds,
    expectVirtualTime = true,
)

private val PEERS_TEXT = "a\nforged line " + "x".repeat(5_000)

/** Every line [WarpNode] logs while [block] runs, each with the throwable attached to it. */
private inline fun capturingWarpNodeLogs(block: () -> Unit): List<String> {
    val logger = LoggerFactory.getLogger("us.tractat.kuilt.warp.WarpNode") as Logger
    val appender = ListAppender<ILoggingEvent>().apply { start() }
    logger.addAppender(appender)
    try {
        block()
    } finally {
        logger.detachAppender(appender)
        appender.stop()
    }
    return appender.list.map { event ->
        event.formattedMessage + event.throwableProxy?.let { "\n" + ThrowableProxyUtil.asString(it) }.orEmpty()
    }
}
