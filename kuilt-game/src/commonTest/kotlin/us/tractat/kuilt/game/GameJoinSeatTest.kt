@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.game

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.raft.InMemoryRaftStorage
import us.tractat.kuilt.raft.NodeId
import us.tractat.kuilt.raft.RaftStorage
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * [gameJoin] returns only to a player who has a seat (#4921).
 *
 * A Raft node's role reads `Follower` until the node has read its storage, and only then `Learner`. So a
 * store that takes a moment, as every store on a disk does, made [gameJoin] take a player for seated
 * before any host had answered. [SlowToOpen] is that store; with [InMemoryRaftStorage] alone virtual time
 * hides the moment, because the node reads it before anyone looks at the role.
 */
class GameJoinSeatTest {

    @Test
    fun `a player whose store is slow is not seated when no host answers`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val (_, seam) = seats(InMemoryLoom(), 2)

            assertFailsWith<JoinTimeoutException>("nobody hosts this game") {
                join(seam, seed = 2L, storage = SlowToOpen(InMemoryRaftStorage()), timeout = 1.seconds)
            }
        }

    @Test
    fun `a player whose store is slow is turned away from a full roster`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val table = fullTable()

            assertFailsWith<RosterFullException>("all three seats are taken") {
                join(table.connect("zara"), seed = 8L, storage = SlowToOpen(InMemoryRaftStorage()))
            }
        }

    @Test
    fun `a player whose store is slow has the seat when the join returns`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val (hostSeam, seam) = seats(InMemoryLoom(), 2)
            val host = async { host(hostSeam, peerCount = 2) }

            val joined = within("the player is seated") {
                join(seam, seed = 2L, storage = SlowToOpen(InMemoryRaftStorage()))
            }

            assertTrue(NodeId(seam.selfId.value) in joined.node.membership.value.voters, "the join waited for the seat")
            within("the host returns") { host.await() }
        }

    @Test
    fun `an evicted player who kept the log is turned away once the seat is taken`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val table = fullTable()
            table.replaceXavier()

            assertFailsWith<RosterFullException>("Yasmin has the seat that the kept log still gives to Xavier") {
                join(table.reconnectXavier(), seed = 9L, storage = table.xavierStorage)
            }
        }

    @Test
    fun `an evicted player who lost the log is turned away once the seat is taken`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val table = fullTable()
            table.replaceXavier()

            assertFailsWith<RosterFullException>("Yasmin has the seat") {
                join(table.reconnectXavier(), seed = 9L, storage = InMemoryRaftStorage())
            }
        }

    /** The host seats nobody again whom it has evicted, once the roster was full. */
    @Test
    fun `an evicted player who kept the log is not seated by it when the seat stays open`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val table = fullTable()
            table.evictXavier()

            assertFailsWith<JoinTimeoutException>("the seat is open, but not for Xavier") {
                join(table.reconnectXavier(), seed = 9L, storage = table.xavierStorage, timeout = 1.seconds)
            }
        }

    @Test
    fun `a player who kept the log and is back in time still has the seat`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val table = fullTable()
            comesBackSeated(table, table.xavierStorage)
        }

    @Test
    fun `a player who lost the log and is back in time still has the seat`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) { comesBackSeated(fullTable(), InMemoryRaftStorage()) }

    @Test
    fun `an evicted player who kept the log is seated again while the roster was never full`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val table = tableWithASeatToSpare()
            table.evictXavier()
            comesBackSeated(table, table.xavierStorage, leaves = false)
        }

    @Test
    fun `an evicted player who lost the log is seated again while the roster was never full`() =
        runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) {
            val table = tableWithASeatToSpare()
            table.evictXavier()
            comesBackSeated(table, InMemoryRaftStorage(), leaves = false)
        }

    private suspend fun TestScope.comesBackSeated(table: Table, storage: RaftStorage, leaves: Boolean = true) {
        if (leaves) table.disconnectXavier()

        val joined = within("Xavier is seated") { join(table.reconnectXavier(), seed = 9L, storage = storage) }

        assertAll(
            { assertTrue(table.xavier in table.host.node.membership.value.voters, "the host counts him in") },
            { assertTrue(table.xavier in joined.node.membership.value.voters, "and so does his own node") },
            { assertEquals(table.host.node.leader.value, joined.node.leader.value, "which has heard from the host") },
        )
    }

    /** A host and two seated players, Ada and Xavier. */
    private inner class Table(
        private val test: TestScope,
        private val loom: InMemoryLoom,
        val host: GameSession,
        private val xavierSeam: Seam,
        private val xavierScope: CoroutineScope,
        val xavierStorage: RaftStorage,
    ) {
        val xavier = NodeId(xavierSeam.selfId.value)

        suspend fun connect(name: String): Seam = loom.join(InMemoryTag(name))

        suspend fun reconnectXavier(): Seam =
            loom.weave(Rendezvous.Existing(InMemoryTag("xavier-again"), selfId = PeerId(xavier.value)))

        suspend fun disconnectXavier() {
            xavierScope.cancel()
            xavierSeam.close()
        }

        /** Xavier's device is gone for longer than the host waits. */
        suspend fun evictXavier() {
            disconnectXavier()
            test.advance(PAST_THE_WINDOW)
            assertTrue(xavier !in host.node.membership.value.voters, "rig: Xavier is evicted")
        }

        suspend fun replaceXavier() {
            evictXavier()
            within("rig: Yasmin takes the seat") { test.join(connect("yasmin"), seed = 7L) }
            val presence = assertNotNull(host.lobbyPresence, "rig: the host publishes presence")
            within("rig: the roster is full again") { presence.admissionClosed.filterNotNull().first() }
            assertEquals(GAME_SIZE, host.node.membership.value.voters.size, "rig: three are seated")
        }
    }

    private suspend fun TestScope.fullTable(): Table = table(GAME_SIZE, ReturnPolicy.FullMembership)

    private suspend fun TestScope.tableWithASeatToSpare(): Table = table(GAME_SIZE + 1, ReturnPolicy.Quorum)

    private suspend fun TestScope.table(peerCount: Int, returnAt: ReturnPolicy): Table {
        val loom = InMemoryLoom()
        val (hostSeam, adaSeam, xavierSeam) = seats(loom, GAME_SIZE)
        val xavierScope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext.job))
        val xavierStorage = InMemoryRaftStorage()
        val host = async { host(hostSeam, peerCount, returnAt) }
        val ada = async { join(adaSeam, seed = 2L) }
        val xavier = async { join(xavierSeam, seed = 3L, storage = xavierStorage, scope = xavierScope) }
        val session = within("rig: the host returns") { host.await() }
        within("rig: Ada is seated") { ada.await() }
        within("rig: Xavier is seated") { xavier.await() }
        advance(FRAME_TIME * 20)
        return Table(this, loom, session, xavierSeam, xavierScope, xavierStorage)
    }

    private suspend fun TestScope.join(
        seam: Seam,
        seed: Long,
        storage: RaftStorage = InMemoryRaftStorage(),
        timeout: Duration = DEFAULT_JOIN_ADMISSION_TIMEOUT,
        scope: CoroutineScope = backgroundScope,
    ): GameSession = scope.gameJoin(
        seam,
        storage = storage,
        raftConfig = fastRaftConfig(seed),
        joinAdmissionTimeout = timeout,
        presenceClock = monotonic(),
        presenceRandom = Random(seed),
        presenceWallClock = virtualWallClock(),
    )

    private suspend fun TestScope.host(
        seam: Seam,
        peerCount: Int,
        returnAt: ReturnPolicy = ReturnPolicy.FullMembership,
    ): GameSession = backgroundScope.gameHost(
        seam,
        peerCount = peerCount,
        returnAt = returnAt,
        raftConfig = fastRaftConfig(seed = 1L),
        livenessConfig = fastLivenessConfig(),
        clock = clock(),
        presenceClock = monotonic(),
        presenceRandom = Random(1L),
    )

    private suspend fun <T : Any> within(what: String, block: suspend () -> T): T =
        withTimeoutOrNull(WAIT_BOUND) { block() } ?: fail("$what, within $WAIT_BOUND of virtual time")

    /** A store whose first read takes a moment. */
    private class SlowToOpen(private val store: RaftStorage) : RaftStorage by store {
        override suspend fun term(): Long {
            delay(5.milliseconds)
            return store.term()
        }
    }

    private companion object {
        const val GAME_SIZE = 3
        val WAIT_BOUND: Duration = 5.seconds
    }
}
