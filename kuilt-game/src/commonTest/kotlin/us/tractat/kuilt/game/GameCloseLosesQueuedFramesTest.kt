@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.game

import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.FlushOutcome
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.raft.NodeId
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.HoldableConnection
import us.tractat.kuilt.test.fabric.connectionPair
import us.tractat.kuilt.test.fabric.identifiedLoomPair
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration

/**
 * What [GameSession.close] does to an application frame sent just before it (#4534): the close does not
 * wait, so a frame the transport has not taken yet is lost. Flushing the application channel first saves it.
 */
class GameCloseLosesQueuedFramesTest {

    @Test
    fun `an app frame still queued when the session closes is lost`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val rig = rig()
            val closingAt = testScheduler.currentTime
            rig.sender.close()
            val waitedMs = testScheduler.currentTime - closingAt
            rig.senderEnd.releaseAll()
            runCurrent()

            assertAll(
                { assertEquals(0, waitedMs, "the close did not wait") },
                { assertEquals(emptyList(), rig.received) },
            )
        }

    @Test
    fun `an app frame flushed before the session closes arrives`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val rig = rig()
            val flush = async { rig.sender.appChannel("chat").flush(Duration.INFINITE) }
            runCurrent()
            val flushWaited = flush.isActive
            rig.senderEnd.releaseAll()
            val outcome = flush.await()
            rig.sender.close()
            runCurrent()

            assertAll(
                { assertTrue(flushWaited, "the flush waited for the stuck frame") },
                { assertEquals(FlushOutcome.Drained, outcome) },
                { assertEquals(listOf("last"), rig.received) },
            )
        }

    private class Rig(val sender: GameSession, val senderEnd: HoldableConnection, val received: List<String>)

    /** Two sessions over one link, with the sender's last frame sent and stuck behind a held transport. */
    private suspend fun TestScope.rig(): Rig {
        val (hostEnd, joinerEnd) = connectionPair()
        val senderEnd = HoldableConnection(hostEnd)
        val (hostLoom, joinerLoom) = identifiedLoomPair(senderEnd to joinerEnd)
        val hostSeam = hostLoom.host(Pattern("table"))
        val joinerSeam = joinerLoom.join(InMemoryTag("table"))
        val voters = setOf(hostSeam, joinerSeam).mapTo(mutableSetOf()) { NodeId(it.selfId.value) }
        val sender = backgroundScope.gameNode(hostSeam, voters, raftConfig = fastRaftConfig(seed = 1L))
        val receiver = backgroundScope.gameNode(joinerSeam, voters, raftConfig = fastRaftConfig(seed = 2L))
        val received = mutableListOf<String>()
        val chat = receiver.appChannel("chat")
        backgroundScope.launch { chat.incoming.collect { received += it.toByteArray().decodeToString() } }
        awaitEitherLeader(sender.node, receiver.node)
        runCurrent()

        senderEnd.hold()
        sender.appChannel("chat").broadcast("last".encodeToByteArray())
        runCurrent()
        assertEquals(1, senderEnd.parkedSends, "rig: a send is stuck at the transport")
        return Rig(sender, senderEnd, received)
    }
}
