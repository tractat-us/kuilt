@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.game

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.Swatch
import us.tractat.kuilt.liveness.HeartbeatConfig
import us.tractat.kuilt.raft.ClusterConfig
import us.tractat.kuilt.raft.InMemoryRaftStorage
import us.tractat.kuilt.raft.NodeId
import us.tractat.kuilt.raft.RaftConfig
import us.tractat.kuilt.raft.RaftStorage
import us.tractat.kuilt.raft.Snapshot
import us.tractat.kuilt.raft.changeMembershipWithRetry
import us.tractat.kuilt.test.FaultySeam
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.ZERO
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A player is away for some seconds, somebody else's seat changes hands, and the new player then leads the game (#4899).
 *
 * The one that was away has never heard of the new leader, and refuses it. A player that both know has to vouch for it.
 */
class SeatTakenWhileAwayTest {

    /** A log of some length goes over it in pieces, and each frame arrives [late]. Many can be on their way at once. */
    private class Link(seam: Seam, late: Duration, clock: TestCoroutineScheduler) : Seam by seam {
        override val maxPayloadBytes: Int = 8 * 1024
        override val incoming: Flow<Swatch> = seam.incoming
            .map { it to clock.currentTime + late.inWholeMilliseconds }
            .buffer(Channel.UNLIMITED)
            .map { (frame, at) -> frame.also { delay(at - clock.currentTime) } }
    }

    private class Player(val id: String, val link: FaultySeam, private val scope: CoroutineScope, private val game: Deferred<GameSession>) {
        val session get() = game.getCompleted()
        val isIn get() = game.isCompleted && !game.isCancelled
        val outcome get() = if (game.isCompleted) game.getCompletionExceptionOrNull() ?: "a seat" else "still waiting"
        val node get() = session.node
        val voters get() = node.membership.value.voters.map { it.value }.toSet()
        suspend fun dies() {
            scope.cancel()
            link.close()
        }
    }

    private class Table(val test: TestScope) {
        private val loom = InMemoryLoom()
        private var seed = 0L

        suspend fun host(id: String, seats: Int, storage: RaftStorage = InMemoryRaftStorage()) = player(id) { link, n ->
            gameHost(
                link, peerCount = seats, allowSpectators = true, maxSpectators = 100, storage = storage, returnAt = ReturnPolicy.Quorum, raftConfig = raft(n), livenessConfig = LIVENESS,
                clock = test.clock(), presenceClock = test.monotonic(), presenceRandom = Random(n),
            )
        }

        suspend fun join(id: String, storage: RaftStorage = InMemoryRaftStorage(), slow: Duration = ZERO) = player(id, slow) { link, n ->
            gameJoin(
                link, storage = storage, raftConfig = raft(n), joinAdmissionTimeout = 30.seconds,
                presenceClock = test.monotonic(), presenceRandom = Random(n), presenceWallClock = test.virtualWallClock(),
            )
        }

        suspend fun watch(id: String) = player(id) { link, n ->
            gameSpectate(
                link, raftConfig = raft(n), presenceClock = test.monotonic(), presenceRandom = Random(n), presenceWallClock = test.virtualWallClock(),
            )
        }

        /** For a player that the app seats itself, with `changeMembershipWithRetry`. */
        suspend fun founder(id: String, voters: Set<String>) = player(id) { link, n ->
            gameNode(link, voterIds = voters.map(::NodeId).toSet(), storage = InMemoryRaftStorage(), raftConfig = raft(n))
        }

        /** Everything takes [slow] to reach this player. */
        private suspend fun player(id: String, slow: Duration = ZERO, enter: suspend CoroutineScope.(FaultySeam, Long) -> GameSession): Player {
            val n = ++seed
            val parent = test.backgroundScope.coroutineContext
            val scope = CoroutineScope(parent + SupervisorJob(parent.job))
            val seam = loom.weave(Rendezvous.Existing(InMemoryTag(id), selfId = PeerId(id)))
            val link = FaultySeam(Link(seam, slow, test.testScheduler), scope)
            return Player(id, link, scope, scope.async { scope.enter(link, n) })
        }

        private fun raft(seed: Long) =
            RaftConfig(150.milliseconds, 300.milliseconds, 50.milliseconds, expectVirtualTime = true, random = Random(seed))

        /** [by] makes a move, and each of [on] has it committed in time. */
        fun assertAMoveReaches(by: Player, on: List<Player>) {
            val move = test.backgroundScope.async { by.node.propose(byteArrayOf(1)).index }
            test.advance(10.seconds)
            assertTrue(move.isCompleted, "${by.id}'s move waits: ${on.map(::seen)}")
            val at = move.getCompleted()
            assertAll(*on.map { { assertTrue(it.node.commitIndex.value >= at, "${it.id} has not got the move at $at: ${seen(it)}") } }.toTypedArray())
        }

