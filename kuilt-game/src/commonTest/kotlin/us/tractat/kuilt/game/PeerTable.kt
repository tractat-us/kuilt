@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.game

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.test.TestScope
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.InMemoryTag
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.raft.InMemoryRaftStorage
import us.tractat.kuilt.raft.RaftNode
import us.tractat.kuilt.raft.RaftStorage
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.liveness.HeartbeatConfig
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** What [Life.outcome] says of a peer that is in. */
internal const val IN_GAME = "in the game"

/** Every role is in its game, or has been refused, long before this. */
internal val SETTLED = 5.seconds

private val START = Instant.fromEpochSeconds(1_800_000_000)

/** One run of one peer, started by [PeerTable.start]. */
internal class Life(val seam: Seam, private val scope: CoroutineScope, private val game: Deferred<GameSession>) {

    /** The process ends: no leave, no vacate, and its link goes. */
    suspend fun dies() {
        scope.cancel()
        seam.close()
    }

    fun outcome(): String = when {
        !game.isCompleted -> "still waiting"
        else -> game.getCompletionExceptionOrNull()?.let { it::class.simpleName } ?: IN_GAME
    }

    fun node(): RaftNode = game.getCompleted().node

    fun voters(): Set<String> = game.getCompleted().node.membership.value.voters.map { it.value }.toSet()

    fun gallery(): Set<String> = game.getCompleted().node.membership.value.learners.map { it.value }.toSet()

    fun boardEntryOf(id: String): String? = game.getCompleted().lobbyPresence?.slotOf(ReplicaId(id))?.value
}

/** Peers that come and go through the real entry points, each run on a scope and a link of its own. */
internal class PeerTable(
    private val test: TestScope,
    private val livenessConfig: HeartbeatConfig? = fastLivenessConfig(),
    private val scope: CoroutineScope = test.backgroundScope,
) {
    private val loom = InMemoryLoom()
    private var runs = 0L

    fun advance(duration: Duration) = test.advance(duration)

    suspend fun start(
        id: String,
        role: suspend CoroutineScope.(Seam, seed: Long, wallClock: () -> Instant) -> GameSession,
        clockSetBack: Duration = Duration.ZERO,
    ): Life {
        val seam = loom.weave(Rendezvous.Existing(InMemoryTag(id), selfId = PeerId(id)))
        val parent = scope.coroutineContext
        val scope = CoroutineScope(parent + SupervisorJob(parent.job))
        val seed = ++runs
        val wallClock = { START + test.testScheduler.currentTime.milliseconds - clockSetBack }
        return Life(seam, scope, scope.async { scope.role(seam, seed, wallClock) })
    }

    /** A peer that is no player, and holds the presence board. */
    suspend fun bystander(id: String) {
        test.spectatingPeer(loom.weave(Rendezvous.Existing(InMemoryTag(id), selfId = PeerId(id))), seed = ++runs)
    }

    fun host(
        peerCount: Int,
        spectators: Int = 0,
        storage: RaftStorage = InMemoryRaftStorage(),
        placement: ConsensusPlacement = ConsensusPlacement.SessionOwned,
    ): suspend CoroutineScope.(Seam, Long, () -> Instant) -> GameSession =
        { seam, seed, wallClock ->
            gameHost(
                seam,
                peerCount = peerCount,
                returnAt = ReturnPolicy.Quorum,
                allowSpectators = spectators > 0,
                maxSpectators = spectators,
                storage = storage,
                placement = placement,
                raftConfig = fastRaftConfig(seed),
                livenessConfig = livenessConfig,
                clock = wallClock,
                presenceClock = test.monotonic(),
                presenceRandom = Random(seed),
            )
        }

    fun join(
        storage: RaftStorage = InMemoryRaftStorage(),
        placement: ConsensusPlacement = ConsensusPlacement.SessionOwned,
    ): suspend CoroutineScope.(Seam, Long, () -> Instant) -> GameSession = { seam, seed, wallClock ->
        gameJoin(
            seam,
            storage = storage,
            placement = placement,
            raftConfig = fastRaftConfig(seed),
            presenceClock = test.monotonic(),
            presenceRandom = Random(seed),
            presenceWallClock = wallClock.asClock(),
        )
    }

    fun watch(
        storage: RaftStorage = InMemoryRaftStorage(),
        placement: ConsensusPlacement = ConsensusPlacement.SessionOwned,
    ): suspend CoroutineScope.(Seam, Long, () -> Instant) -> GameSession = { seam, seed, wallClock ->
        gameSpectate(
            seam,
            storage = storage,
            placement = placement,
            raftConfig = fastRaftConfig(seed),
            presenceClock = test.monotonic(),
            presenceRandom = Random(seed),
            presenceWallClock = wallClock.asClock(),
        )
    }
}
