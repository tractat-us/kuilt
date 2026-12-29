@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.game

import kotlinx.coroutines.async
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.serializer
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.quilter.MonotonicMillis
import us.tractat.kuilt.raft.NodeId
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Tests for [GameSession] — the return type of [gameNode]/[gameHost]/[gameJoin]. Verifies that
 * named application channels ride the same fabric as Raft consensus without interfering, and that
 * [GameSession.close] tears the session down idempotently.
 *
 * Virtual time via [StandardTestDispatcher]; consensus is driven through the canonical [seats]
 * harness with per-node seeded [fastRaftConfig].
 *
 * Creating an app channel subscribes its view immediately. Its spool retains frames until the
 * application collects [Seam.incoming][us.tractat.kuilt.core.Seam.incoming], including traffic sent
 * before election. Frames for a channel that has not been created are still not replayed.
 */
class GameSessionTest {

    @Test
    fun appChannelRoundTripsHostJoiner() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val loom = InMemoryLoom()
        val (hostSeam, joinSeam) = seats(loom, 2)

        val hostDeferred = async { backgroundScope.gameHost(hostSeam, peerCount = 2, raftConfig = fastRaftConfig(seed = 1L), clock = inertTestClock, presenceClock = MonotonicMillis { testScheduler.currentTime }, presenceRandom = Random(1L)) }
        val joinDeferred = async { backgroundScope.gameJoin(joinSeam, raftConfig = fastRaftConfig(seed = 2L), presenceClock = MonotonicMillis { testScheduler.currentTime }, presenceRandom = Random(2L), presenceWallClock = virtualWallClock()) }
        val host = hostDeferred.await()
        val joiner = joinDeferred.await()

        val chat = joiner.appChannel("chat").incoming.produceIn(backgroundScope)
        runCurrent()
        host.appChannel("chat").broadcast(byteArrayOf(7, 8, 9))
        assertTrue(chat.receive().toByteArray().contentEquals(byteArrayOf(7, 8, 9)), "chat frame must round-trip")

        // Consensus still works alongside the app traffic.
        val move = TurnSequencer(host.node, Int.serializer()).propose(42)
        assertEquals(42, move.action)
    }

    @Test
    fun raftUnaffectedByConcurrentAppTraffic() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val loom = InMemoryLoom()
        val (hostSeam, joinSeam) = seats(loom, 2)
        val voters = setOf(NodeId(hostSeam.selfId.value), NodeId(joinSeam.selfId.value))

        val a = backgroundScope.gameNode(hostSeam, voters, raftConfig = fastRaftConfig(seed = 1L))
        val b = backgroundScope.gameNode(joinSeam, voters, raftConfig = fastRaftConfig(seed = 2L))

        // Pour app traffic onto "chat" while the cluster elects + commits.
        a.appChannel("chat").broadcast(byteArrayOf(1))
        b.appChannel("chat").broadcast(byteArrayOf(2))

        val leaderNode = awaitEitherLeader(a.node, b.node)
        val move = TurnSequencer(leaderNode, Int.serializer()).propose(100)
        assertEquals(100, move.action, "raft must reach agreement despite concurrent app-channel traffic")

        // The view retained pre-election traffic; later app traffic follows it in send order.
        val leader = if (leaderNode === a.node) a else b
        val other = if (leader === a) b else a
        val received = other.appChannel("chat").incoming.produceIn(backgroundScope)
        runCurrent()
        val earlyFrame = received.receive().toByteArray()
        leader.appChannel("chat").broadcast(byteArrayOf(55))
        val laterFrame = received.receive().toByteArray()
        assertAll(
            {
                assertContentEquals(
                    if (leader === a) byteArrayOf(1) else byteArrayOf(2),
                    earlyFrame,
                    "the other peer's pre-election chat frame must arrive first",
                )
            },
            { assertContentEquals(byteArrayOf(55), laterFrame, "post-election chat must follow the buffered frame") },
        )
    }

    @Test
    fun sameNameConvergesDifferentNamesIsolated() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val loom = InMemoryLoom()
        val (hostSeam, joinSeam) = seats(loom, 2)
        val voters = setOf(NodeId(hostSeam.selfId.value), NodeId(joinSeam.selfId.value))

        val a = backgroundScope.gameNode(hostSeam, voters, raftConfig = fastRaftConfig(seed = 1L))
        val b = backgroundScope.gameNode(joinSeam, voters, raftConfig = fastRaftConfig(seed = 2L))

        // Subscribe both names on b before any broadcast; "cursors" must stay empty.
        val cursors = b.appChannel("cursors").incoming.produceIn(backgroundScope)
        val chat = b.appChannel("chat").incoming.produceIn(backgroundScope)
        runCurrent()

        a.appChannel("chat").broadcast(byteArrayOf(1))
        assertTrue(chat.receive().toByteArray().contentEquals(byteArrayOf(1)), "same name converges across peers")
        assertTrue(cursors.tryReceive().isFailure, "a frame on \"chat\" must not reach \"cursors\"")
    }

    @Test
    fun closeStopsNodeAndSeamIdempotently() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val loom = InMemoryLoom()
        val (hostSeam, joinSeam) = seats(loom, 2)
        val voters = setOf(NodeId(hostSeam.selfId.value), NodeId(joinSeam.selfId.value))

        val a = backgroundScope.gameNode(hostSeam, voters, raftConfig = fastRaftConfig(seed = 1L))
        val b = backgroundScope.gameNode(joinSeam, voters, raftConfig = fastRaftConfig(seed = 2L))

        // Let the cluster come up so close() tears down a live node.
        awaitEitherLeader(a.node, b.node)

        a.close()
        assertIs<SeamState.Torn>(hostSeam.state.value, "close() must tear the fabric down")

        // Second close is a no-op — must not throw.
        a.close()
        assertIs<SeamState.Torn>(hostSeam.state.value)
    }
}