        private fun seen(p: Player) = "${p.id} leader=${p.node.leader.value?.value} commit=${p.node.commitIndex.value} voters=${p.voters}"
    }

    private fun table(body: suspend Table.() -> Unit) = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) { Table(this).body() }

    /** Four seats. v's link is down while x leaves and w takes that seat. */
    private suspend fun Table.wTookASeatWhileVWasAway(): List<Player> {
        val h = host("h", seats = 4)
        val v = join("v")
        val x = join("x")
        val y = join("y")
        test.advance(3.seconds)
        v.link.partition()
        x.session.leave()
        test.advance(1.seconds)
        x.dies()
        val w = join("w")
        test.advance(3.seconds)
        assertAll(
            { assertEquals(setOf("h", "v", "y", "w"), h.voters, "the rig: w has the seat") },
            { assertEquals(setOf("h", "v", "x", "y"), v.voters, "the rig: v has not heard of it") },
        )
        return listOf(h, v, y, w)
    }

    @Test
    fun theNewPlayerLeads() = table {
        val (h, v, y, w) = wTookASeatWhileVWasAway()
        h.node.transferLeadership(NodeId("w"))
        test.advance(1.seconds)
        v.link.heal()
        test.advance(1.seconds) // until then v sends its move to the old leader, and is told to try again
        assertAMoveReaches(by = v, on = listOf(h, v, y, w))
        assertEquals("w", v.node.leader.value?.value, "and w still leads")
    }

    /** Three of four seats are here, so v has to count. */
    @Test
    fun theNewPlayerLeadsAndTheHostHasDied() = table {
        val (h, v, y, w) = wTookASeatWhileVWasAway()
        h.node.transferLeadership(NodeId("w"))
        test.advance(1.seconds)
        h.dies()
        v.link.heal()
        assertAMoveReaches(by = w, on = listOf(v, y, w))
    }

    /** The app moves the host out and in again with `changeMembership`. d has joined meanwhile, and leads. */
    private fun theHostComesBack(itRestarts: Boolean) = table {
        val disk = InMemoryRaftStorage()
        val h = host("h", seats = 3, storage = disk)
        val b = join("b")
        val c = join("c")
        test.advance(3.seconds)
        h.node.transferLeadership(NodeId("b"))
        test.advance(1.seconds)
        b.seats("b", "c")
        if (itRestarts) h.dies()
        val d = founder("d", voters = setOf("b", "c", "d"))
        test.advance(100.milliseconds)
        b.seats("b", "c", "d")
        b.node.transferLeadership(NodeId("d"))
        test.advance(1.seconds)
        val back = if (itRestarts) join("h", storage = disk).also { test.advance(100.milliseconds) } else h
        assertTrue(disk.entries(0L).none { it.config?.new?.voters.orEmpty().contains(NodeId("d")) }, "the rig: the host has never heard of d")
        d.seats("b", "c", "d", "h")
        assertAMoveReaches(by = d, on = listOf(back, b, c, d))
    }

    private suspend fun Player.seats(vararg ids: String) {
        val all = ids.map(::NodeId).toSet()
        val now = node.membership.value.voters
        if ((all - now).isNotEmpty()) node.changeMembership(ClusterConfig(now, all - now))
        node.changeMembershipWithRetry(ClusterConfig(all))
    }

    @Test
    fun theHostComesBackWithItsSessionRunning() = theHostComesBack(itRestarts = false)

    @Test
    fun theHostComesBackWithItsStorage() = theHostComesBack(itRestarts = true)

    /** Nobody can reach a when it takes its place at the table, and the host needs no word from it to go on (#4906). */
    @Test
    fun aPlayerThatIsAwayGetsItsSeatOnceItAnswers() = table {
        val h = host("h", seats = 3)
        val a = join("a").also { it.link.partition() }
        test.advance(1.seconds)
        val b = join("b")
        test.advance(3.seconds)
        assertAMoveReaches(by = h, on = listOf(h, b))
        assertEquals(setOf("h", "b"), h.voters, "a has no vote while it is away")
        a.link.heal()
        test.advance(1.seconds)
        assertAMoveReaches(by = a, on = listOf(h, a, b))
        assertEquals(setOf("h", "a", "b"), h.voters)
    }

    /**
     * Two players on slow links read a long log. Meanwhile somebody comes to watch every 300 ms, and goes again, so by the time
     * a slow player has answered, the group has changed twice. None of that is about who votes.
     */
    @Test
    fun slowPlayersGetTheirSeatsWhileSpectatorsComeAndGo() = table {
        val h = host("h", seats = 5)
        val b = join("b")
        val c = join("c")
        test.advance(1.seconds)
        repeat(40) { h.node.propose(ByteArray(3_000)) }
        val slow = listOf("d", "e").map { join(it, slow = 800.milliseconds) }
        val watchers = mutableListOf<Player>()
        repeat(40) {
            watchers += watch("s$it")
            test.advance(300.milliseconds)
            watchers.last().dies()
        }
        assertAll(
            { assertTrue(watchers.count { it.isIn } > 30, "the rig: they were let in to watch") },
            { assertEquals(setOf("h", "b", "c", "d", "e"), h.voters) },
        )
        assertAMoveReaches(by = h, on = listOf(h, b, c) + slow)
    }

    /** It takes d two seconds to answer anything. The host seats e first, and asks d again. */
    @Test
    fun aPlayerThatNeedsTwoSecondsToAnswerGetsItsSeat() = table {
        val h = host("h", seats = 4)
        val b = join("b")
        test.advance(1.seconds)
        val d = join("d", slow = 2.seconds)
        test.advance(100.milliseconds)
        val e = join("e")
        test.advance(1.seconds)
        val soon = h.voters
        test.advance(5.seconds)
        assertAll(
            { assertEquals(setOf("h", "b", "e"), soon, "e did not wait for d") },
            { assertEquals(setOf("h", "b", "d", "e"), h.voters) },
        )
        assertAMoveReaches(by = d, on = listOf(h, b, d, e))
    }

    /** a waits as a learner, and learners read the game. With the last seat gone it has nothing to wait for. */
    @Test
    fun aPlayerThatIsAwayUntilTheLastSeatIsGoneReadsNoGame() = table {
        fun ids(vararg names: String) = names.map(::NodeId).toSet()
        val h = host("h", seats = 3)
        val b = join("b")
        test.advance(1.seconds)
        join("a").link.partition()
        test.advance(1.seconds)
        val waiting = h.node.membership.value
        val c = join("c")
        test.advance(3.seconds)
        assertAMoveReaches(by = h, on = listOf(h, b, c))
        assertAll(
            { assertEquals(ClusterConfig(ids("h", "b"), ids("a")), waiting, "a waits for a seat") },
            { assertEquals(ClusterConfig(ids("h", "b", "c")), h.node.membership.value) },
        )
    }

    /**
     * d has a long log to read, and e takes the last seat meanwhile. d is told that there is none, and does not sit at the table
     * without a vote.
     */
    private fun theLastSeatGoesToAFasterPlayer(slow: Duration) = table {
        val h = host("h", seats = 4)
        join("b")
        join("c")
        test.advance(1.seconds)
        repeat(40) { h.node.propose(ByteArray(3_000)) }
        val d = join("d", slow = slow)
        test.advance(200.milliseconds)
        val e = join("e")
        test.advance(20.seconds)
        assertAll(
            { assertEquals(setOf("h", "b", "c", "e"), h.voters) },
            { assertEquals("a seat", e.outcome) },
            { assertIs<RosterFullException>(d.outcome) },
        )
    }

    @Test
    fun theLastSeatGoesToAPlayerWhoIsFasterThan300ms() = theLastSeatGoesToAFasterPlayer(300.milliseconds)

    @Test
    fun theLastSeatGoesToAPlayerWhoIsFasterThan800ms() = theLastSeatGoesToAFasterPlayer(800.milliseconds)

    @Test
    fun theLastSeatGoesToAPlayerWhoIsFasterThanTwoSeconds() = theLastSeatGoesToAFasterPlayer(2.seconds)

    /** The app cuts a snapshot after each move, and there is a move every 200 ms. */
    @Test
    fun aSlowPlayerGetsItsSeatWhileTheHostCompactsAsItGoes() = table {
        val h = host("h", seats = 3)
        join("b")
        test.advance(1.seconds)
        test.backgroundScope.launch {
            while (true) {
                h.node.snapshots.value = Snapshot(h.node.propose(ByteArray(50)).index, ByteArray(200))
                delay(200.milliseconds)
            }
        }
        test.advance(2.seconds)
        val floor = h.node.compactionFloor.value
        val d = join("d", slow = 500.milliseconds)
        test.advance(10.seconds)
        assertAll(
            { assertTrue(h.node.compactionFloor.value > floor + 20, "the rig: the host compacts") },
            { assertEquals(setOf("h", "b", "d"), h.voters) },
            { assertEquals("a seat", d.outcome) },
        )
    }

    private companion object {
        val LIVENESS = HeartbeatConfig(interval = 500.milliseconds, timeout = 2.seconds, reconnectWindow = 60.seconds)
    }
}
