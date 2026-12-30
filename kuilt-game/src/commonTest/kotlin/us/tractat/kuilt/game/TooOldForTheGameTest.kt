@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.game

import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.fabric.hubMesh
import us.tractat.kuilt.raft.ClusterConfig
import us.tractat.kuilt.raft.Committed
import us.tractat.kuilt.raft.InMemoryRaftStorage
import us.tractat.kuilt.raft.LogEntry
import us.tractat.kuilt.raft.LogNeedsUpdateException
import us.tractat.kuilt.raft.NodeId
import us.tractat.kuilt.raft.NotLeaderException
import us.tractat.kuilt.raft.RaftStorage
import us.tractat.kuilt.raft.Snapshot
import us.tractat.kuilt.raft.StoredSnapshot
import us.tractat.kuilt.raft.test.FakeRaftNode
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import us.tractat.kuilt.test.fabric.InMemoryConnectionSource
import us.tractat.kuilt.test.fabric.connectionPair
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * Somebody whose kuilt is too old to read the game still gets his session, since that is where his app sees that it has to ask for an update (#4572).
 *
 * Such a node's commit index stays at zero, and for a while the whole group may show no leader. Both were once taken for a host that has not answered.
 *
 * A newer kuilt does not exist yet. So the host here has a store that says of everything in it that it needs one, which is what the host sends.
 */
class TooOldForTheGameTest {

    @Test
    fun `a new spectator whose first message is a snapshot that he cannot read`() = playing { table ->
        val zed = table.spectator("zed")

        assertAll(
            { assertEquals(IN_GAME, zed.outcome()) },
            { assertTrue(zed.node().needsUpdate.value) },
            { assertEquals(0L, zed.node().commitIndex.value, "rig: his app was given nothing") },
        )
    }

    @Test
    fun `a spectator who comes back to a gallery that is marked closed`() = playing { table ->
        val store = InMemoryRaftStorage()
        val before = table.spectator("zed", store, waits = FRAME_TIME * 20)
        assertEquals(IN_GAME, before.outcome(), "rig: he watches")
        before.dies()
        assertEquals("SpectatorsClosedException", table.spectator("yan", waits = FRAME_TIME * 20).outcome(), "rig: the gallery is marked closed")
        assertTrue("zed" in table.host.gallery(), "rig: he still has his place")

        val zed = table.spectator("zed", store)

        assertAll(
            { assertEquals(IN_GAME, zed.outcome()) },
            { assertTrue(zed.node().needsUpdate.value) },
        )
    }

    /** The voters are taken from the snapshot all the same, so he sees his seat. */
    @Test
    fun `a new player whose first message is a snapshot that he cannot read`() = playing(peerCount = 3) { table ->
        val bob = table.peers.start("bob", table.peers.join())
        table.peers.advance(SETTLED)

        assertAll(
            { assertEquals(IN_GAME, bob.outcome()) },
            { assertTrue("bob" in table.host.voters()) },
            { assertTrue(bob.node().needsUpdate.value) },
            { assertEquals(0L, bob.node().commitIndex.value, "rig: his app was given nothing") },
        )
    }

    /** Here the device that hosts is the old one. No node of it will ever lead with that store, so [gameHost] would wait for good. */
    @Test
    fun `a host who comes back too old for the game is told so and goes on with it once updated`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val peers = PeerTable(this)
            val store = InMemoryRaftStorage()
            suspend fun hosts(storage: RaftStorage) = peers.start("host", peers.host(peerCount = 1, storage = storage)).also { peers.advance(SETTLED) }
            val before = hosts(store)
            val a = before.node().propose("a".encodeToByteArray())
            before.dies()
            store.appendEntries(listOf(LogEntry(index = a.index + 1, term = a.term, command = "X".encodeToByteArray(), needs = 1)))

            val old = hosts(store)
            old.dies()
            val updated = hosts(ReadByANewerKuilt(store))
            updated.node().propose("b".encodeToByteArray())

            val game = mutableListOf<String>()
            val collector = launch { updated.node().committedFrom(1L).collect { if (it is Committed.Entry) game += it.entry.command.decodeToString() } }
            peers.advance(FRAME_TIME)
            collector.cancel()
            assertAll(
                { assertEquals("LogNeedsUpdateException", old.outcome()) },
                { assertEquals(listOf("a", "X", "b"), game, "nothing of the game is lost") },
            )
        }

    /** The app gets an exception and no session, so it has nothing to close the node with. It may close its store next. */
    @Test
    fun `a host who was told so writes nothing more and is not the host any longer`() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val peers = PeerTable(this)
        val store = CountsWrites(tooNew())
        val old = peers.start("host", peers.host(peerCount = 2, storage = store))
        peers.advance(10.milliseconds)
        assertEquals("LogNeedsUpdateException", old.outcome())
        val writes = store.writes
        peers.advance(10.seconds)
        val another = peers.start("zed", peers.host(peerCount = 1))
        peers.advance(SETTLED)

        assertAll(
            { assertEquals(writes, store.writes) },
            { assertEquals(IN_GAME, another.outcome(), "zed can host") },
        )
    }

    /**
     * An app may close its store as soon as it has the exception. A closed node still writes what was on its way to it, and fails a later request once that is
     * done (`EngineTeardownTest`).
     */
    @Test
    fun `a host is told so only once his node has written the last of it`() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val node = FakeRaftNode(selfId = NodeId("host")).apply { setNeedsUpdate(true) }
        node.readIndexBehavior = {
            delay(100.milliseconds)
            throw NotLeaderException("node is closed")
        }
        val peers = PeerTable(this)
        val old = peers.start("host", peers.host(peerCount = 1, placement = ConsensusPlacement.preBuilt(node)))
        peers.advance(90.milliseconds)
        val outcomeBefore = old.outcome()
        peers.advance(1.seconds)

        assertAll(
            { assertEquals("still waiting", outcomeBefore) },
            { assertEquals("LogNeedsUpdateException", old.outcome()) },
        )
    }

    /** He is on a bad link. What he has to know is still that he must update. */
    @Test
    fun `a host whose link goes while his log is read is told so too`() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val peers = PeerTable(this)
        val stored = tooNew()
        val slow = object : RaftStorage by stored {
            override suspend fun term(): Long = stored.term().also { delay(100.milliseconds) }
        }
        val old = peers.start("host", peers.host(peerCount = 1, storage = slow))
        peers.advance(50.milliseconds)
        assertEquals("still waiting", old.outcome(), "rig: his log is not read yet")
        old.seam.close()
        peers.advance(1.seconds)

        assertEquals("LogNeedsUpdateException", old.outcome())
    }

    /** These two make the link themselves, so the app has nothing to close it with either. */
    @Test
    fun `a host who was told so has no link left that the call made`() = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val clock = { Instant.fromEpochMilliseconds(testScheduler.currentTime) }
        val inner = InMemoryLoom()
        var room: Seam? = null
        val rooms = object : Loom {
            override fun capability() = inner.capability()
            override suspend fun weave(rendezvous: Rendezvous) = inner.weave(rendezvous).also { room = it }
        }
        assertFailsWith<LogNeedsUpdateException> {
            backgroundScope.gameHostedRoom(
                rooms, "game", peerCount = 1, storage = tooNew(), raftConfig = fastRaftConfig(1), clock = clock,
                random = Random(1), presenceClock = monotonic(), presenceRandom = Random(1),
            )
        }
        val source = InMemoryConnectionSource()
        val (hubEnd, clientEnd) = connectionPair()
        source.offer(hubEnd)
        val client = async { hubMesh(PeerId("ada"), listOf(clientEnd), StandardTestDispatcher(testScheduler), Random(2)) }
        assertFailsWith<LogNeedsUpdateException> {
            backgroundScope.gameHosted(
                PeerId("hub"), source, peerCount = 2, storage = tooNew(), raftConfig = fastRaftConfig(1), clock = clock,
                random = Random(1), presenceClock = monotonic(), presenceRandom = Random(1),
            )
        }
        testScheduler.advanceTimeBy(1.seconds)

        assertAll(
            { assertIs<SeamState.Torn>(room?.state?.value) },
            { assertEquals(setOf(PeerId("ada")), client.getCompleted().peers.value) },
        )
    }

    private suspend fun tooNew() = InMemoryRaftStorage().apply {
        saveTermAndVotedFor(1, null)
        appendEntries(listOf(LogEntry(index = 1, term = 1, command = "X".encodeToByteArray(), needs = 1)))
    }

    /** The whole group waits, so nobody shows a leader. The gallery is marked closed, and he has a place in it. */
    @Test
    fun `a spectator who comes back while the group waits for an update`() = playing { table ->
        table.spectator("zed")
        val node = waiting(ClusterConfig(voters = setOf(NodeId("host"), NodeId("ada")), learners = setOf(NodeId("yan"))), self = "yan")

        val yan = table.peers.start("yan", table.peers.watch(placement = ConsensusPlacement.preBuilt(node)))
        table.peers.advance(LONGER_THAN_THE_CALL_WAITS)

        assertAll(
            { assertNull(node.leader.value, "rig") },
            { assertEquals(IN_GAME, yan.outcome()) },
        )
    }

    @Test
    fun `a player who comes back to his seat while the group waits for an update`() = playing(peerCount = 3) { table ->
        val node = waiting(ClusterConfig(voters = setOf(NodeId("host"), NodeId("bob"))), self = "bob")

        val bob = table.peers.start("bob", table.peers.join(placement = ConsensusPlacement.preBuilt(node)))
        table.peers.advance(LONGER_THAN_THE_CALL_WAITS)

        assertEquals(IN_GAME, bob.outcome())
    }

    /** What a node shows that can read the log itself, in a group that waits. */
    private fun waiting(membership: ClusterConfig, self: String) =
        FakeRaftNode(selfId = NodeId(self), initialCommitIndex = 5, initialMembership = membership).apply { setGroupWaitsForUpdate(true) }

    /** The host and Ada play, there is one place in the gallery, and the log is a snapshot by now that needs a newer kuilt. */
    private fun playing(peerCount: Int = 2, test: suspend (Table) -> Unit) = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val table = Table(this)
        table.fill(peerCount)
        test(table)
    }

    private class Table(test: TestScope) {
        val peers = PeerTable(test)
        lateinit var host: Life

        suspend fun fill(peerCount: Int) {
            host = peers.start("host", peers.host(peerCount, spectators = 1, storage = FromANewerKuilt()))
            val ada = peers.start("ada", peers.join())
            peers.advance(1.seconds)
            assertEquals(listOf(IN_GAME, IN_GAME), listOf(host.outcome(), ada.outcome()), "rig: the game runs")
            val node = host.node()
            node.snapshots.value = Snapshot(node.commitIndex.value, byteArrayOf(1))
            peers.advance(FRAME_TIME)
            assertTrue(node.compactionFloor.value > 0L, "rig: the log is a snapshot")
        }

        suspend fun spectator(id: String, storage: RaftStorage = InMemoryRaftStorage(), waits: Duration = LONGER_THAN_THE_CALL_WAITS): Life =
            peers.start(id, peers.watch(storage)).also { peers.advance(waits) }
    }

    private class FromANewerKuilt(private val store: InMemoryRaftStorage = InMemoryRaftStorage()) : RaftStorage by store {
        override suspend fun loadSnapshot(): StoredSnapshot? = store.loadSnapshot()?.let { StoredSnapshot(it.meta.copy(needs = 1), it.state) }
    }

    private class CountsWrites(private val store: RaftStorage) : RaftStorage by store {
        var writes = 0
            private set

        override suspend fun saveTermAndVotedFor(term: Long, votedFor: NodeId?) = store.saveTermAndVotedFor(term, votedFor).also { writes++ }
        override suspend fun appendEntries(entries: List<LogEntry>) = store.appendEntries(entries).also { writes++ }
    }

    /** The store as a newer kuilt sees it, which can read all of it. */
    private class ReadByANewerKuilt(private val store: RaftStorage) : RaftStorage by store {
        override suspend fun entries(fromIndex: Long): List<LogEntry> = store.entries(fromIndex).map { it.copy(needs = 0) }
    }

    private companion object {
        val LONGER_THAN_THE_CALL_WAITS = 11.seconds
    }
}
