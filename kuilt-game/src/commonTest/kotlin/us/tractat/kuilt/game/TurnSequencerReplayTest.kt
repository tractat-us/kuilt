package us.tractat.kuilt.game

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.builtins.serializer
import us.tractat.kuilt.raft.Snapshot
import us.tractat.kuilt.raft.test.MultiNodeRaftSim
import us.tractat.kuilt.raft.test.raftSimTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/**
 * [TurnSequencer.eventsFrom] over a **real** raft node (#2972).
 *
 * Not over `FakeRaftNode`: its `committed` buffers and replays entries from before the collector
 * arrived, so an `eventsFrom` that wrongly read the live stream would still pass there.
 *
 * One voter, so an entry commits as soon as the node's own loop handles it, and each race below is
 * forced by the order things enter that loop. Index 1 is the election no-op, so turns start at 2.
 */
class TurnSequencerReplayTest {

    @Test
    fun entriesCommittedBeforeTheSubscriptionArriveOnceEachInOrder() = raftSimTest(n = 1) { sim ->
        val game = sim.awaitGame()
        val proposed = listOf(10, 20, 30).map { game.propose(it) }

        val replayed = game.eventsFrom(1L).arrivals(3)

        assertEquals(proposed.map { TurnEvent.Committed(it) }, replayed)
    }

    @Test
    fun replayStartsAtFromIndex() = raftSimTest(n = 1) { sim ->
        val game = sim.awaitGame()
        val proposed = listOf(10, 20, 30).map { game.propose(it) }

        val replayed = game.eventsFrom(proposed[1].index).arrivals(2)

        assertEquals(proposed.drop(1).map { TurnEvent.Committed(it) }, replayed)
    }

    /** The commit lands while the replay is still being delivered, so only the live tail carries it. */
    @Test
    fun aCommitDuringTheReplayIsNotLost() = raftSimTest(n = 1) { sim ->
        val game = sim.awaitGame()
        game.propose(10)
        game.propose(20)

        val raced = mutableListOf<IndexedAction<Int>>()
        val seen = game.eventsFrom(1L)
            .onEach { if (raced.isEmpty()) raced += game.propose(30) }
            .arrivals(3)

        assertEquals(listOf(10, 20, 30), seen.actions())
        assertEquals(TurnEvent.Committed(raced.single()), seen.last())
    }

    /**
     * The proposal is queued ahead of the subscription and commits after it, so the entry is in the
     * replayed prefix **and** in the live tail. The turn after it proves the tail moved on.
     */
    @Test
    fun aCommitInBothTheReplayAndTheTailArrivesOnce() = raftSimTest(n = 1) { sim ->
        val game = sim.awaitGame()
        game.propose(10)
        val node = sim.nodes.values.single()
        val committedBefore = node.commitIndex.value

        val racing = async(start = CoroutineStart.UNDISPATCHED) { game.propose(20) }
        val seen = async(start = CoroutineStart.UNDISPATCHED) { game.eventsFrom(1L).arrivals(3) }
        assertEquals(committedBefore, node.commitIndex.value, "nothing may commit before the subscription")
        racing.await()
        game.propose(30)

        assertEquals(listOf(10, 20, 30), seen.await().actions())
    }

    /** What a restarted host does: a new process, the same storage, and an empty game to rebuild. */
    @Test
    fun aRestartedNodeReplaysTheTurnsFromItsLog() = raftSimTest(n = 1) { sim ->
        val before = sim.awaitGame()
        val proposed = listOf(10, 20, 30).map { before.propose(it) }
        val id = sim.nodes.keys.single()
        sim.crash(id)
        sim.restart(id)

        val replayed = TurnSequencer(sim.nodes.getValue(id), Int.serializer()).eventsFrom(1L).arrivals(3)

        assertEquals(proposed.map { TurnEvent.Committed(it) }, replayed)
    }

    @Test
    fun belowTheCompactionFloorAResetComesBeforeTheTurnsAboveIt() = raftSimTest(n = 1) { sim ->
        val game = sim.awaitGame()
        val proposed = listOf(10, 20, 30).map { game.propose(it) }
        val floor = proposed[1].index
        sim.compactThrough(Snapshot(floor, byteArrayOf(7)))

        val seen = async(start = CoroutineStart.UNDISPATCHED) { game.eventsFrom(1L).arrivals(3) }
        sim.settle()
        val live = game.propose(40)

        val events = seen.await()
        val reset = assertIs<TurnEvent.Reset>(events.first(), "a consumer must reset before it applies a turn")
        assertEquals(floor, reset.snapshot.throughIndex)
        assertContentEquals(byteArrayOf(7), reset.snapshot.state)
        assertEquals(listOf(proposed[2], live).map { TurnEvent.Committed(it) }, events.drop(1))
    }

    /** Resuming just past the floor needs no reset: the consumer already holds everything below it. */
    @Test
    fun aboveTheCompactionFloorThereIsNoReset() = raftSimTest(n = 1) { sim ->
        val game = sim.awaitGame()
        val proposed = listOf(10, 20, 30).map { game.propose(it) }
        val floor = proposed[1].index
        sim.compactThrough(Snapshot(floor, byteArrayOf(7)))

        assertEquals(listOf(TurnEvent.Committed(proposed[2])), game.eventsFrom(floor + 1).arrivals(1))
    }

    private suspend fun MultiNodeRaftSim.awaitGame(): TurnSequencer<Int> =
        TurnSequencer(awaitLeader(), Int.serializer())

    private suspend fun MultiNodeRaftSim.compactThrough(snapshot: Snapshot) {
        val node = nodes.values.single()
        node.snapshots.value = snapshot
        awaitTrue("compaction through ${snapshot.throughIndex}") {
            node.compactionFloor.value == snapshot.throughIndex
        }
    }

    /**
     * The first [count] events, or fewer if no more come. The bound is virtual time, so a turn that is
     * never delivered fails the assertion at once, with the turns that did arrive in its message.
     */
    private suspend fun Flow<TurnEvent<Int>>.arrivals(count: Int): List<TurnEvent<Int>> = buildList {
        withTimeoutOrNull(1.seconds) { this@arrivals.take(count).collect { add(it) } }
    }

    private fun List<TurnEvent<Int>>.actions(): List<Int> =
        map { assertIs<TurnEvent.Committed<Int>>(it).indexed.action }
}
