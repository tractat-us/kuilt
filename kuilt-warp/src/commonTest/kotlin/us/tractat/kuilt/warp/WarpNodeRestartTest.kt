@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.warp

import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.quilter.MonotonicMillis
import us.tractat.kuilt.quilter.QuilterConfig
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.drainAntiEntropy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

/** A node that starts again keeps its peer id and nothing else. The work it hands out first must not be taken for work it handed out before (#4821). */
class WarpNodeRestartTest {

    private val config = QuilterConfig(antiEntropyInterval = 100.milliseconds, fullStateRetryInterval = 150.milliseconds, expectVirtualTime = true)
    private val echo = OpId("echo")
    private val restarting = PeerId("restarting")

    @Test
    fun `tasks enqueued right after a restart are run`() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val loom = InMemoryLoom()
        val stays = node(loom.host(Pattern("work")), epoch = 0L)
        val before = tasks("before")
        val firstSeam = loom.weave(Rendezvous.Existing(InMemoryTag("first"), selfId = restarting))
        val first = node(firstSeam, epoch = 1L)
        before.forEach { first.enqueue(it, TaskDescriptor(echo, byteArrayOf())) }
        settle()
        assertEquals(before, stays.results.taskIds, "rig: the first run's tasks are done")
        first.close()
        firstSeam.close()
        settle()

        val after = tasks("after")
        val second = node(loom.weave(Rendezvous.Existing(InMemoryTag("second"), selfId = restarting)), epoch = 2L)
        after.forEach { second.enqueue(it, TaskDescriptor(echo, byteArrayOf())) }
        settle()

        assertAll(
            { assertEquals(before + after, stays.results.taskIds, "at the node that stayed") },
            { assertEquals(before + after, second.results.taskIds, "at the node that started again") },
        )
        second.close()
        stays.close()
    }

    private fun tasks(name: String): Set<TaskId> = (1..6).map { TaskId("$name-$it") }.toSet()

    private fun TestScope.settle() = drainAntiEntropy(config.antiEntropyInterval, rounds = 10)

    private fun TestScope.node(seam: Seam, epoch: Long): WarpNode = WarpNode(
        selfId = seam.selfId,
        seam = seam,
        rosterFlow = seam.rosterSnapshot(),
        scope = backgroundScope,
        quilterConfig = config,
        clock = { Instant.fromEpochMilliseconds(testScheduler.currentTime) },
        registry = OpRegistry().also { it.register(echo, Op { args -> args }) },
        epoch = epoch,
        replicationClock = MonotonicMillis { testScheduler.currentTime },
    )
}
