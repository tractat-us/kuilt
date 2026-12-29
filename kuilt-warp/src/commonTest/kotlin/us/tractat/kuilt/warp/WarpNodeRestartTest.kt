@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.warp

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.Swatch
import us.tractat.kuilt.quilter.MonotonicMillis
import us.tractat.kuilt.quilter.QuilterConfig
import us.tractat.kuilt.raft.NodeId
import us.tractat.kuilt.raft.test.FakeRaftNode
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
    private val endless = OpId("endless")
    private val restarting = PeerId("restarting")

    /** The work is all for the other node, since a node that has just started takes any other for its own and runs it. */
    @Test
    fun `tasks enqueued right after a restart are run`() = restartTest(
        strategy = ClaimStrategy.Ring,
        write = { node, task, other -> node.enqueue(task, TaskDescriptor(echo, byteArrayOf(), pinnedOwner = other)) },
        read = { it.results.taskIds },
    )

    /** The other node has no work, so each result here is the restarted node's own. */
    @Test
    fun `results of a node right after its restart stand`() = restartTest(
        strategy = ClaimStrategy.Ring,
        write = { node, task, _ -> node.enqueueLocal(task, TaskDescriptor(echo, byteArrayOf())) },
        read = { it.results.taskIds },
    )

    /** The op never ends, because an intent is taken back once its task has a result. */
    @Test
    fun `what a node claims right after its restart is announced`() = restartTest(
        strategy = ClaimStrategy.RingWithIntent(settleWindow = 50.milliseconds),
        write = { node, task, _ -> node.enqueueLocal(task, TaskDescriptor(endless, byteArrayOf())) },
        read = { it.intentTaskIds() },
    )

    /** The Raft node never leads, so nothing commits and each task stays in the queue. */
    @Test
    fun `coordinated tasks enqueued right after a restart are queued`() = restartTest(
        strategy = ClaimStrategy.Ring,
        write = { node, task, _ -> node.enqueue(task, CoordinationKind.Coordinated) },
        read = { it.coordinatedTaskIds() },
    )

    /** What [write] puts on a node's board before its restart and after it is all [read] at both nodes. */
    private fun restartTest(
        strategy: ClaimStrategy,
        write: (WarpNode, TaskId, other: PeerId) -> Unit,
        read: (WarpNode) -> Set<TaskId>,
    ) = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val loom = InMemoryLoom()
        val stays = node(loom.host(Pattern("work")), strategy, epoch = 0L)
        val before = tasks("before")
        val firstSeam = loom.weave(Rendezvous.Existing(InMemoryTag("first"), selfId = restarting))
        val first = node(firstSeam, strategy, epoch = 1L)
        before.forEach { write(first, it, stays.selfId) }
        settle()
        assertEquals(before, read(stays), "rig: the other node has what the first run wrote")
        first.close()
        firstSeam.close()
        settle()

        val after = tasks("after")
        val second = node(SlowToHear(loom.weave(Rendezvous.Existing(InMemoryTag("second"), selfId = restarting))), strategy, epoch = 2L)
        after.forEach { write(second, it, stays.selfId) }
        testScheduler.advanceTimeBy(HEARS_AFTER / 2)
        // Later the node would put some of it right, since it writes again what it finds undone.
        val atFirst = read(stays)
        settle()

        assertAll(
            { assertEquals(before + after, atFirst, "at the node that stayed, before the other has heard from it") },
            { assertEquals(before + after, read(stays), "at the node that stayed") },
            { assertEquals(before + after, read(second), "at the node that started again") },
        )
        second.close()
        stays.close()
    }

    /** What the others send arrives half a second late, so the node writes before it knows what it wrote in its last run. */
    private class SlowToHear(private val delegate: Seam) : Seam by delegate {
        override val incoming: Flow<Swatch> = delegate.incoming.onStart { delay(HEARS_AFTER) }
    }

    private fun tasks(name: String): Set<TaskId> = (1..6).map { TaskId("$name-$it") }.toSet()

    private fun TestScope.settle() = drainAntiEntropy(config.antiEntropyInterval, rounds = 10)

    private fun TestScope.node(seam: Seam, strategy: ClaimStrategy, epoch: Long): WarpNode = WarpNode(
        selfId = seam.selfId,
        seam = seam,
        rosterFlow = seam.rosterSnapshot(),
        scope = backgroundScope,
        quilterConfig = config,
        clock = { Instant.fromEpochMilliseconds(testScheduler.currentTime) },
        strategy = strategy,
        registry = OpRegistry().also {
            it.register(echo, Op { args -> args })
            it.register(endless, Op { awaitCancellation() })
        },
        raftNode = FakeRaftNode(NodeId(seam.selfId.value)),
        epoch = epoch,
        replicationClock = MonotonicMillis { testScheduler.currentTime },
    )

    private companion object {
        val HEARS_AFTER = 500.milliseconds
    }
}
