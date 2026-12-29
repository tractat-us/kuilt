@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.game

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.test.TEST_WEDGE_BACKSTOP
import us.tractat.kuilt.test.assertAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * A peer that restarts under the same peer id is what its new run says it is, not what the old one said (#4828).
 *
 * The others keep the old run's presence entry, so the new run has to outrank it. Each test here goes through
 * [gameHost], [gameJoin] and [gameSpectate], where the old entry used to cost somebody a game. Each runs twice: once
 * with a wall clock that went on, and once with one that was set back between the two runs.
 */
class RestartedPeerTest {

    @Test
    fun `a peer that watched before the host came gets a seat when it returns to play`() = withEitherWallClock { back ->
        val yan = start("yan", join())
        val old = start("xavier", watch())
        advance(1.seconds)
        old.dies()
        val xavier = start("xavier", join(), clockSetBack = back)
        advance(1.seconds)
        val host = start("host", host(peerCount = 3))
        advance(SETTLED)

        assertAll(
            { assertEquals(IN_GAME, xavier.outcome()) },
            { assertEquals(IN_GAME, yan.outcome()) },
            { assertEquals(setOf("host", "yan", "xavier"), host.voters()) },
        )
    }

    /** The host is there, and has already passed him over. His new entry has to make it look again. */
    @Test
    fun `a peer turned away from the gallery gets a seat when it returns to play`() = withEitherWallClock { back ->
        start("yan", join())
        val old = start("xavier", watch())
        advance(1.seconds)
        val host = start("host", host(peerCount = 3))
        advance(1.seconds)
        assertTrue("SpectatorsClosed" in old.outcome(), "rig: the host has read his old entry: ${old.outcome()}")
        old.dies()
        val xavier = start("xavier", join(), clockSetBack = back)
        advance(SETTLED)

        assertAll(
            { assertEquals(IN_GAME, xavier.outcome()) },
            { assertEquals(setOf("host", "yan", "xavier"), host.voters()) },
        )
    }

    /** What the old run said under the host's own id is that the table is full, and with whom. */
    @Test
    fun `a host whose table was full can host an open one`() = withEitherWallClock { back ->
        val yan = start("yan", join())
        val old = start("ada", host(peerCount = 2))
        advance(1.seconds)
        assertEquals(IN_GAME, yan.outcome(), "rig: the old table is full")
        old.dies()
        val ada = start("ada", host(peerCount = 3), clockSetBack = back)
        advance(1.seconds)
        val nora = start("nora", join())
        advance(SETTLED)

        assertAll(
            { assertEquals(IN_GAME, nora.outcome(), "the old run's full table does not turn her away") },
            { assertEquals(setOf("ada", "yan", "nora"), ada.voters()) },
        )
    }

    /**
     * The lower id wins between two hosts, so it is Zoe who would be refused. Yan only keeps the old entry on his
     * board: a player from the old table would bring its Raft term into the new one, which is another matter.
     */
    @Test
    fun `somebody else can host when the old host returns to play`() = withEitherWallClock { back ->
        bystander("yan")
        val old = start("ada", host(peerCount = 3))
        advance(1.seconds)
        old.dies()
        val ada = start("ada", join(), clockSetBack = back)
        advance(1.seconds)
        val zoe = start("zoe", host(peerCount = 2))
        advance(SETTLED)

        assertAll(
            { assertEquals(IN_GAME, zoe.outcome(), "there is one host") },
            { assertEquals(IN_GAME, ada.outcome()) },
        )
    }

    @Test
    fun `a player who returns to watch is not seated again after his eviction`() = withEitherWallClock { back ->
        val host = start("host", host(peerCount = 3, spectators = 1))
        advance(1.seconds)
        val old = start("xavier", join())
        advance(1.seconds)
        assertEquals(setOf("host", "xavier"), host.voters(), "rig: he has a seat")
        old.dies()
        advance(PAST_THE_WINDOW)
        val xavier = start("xavier", watch(), clockSetBack = back)
        advance(SETTLED)

        assertAll(
            { assertEquals(IN_GAME, xavier.outcome()) },
            { assertEquals(setOf("host"), host.voters(), "he holds no seat") },
            { assertEquals("spectate", host.boardEntryOf("xavier")) },
        )
    }

    private fun withEitherWallClock(body: suspend Table.(back: Duration) -> Unit) {
        for (back in listOf(Duration.ZERO, 1.hours)) {
            runTest(StandardTestDispatcher(), timeout = TEST_WEDGE_BACKSTOP) { Table(this).body(back) }
        }
    }

    /** One run of one peer. */
    private class Life(val seam: Seam, private val scope: CoroutineScope, private val game: Deferred<GameSession>) {

        /** The process ends: no leave, no vacate, and its link goes. */
        suspend fun dies() {
            scope.cancel()
            seam.close()
        }

        fun outcome(): String = when {
            !game.isCompleted -> "still waiting"
            else -> game.getCompletionExceptionOrNull()?.toString() ?: IN_GAME
        }

        fun voters(): Set<String> = game.getCompleted().node.membership.value.voters.map { it.value }.toSet()

        fun boardEntryOf(id: String): String? = game.getCompleted().lobbyPresence?.slotOf(ReplicaId(id))?.value
    }

    private class Table(private val test: TestScope) {
        private val loom = InMemoryLoom()
        private var runs = 0L

        fun advance(duration: Duration) = test.advance(duration)

        suspend fun start(
            id: String,
            role: suspend CoroutineScope.(Seam, seed: Long, wallClock: () -> Instant) -> GameSession,
            clockSetBack: Duration = Duration.ZERO,
        ): Life {
            val seam = loom.weave(Rendezvous.Existing(InMemoryTag(id), selfId = PeerId(id)))
            val parent = test.backgroundScope.coroutineContext
            val scope = CoroutineScope(parent + SupervisorJob(parent.job))
            val seed = ++runs
            val wallClock = { START + test.testScheduler.currentTime.milliseconds - clockSetBack }
            return Life(seam, scope, scope.async { scope.role(seam, seed, wallClock) })
        }

        /** A peer that is no player, and holds the presence board. */
        suspend fun bystander(id: String) {
            test.spectatingPeer(loom.weave(Rendezvous.Existing(InMemoryTag(id), selfId = PeerId(id))), seed = ++runs)
        }

        fun host(peerCount: Int, spectators: Int = 0): suspend CoroutineScope.(Seam, Long, () -> Instant) -> GameSession =
            { seam, seed, wallClock ->
                gameHost(
                    seam,
                    peerCount = peerCount,
                    returnAt = ReturnPolicy.Quorum,
                    allowSpectators = spectators > 0,
                    maxSpectators = spectators,
                    raftConfig = fastRaftConfig(seed),
                    livenessConfig = fastLivenessConfig(),
                    clock = wallClock,
                    presenceClock = test.monotonic(),
                    presenceRandom = Random(seed),
                )
            }

        fun join(): suspend CoroutineScope.(Seam, Long, () -> Instant) -> GameSession = { seam, seed, wallClock ->
            gameJoin(
                seam,
                raftConfig = fastRaftConfig(seed),
                presenceClock = test.monotonic(),
                presenceRandom = Random(seed),
                presenceWallClock = wallClock.asClock(),
            )
        }

        fun watch(): suspend CoroutineScope.(Seam, Long, () -> Instant) -> GameSession = { seam, seed, wallClock ->
            gameSpectate(
                seam,
                raftConfig = fastRaftConfig(seed),
                presenceClock = test.monotonic(),
                presenceRandom = Random(seed),
                presenceWallClock = wallClock.asClock(),
            )
        }
    }

    private companion object {
        /** Every role is in its game, or has been refused, long before this. */
        val SETTLED = 5.seconds

        const val IN_GAME = "in the game"

        val START = Instant.fromEpochSeconds(1_800_000_000)
    }
}
