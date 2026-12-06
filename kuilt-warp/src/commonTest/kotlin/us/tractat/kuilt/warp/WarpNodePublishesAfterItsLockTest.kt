package us.tractat.kuilt.warp

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.quilter.MonotonicMillis
import us.tractat.kuilt.quilter.QuilterConfig
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

/**
 * #4165, #4128's follow-up for warp: a [WarpNode] writes its replicators under its own lock, and
 * what a write resumes runs once that lock is let go, a consumer's [Op] among it.
 *
 * The node's scope is on [UnconfinedTestDispatcher] and the test body on [StandardTestDispatcher],
 * so the enqueue's publication resumes the node's queue collector inline, from outside any
 * unconfined resume: the collector claims the task, and the op it launches runs before the enqueue
 * returns. Before the fix the replicator published inside the node's lock, so the op ran holding
 * it.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class WarpNodePublishesAfterItsLockTest {

    @Test
    fun anOpAnEnqueueResumesRunsWithNoLockHeld() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val seen = mutableListOf<String>()
        var enqueueReturned = false
        lateinit var node: WarpNode
        val registry = OpRegistry().also { registry ->
            registry.register(
                ECHO,
                Op { args ->
                    seen += "enqueueReturned=$enqueueReturned held=${node.isLockHeldByThisThreadForTest()}"
                    args
                },
            )
        }
        node = boot(registry)
        runCurrent()
        node.enqueue(TaskId("t"), TaskDescriptor(op = ECHO, args = "t".encodeToByteArray()))
        enqueueReturned = true
        assertEquals(listOf("enqueueReturned=false held=false"), seen, "the op ran inside the enqueue, holding no lock")
    }

    private suspend fun TestScope.boot(registry: OpRegistry): WarpNode {
        val seam = InMemoryLoom().host(Pattern("warp-publishes-after-its-lock"))
        return WarpNode(
            selfId = seam.selfId,
            seam = seam,
            rosterFlow = MutableStateFlow(setOf(seam.selfId)),
            scope = CoroutineScope(backgroundScope.coroutineContext + UnconfinedTestDispatcher(testScheduler)),
            quilterConfig = QuilterConfig(antiEntropyInterval = 100.milliseconds, expectVirtualTime = true),
            clock = { Instant.fromEpochMilliseconds(testScheduler.currentTime) },
            strategy = ClaimStrategy.Ring,
            registry = registry,
            epoch = 0L,
            replicationClock = MonotonicMillis { testScheduler.currentTime },
        )
    }

    private companion object {
        val ECHO = OpId("echo")
    }
}
