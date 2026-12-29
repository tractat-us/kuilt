@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class, kotlinx.coroutines.InternalCoroutinesApi::class)

package us.tractat.kuilt.game

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Delay
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlinx.serialization.builtins.serializer
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.MuxSeam
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.crdt.EphemeralMap
import us.tractat.kuilt.crdt.Patch
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.quilter.Quilter
import us.tractat.kuilt.quilter.QuilterConfig
import us.tractat.kuilt.raft.LeadershipLostException
import us.tractat.kuilt.raft.NodeId
import us.tractat.kuilt.raft.RaftRole
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import kotlin.coroutines.CoroutineContext
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Runs what is queued at one virtual instant in any order, as a thread pool may. */
private class AnyOrderInTime(private val test: TestDispatcher, private val random: Random) :
    CoroutineDispatcher(), Delay by (test as Delay) {
    private val queue = mutableListOf<Runnable>()
    override fun dispatch(context: CoroutineContext, block: Runnable) {
        queue += block
        test.dispatch(context, Runnable { queue.removeAt(random.nextInt(queue.size)).run() })
    }
}

/**
 * A place in the gallery (#4837) when things go wrong around it: the host loses its lead over a change that lands all the
 * same, a change is slow, or a spectator is back just as he is being taken out.
 */
class GalleryPlaceUnderFailureTest {

