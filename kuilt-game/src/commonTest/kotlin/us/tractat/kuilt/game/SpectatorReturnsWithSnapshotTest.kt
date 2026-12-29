@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.game

import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.raft.InMemoryRaftStorage
import us.tractat.kuilt.raft.NodeId
import us.tractat.kuilt.raft.RaftStorage
import us.tractat.kuilt.raft.Snapshot
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A spectator who comes back with a stored snapshot waits for the host like any other (#4923).
 *
 * A node that restores a snapshot starts with the snapshot's index as its commit index. [gameSpectate] took a commit
 * index above zero for the host's answer, so Wendy was let in by her own store.
 *
 * She can still have her place while the gallery is marked closed, since the mark is for everybody. So the mark counts
 * only once no leader has spoken to her for an election timeout.
 */
class SpectatorReturnsWithSnapshotTest {

    @Test
    fun `she is not let in when the host is gone`() = returning { table, wendy ->
        table.host.dies()

        assertEquals("SpectateTimeoutException", wendy.comesBack().outcome(), "nobody is there to let her in")
    }

    @Test
    fun `she is turned away when somebody else has the place`() = returning { table, wendy ->
        table.peers.advance(PAST_THE_WINDOW)
        assertEquals(IN_GAME, table.watcher("zed").outcome(), "rig: Zed takes the place")

        assertEquals("SpectatorsClosedException", wendy.comesBack().outcome(), "the gallery has one place")
    }

    @Test
    fun `she is let in when she still has the place`() = returning { table, wendy ->
        val back = wendy.comesBack()

        assertLetIn(table, back)
    }

    @Test
    fun `she is let in when she lost the place and it is free`() = returning { table, wendy ->
        table.peers.advance(PAST_THE_WINDOW)
        assertTrue(WENDY !in table.host.gallery(), "rig: her place is given away")

        assertLetIn(table, wendy.comesBack())
    }

    @Test
    fun `she is let in when she still has the place and another was turned away`() = returning { table, wendy ->
        assertEquals("SpectatorsClosedException", table.watcher("zed").outcome(), "rig: the gallery is marked closed")
        assertTrue(WENDY in table.host.gallery(), "rig: she still has her place")

        assertLetIn(table, wendy.comesBack())
    }

    @Test
    fun `without a snapshot she is let in when she still has the place and another was turned away`() = returning { table, wendy ->
        assertEquals("SpectatorsClosedException", table.watcher("zed").outcome(), "rig: the gallery is marked closed")
        assertTrue(WENDY in table.host.gallery(), "rig: she still has her place")

        assertLetIn(table, wendy.comesBack(InMemoryRaftStorage()))
    }

    /** The host still speaks to him, as to every voter. That is no place in the gallery. */
    @Test
    fun `a player who comes back to watch is turned away from a closed gallery while he is seated`() = returning { table, _ ->
        assertEquals("SpectatorsClosedException", table.watcher("zed").outcome(), "rig: the gallery is marked closed")
        table.ada.dies()

        val ada = table.watcher(ADA)

        assertAll(
            { assertTrue(ADA in table.host.voters(), "rig: he is still seated") },
            { assertEquals("SpectatorsClosedException", ada.outcome()) },
        )
    }

    private fun assertLetIn(table: Table, back: Life) {
        assertEquals(IN_GAME, back.outcome(), "she is let in")
        assertAll(
            { assertTrue(WENDY in table.host.gallery(), "the host has her in the gallery") },
            { assertEquals(NodeId(HOST), back.node().leader.value, "and her node has heard from the host") },
        )
    }

    /** A game of two with one place in the gallery. Wendy has watched it, stored a snapshot, and lost her link. */
    private fun returning(test: suspend (Table, Wendy) -> Unit) = runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
        val table = Table(this)
        table.fill()
        val store = InMemoryRaftStorage()
        val life = table.watcher(WENDY, store)
        assertEquals(IN_GAME, life.outcome(), "rig: Wendy watches")
        val node = life.node()
        node.snapshots.value = Snapshot(node.commitIndex.value, byteArrayOf(1))
        table.peers.advance(FRAME_TIME)
        assertNotNull(store.loadSnapshot(), "rig: her snapshot is stored")
        life.dies()
        test(table, Wendy(table, store))
    }

    private class Table(test: TestScope) {
        val peers = PeerTable(test)
        lateinit var host: Life
        lateinit var ada: Life

        suspend fun fill() {
            host = peers.start(HOST, peers.host(peerCount = 2, spectators = 1))
            ada = peers.start(ADA, peers.join())
            peers.advance(1.seconds)
            assertEquals(listOf(IN_GAME, IN_GAME), listOf(host.outcome(), ada.outcome()), "rig: the game runs")
        }

        suspend fun watcher(id: String, storage: RaftStorage = InMemoryRaftStorage()): Life =
            peers.start(id, peers.watch(storage)).also { peers.advance(FRAME_TIME * 20) }
    }

    private class Wendy(private val table: Table, private val store: RaftStorage) {
        suspend fun comesBack(storage: RaftStorage = store): Life =
            table.watcher(WENDY, storage).also { table.peers.advance(LONGER_THAN_THE_CALL_WAITS) }
    }

    private companion object {
        const val HOST = "host"
        const val ADA = "ada"
        const val WENDY = "wendy"
        val LONGER_THAN_THE_CALL_WAITS = 11.seconds
    }
}
