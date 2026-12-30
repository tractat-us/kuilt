@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.game

import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.liveness.HeartbeatConfig
import us.tractat.kuilt.raft.LeadershipLostException
import us.tractat.kuilt.raft.RaftRole
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/**
 * A place in the gallery belongs to a spectator until he takes a seat or is gone for good (#4837).
 *
 * The host is the one that knows both: it seats him, and it sees his link. Gone for good means what it means for a
 * voter: longer than the reconnect window.
 */
class GalleryPlaceTest {

    @Test
    fun `a spectator who comes back to play gets the open seat and leaves his place to the next`() = atTheTable {
        // He is there before the host. A spectator who comes while a seat is open can be given it (#3693).
        val old = start("xavier", watch())
        advance(1.seconds)
        val host = tableOf(3)
        assertEquals(setOf("xavier"), host.gallery(), "rig: he is in the gallery")
        old.dies()
        val xavier = start("xavier", join())
        advance(SETTLED)
        val seated = host.voters()
        val outcome = xavier.outcome()
        val wanda = start("wanda", watch())
        advance(SETTLED)

        assertAll(
            { assertEquals(IN_GAME, outcome) },
            { assertEquals(setOf("host", "yan", "xavier"), seated) },
            { assertEquals(IN_GAME, wanda.outcome()) },
            { assertEquals(setOf("wanda"), host.gallery()) },
        )
    }

    /** With every seat taken there is nothing to give him. He is still in the gallery if he comes back to watch. */
    @Test
    fun `a spectator who finds no open seat keeps his place`() = atTheTable {
        val host = tableOf(2)
        val old = start("xavier", watch())
        advance(1.seconds)
        old.dies()
        val player = start("xavier", join())
        advance(SETTLED)

        assertAll(
            { assertEquals("RosterFullException", player.outcome()) },
            { assertEquals(setOf("host", "yan"), host.voters()) },
            { assertEquals(setOf("xavier"), host.gallery()) },
        )
    }

    /** The gallery is full and has turned Wanda away, so its place coming free has to open it again. */
    @Test
    fun `a spectator who is gone for good leaves his place to the next`() = atTheTable {
        val host = tableOf(2)
        val xavier = start("xavier", watch())
        advance(1.seconds)
        val refused = start("wanda", watch())
        advance(1.seconds)
        assertEquals("SpectatorsClosedException", refused.outcome(), "rig: the gallery is full")
        refused.dies()
        xavier.dies()
        advance(PAST_THE_WINDOW)
        val emptied = host.gallery()
        val wanda = start("wanda", watch())
        advance(SETTLED)

        assertAll(
            { assertEquals(emptySet(), emptied, "the host stops sending him the game") },
            { assertEquals(IN_GAME, wanda.outcome()) },
            { assertEquals(setOf("wanda"), host.gallery()) },
        )
    }

    @Test
    fun `a spectator who is back within the window keeps his place`() = atTheTable {
        val host = tableOf(2)
        repeat(3) { round ->
            val xavier = start("xavier", watch())
            advance(1.seconds)
            assertEquals(IN_GAME, xavier.outcome(), "round $round")
            assertEquals(setOf("xavier"), host.gallery(), "round $round")
            xavier.dies()
            advance(fastLivenessConfig().reconnectWindow * 0.9)
        }
        assertEquals(setOf("xavier"), host.gallery(), "each absence is counted by itself")
        advance(PAST_THE_WINDOW)
        assertEquals(emptySet(), host.gallery(), "and the last one is for good")
    }

    /** As for a seat: a host with no liveness configuration never decides that somebody is gone. */
    @Test
    fun `without a liveness configuration his place is kept`() = atTheTable(livenessConfig = null) {
        val host = tableOf(2)
        val xavier = start("xavier", watch())
        advance(1.seconds)
        xavier.dies()
        advance(SETTLED)

        assertEquals(setOf("xavier"), host.gallery())
    }

    /** The change that frees the place is lost with the leadership. It is made again once the host leads. */
    @Test
    fun `a removal that fails with the leadership is made again`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val table = riggedTable(seatCount = 2, seated = 2, ReturnPolicy.FullMembership, maxSpectators = 1) { raw, seed -> livePeer(raw, seed) }
            val seam = table.loom.join(InMemoryTag("xavier"))
            val xavier = spectatingPeer(seam, seed = 7L)
            advance(FRAME_TIME)
            assertEquals(setOf(xavier), table.node.membership.value.learners, "rig: he is in the gallery")

            table.node.loseTheLeadOnNextChange(LeadershipLostException("lost"))
            seam.close()
            advance(PAST_THE_WINDOW)
            val whileFollowing = table.node.membership.value.learners
            table.node.setRole(RaftRole.Leader)
            advance(SETTLED)

            assertAll(
                { assertEquals(setOf(xavier), whileFollowing, "rig: the change failed") },
                { assertEquals(emptySet(), table.node.membership.value.learners) },
                { table.hostScope.assertSurvived() },
            )
        }

    private fun atTheTable(livenessConfig: HeartbeatConfig? = fastLivenessConfig(), body: suspend PeerTable.() -> Unit) =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) { PeerTable(this, livenessConfig, raftConfig = ::calmRaftConfig).body() }

    /** The host and Yan are seated, with room for one spectator. With three [seats] one is open. */
    private suspend fun PeerTable.tableOf(seats: Int): Life {
        val host = start("host", host(peerCount = seats, spectators = 1))
        start("yan", join())
        advance(1.seconds)
        return host
    }
}