    private fun test(body: suspend TestScope.() -> Unit) = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) { body() }

    private suspend fun open(table: RiggedTable, id: String) = table.loom.weave(Rendezvous.Existing(InMemoryTag(id), selfId = PeerId(id)))

    private fun TestScope.forger(net: PresenceNet, scope: CoroutineScope): Quilter<EphemeralMap<String>> = Quilter(
        seam = MuxSeam(net.open("forger"), scope).channel(PRESENCE_CHANNEL),
        initial = EphemeralMap.empty(),
        valueSerializer = EphemeralMap.serializer(String.serializer()),
        scope = scope,
        config = QuilterConfig(expectVirtualTime = true),
        clock = monotonic(),
        random = Random(99),
    )

    /**
     * He said that he watches, then that he plays, and only then does his link come up. The host's coroutine that carries `peers`
     * can run before the one that carries his new word. The table is full, so he must not be put in the gallery by the old one.
     */
    @Test
    fun aPlayerIsNotPutInTheGalleryOnHisOldWord() = test {
        var raced = 0
        val wrong = mutableListOf<Int>()
        inEachOf(0 until ORDERS) { order, round ->
            val net = PresenceNet(round)
            val hosting = CoroutineScope(round.coroutineContext + AnyOrderInTime(StandardTestDispatcher(testScheduler), Random(order)))
            val host = hosting.async {
                hosting.gameHost(
                    net.open("host"), peerCount = 2, returnAt = ReturnPolicy.Quorum, allowSpectators = true, maxSpectators = 1,
                    raftConfig = fastRaftConfig(1), livenessConfig = fastLivenessConfig(), clock = clock(),
                    presenceClock = monotonic(), presenceRandom = Random(1),
                )
            }
            val yan = net.open("yan")
            round.launch {
                round.gameJoin(
                    yan, raftConfig = fastRaftConfig(2), presenceClock = monotonic(), presenceRandom = Random(2), presenceWallClock = virtualWallClock(),
                )
            }
            advance(SETTLED)
            val x = ReplicaId("x")
            val relay = forger(net, round)
            relay.mutateOrSkip { Patch(it.put(x, "spectate", 1)) }
            advance(SETTLED)
            val board = assertNotNull(host.getCompleted().lobbyPresence)
            assertEquals("spectate", board.slotOf(x)?.value, "rig")
            hosting.launch {
                while (board.slotOf(x)?.value != "present") yield()
                raced++
                net.open("x")
            }
            relay.mutateOrSkip { Patch(it.put(x, "present", 2)) }
            // The yields spin at one instant until the frame is there.
            runCurrent()
            advance(100.milliseconds)
            if (NodeId("x") in host.getCompleted().node.membership.value.learners) wrong += order
        }
        assertEquals(ORDERS, raced, "rig")
        assertEquals(emptyList(), wrong)
    }

    /** The gallery had turned Wanda away. Once its place is free, the board says so before anybody asks. */
    @Test
    fun theMarkIsTakenBackOnceAPlaceIsFree() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        with(PeerTable(this)) {
            val host = start("host", host(peerCount = 2, spectators = 1))
            start("yan", join())
            advance(1.seconds)
            val xavier = start("xavier", watch())
            advance(1.seconds)
            val refused = start("wanda", watch())
            advance(1.seconds)
            assertEquals("SpectatorsClosedException", refused.outcome(), "rig: the gallery is full")
            assertTrue(host.boardEntryOf("host").orEmpty().endsWith(":sc"), "rig: the mark is on the board")
            refused.dies()
            xavier.dies()
            advance(PAST_THE_WINDOW)
            assertEquals(false, host.boardEntryOf("host").orEmpty().endsWith(":sc"))
        }
    }

    /** Two are gone. The removal of one is slow, and the other is back before it is his turn. */
    @Test
    fun aQueuedRemovalIsDroppedIfHeIsBack() = test {
        val table = riggedTable(seatCount = 2, seated = 2, ReturnPolicy.FullMembership, maxSpectators = 2) { raw, seed -> livePeer(raw, seed) }
        val first = open(table, "a")
        spectatingPeer(first, seed = 7L)
        advance(FRAME_TIME)
        val second = open(table, "b")
        spectatingPeer(second, seed = 8L)
        advance(FRAME_TIME)
        assertEquals(setOf(NodeId("a"), NodeId("b")), table.node.membership.value.learners, "rig")
        val gate = CompletableDeferred<Unit>()
        table.node.onChange = { table.node.onChange = {}; gate.await() }
        first.close()
        advance(FRAME_TIME)
        second.close()
        advance(PAST_THE_WINDOW)
        spectatingPeer(open(table, "b"), seed = 9L)
        advance(FRAME_TIME)
        gate.complete(Unit)
        advance(1.seconds)
        assertEquals(emptyList(), table.node.attempts.filter { NodeId("b") !in it.learners && NodeId("a") !in it.learners })
        assertEquals(setOf(NodeId("b")), table.node.membership.value.learners)
    }

    /** The removal lands though the host loses its lead over it, and he is back before the host leads again. */
    @Test
    fun aRemovalThatLandedAndHeIsBack() = test {
        val table = riggedTable(seatCount = 2, seated = 2, ReturnPolicy.FullMembership, maxSpectators = 1) { raw, seed -> livePeer(raw, seed) }
        val seam = table.loom.weave(Rendezvous.Existing(InMemoryTag("xavier"), selfId = PeerId("xavier")))
        val xavier = spectatingPeer(seam, seed = 7L)
        advance(FRAME_TIME)
        assertEquals(setOf(xavier), table.node.membership.value.learners, "rig")
        table.node.loseTheLeadOnNextChange(LeadershipLostException("lost"), landing = true)
        seam.close()
        advance(PAST_THE_WINDOW)
        assertEquals(emptySet(), table.node.membership.value.learners, "rig: it landed")
        spectatingPeer(table.loom.weave(Rendezvous.Existing(InMemoryTag("xavier"), selfId = PeerId("xavier"))), seed = 8L)
        advance(FRAME_TIME)
        table.node.setRole(RaftRole.Leader)
        advance(30.seconds)
        assertEquals(setOf(xavier), table.node.membership.value.learners, "he is here, and there is a place")
    }

    /** An admission lands though the host loses its lead over it, and he is gone before it leads again. The next one gets the place. */
    @Test
    fun anAdmissionThatLandedAndHeIsGone() = test {
        val table = riggedTable(seatCount = 2, seated = 2, ReturnPolicy.FullMembership, maxSpectators = 1) { raw, seed -> livePeer(raw, seed) }
        table.node.loseTheLeadOnNextChange(LeadershipLostException("lost"), landing = true)
        val seam = open(table, "xavier")
        spectatingPeer(seam, seed = 7L)
        advance(FRAME_TIME)
        assertEquals(setOf(NodeId("xavier")), table.node.membership.value.learners, "rig: it landed")
        seam.close()
        advance(FRAME_TIME)
        table.node.setRole(RaftRole.Leader)
        advance(PAST_THE_WINDOW)
        val wanda = spectatingPeer(open(table, "wanda"), seed = 8L)
        advance(30.seconds)
        assertEquals(setOf(wanda), table.node.membership.value.learners, "one place")
    }

    /** His removal waits behind a slow change. He is back before its turn, so it must not take him out for somebody who waits. */
    @Test
    fun heIsBackWhileHisRemovalWaits() = test {
        val table = riggedTable(seatCount = 3, seated = 3, ReturnPolicy.FullMembership, maxSpectators = 1) { raw, seed -> livePeer(raw, seed) }
        val seam = open(table, "xavier")
        val xavier = spectatingPeer(seam, seed = 7L)
        advance(FRAME_TIME)
        val gate = CompletableDeferred<Unit>()
        table.node.onChange = { table.node.onChange = {}; gate.await() }
        table.session.lose(table.peers.first())
        advance(FRAME_TIME)
        seam.close()
        advance(PAST_THE_WINDOW)
        spectatingPeer(open(table, "xavier"), seed = 8L)
        advance(FRAME_TIME)
        table.node.attempts.clear()
        gate.complete(Unit)
        advance(30.seconds)
        assertEquals(emptyList(), table.node.attempts.filter { xavier !in it.learners }, "he was here all the time")
    }

    private companion object {
        /** With the bug, about one order in ten goes wrong. */
        const val ORDERS = 40

        /** Enough for the election and the first frames. A whole second is hundreds of heartbeats, and too slow on Apple targets (#4703). */
        val SETTLED = 100.milliseconds
    }
}
