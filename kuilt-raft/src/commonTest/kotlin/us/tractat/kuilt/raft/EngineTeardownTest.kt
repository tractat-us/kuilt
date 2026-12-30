@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class, kotlinx.serialization.ExperimentalSerializationApi::class)

package us.tractat.kuilt.raft

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToByteArray
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.raft.internal.RaftEngine
import us.tractat.kuilt.raft.internal.RaftMessage
import us.tractat.kuilt.raft.internal.raftCbor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Teardown-window coverage for [RaftEngine] (#1257 closeout of the #1121 decomposition).
 *
 * Two gaps the actor `finally` did not cover before this fix:
 *   1. a command still **buffered** in `cmd` (enqueued behind `Close`) had its `CompletableDeferred`
 *      dropped, hanging the caller's `await()` forever;
 *   2. the leader's `while (true)` heartbeat/quorum-check timer loops were not cancelled on `Close`,
 *      so they leaked past `close()`.
 */
class EngineTeardownTest {

    // ── Bug 1: a propose buffered behind Close is failed, not dropped ──────────

    @Test
    fun close_failsProposeBufferedBehindClose_ratherThanHanging() = raftRunTest {
        val sim = raftSim(this, backgroundScope)
        val leader = awaitLeader(sim)

        // Enqueue Close FIRST (a synchronous, non-suspending send onto the UNLIMITED channel), then
        // an UNDISPATCHED propose whose `cmd.send` runs inline before the actor gets to process Close —
        // so the Propose lands in the buffer *behind* Close and the actor breaks without ever handling
        // it. This is the exact backlog window bug 1 leaves stranded.
        leader.close()
        val proposeOutcome = CompletableDeferred<Throwable?>()
        launch(start = CoroutineStart.UNDISPATCHED) {
            proposeOutcome.complete(runCatchingCancellable { leader.propose(byteArrayOf(1)) }.exceptionOrNull())
        }

        // Bounded await: with the drain fix the deferred fails fast with NotLeaderException; without it
        // `proposeOutcome` never completes and this times out — a fast (virtual-time) failure, not a hang.
        val error = withTimeout(1_000) { proposeOutcome.await() }
        assertIs<NotLeaderException>(error, "a propose buffered behind Close must fail, not hang")
    }

    // ── Bug 2: close() cancels the leader's timer loops ───────────────────────

    @Test
    fun close_cancelsLeaderTimerLoops() = raftRunTest {
        // Dedicated child scope so we can inspect the node's launched coroutines directly.
        val nodeScope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        val harness = singleVoterNode(nodeScope)
        // A single voter becomes leader immediately and commits its term-start no-op at index 1 — at
        // which point becomeLeader has armed the heartbeat + quorum-check while(true) loops.
        harness.awaitCommit(1)

        val nodeJob = nodeScope.coroutineContext[Job]!!
        val activeWhileLeading = nodeJob.children.count { it.isActive }
        assertTrue(
            activeWhileLeading >= 3,
            "a leader should have the actor + heartbeat + quorum-check loops active, saw $activeWhileLeading",
        )

        harness.node.close()

        // With the timer-cancel fix, close() tears the leader's heartbeat/quorum-check loops down,
        // leaving only the persistent transport/snapshot collector coroutine active. Without it those two
        // loops leak and the active count never drops to <= 1, so this bounded wait times out fast.
        withTimeout(1_000) {
            while (nodeJob.children.count { it.isActive } > 1) delay(1)
        }
        assertTrue(
            nodeJob.children.count { it.isActive } <= 1,
            "close() must cancel the leader's heartbeat/quorum-check timer loops",
        )
    }

    // ── What is still written after close() ───────────────────────────────────

    /** The store is slow, and three messages have come before [RaftNode.close] is called. An app that closes the store after this has to know when. */
    @Test
    fun aRequestAfterCloseFailsOnceTheLastWriteIsDone() = raftRunTest {
        var writes = 0
        val store = InMemoryRaftStorage()
        val slow = object : RaftStorage by store {
            override suspend fun appendEntries(entries: List<LogEntry>) {
                delay(20)
                store.appendEntries(entries)
                writes++
            }
        }
        val (self, leader) = NodeId("self") to NodeId("leader")
        val network = InMemoryRaftNetwork(null, deliveryScope = backgroundScope)
        val node = RaftEngine(ClusterConfig(setOf(self, leader)), network.transport(self), slow, fastRaftConfig(), backgroundScope, onMetric = null)
        delay(1)
        for (i in 1L..3L) {
            val message = RaftMessage.AppendEntries(1, i - 1, minOf(i - 1, 1), listOf(LogEntry(i, 1, byteArrayOf(1))), 0, 1)
            network.deliver(leader, self, raftCbor.encodeToByteArray<RaftMessage>(message))
        }
        delay(1)

        node.close()
        val whenClosed = writes
        assertFailsWith<NotLeaderException> { node.readIndex() }
        val whenRefused = writes
        delay(1_000)
        assertEquals(listOf(0, 3, 3), listOf(whenClosed, whenRefused, writes))
    }
}
