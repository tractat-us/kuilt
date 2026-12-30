@file:OptIn(ExperimentalVersionOverloading::class, us.tractat.kuilt.quilter.QuilterInternalApi::class)

package us.tractat.kuilt.game

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.core.CloseReason
import us.tractat.kuilt.core.FlushOutcome
import us.tractat.kuilt.core.MuxSeam
import us.tractat.kuilt.core.NamedMux
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Roster
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.Swatch
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.liveness.HeartbeatConfig
import us.tractat.kuilt.liveness.HeartbeatPartitionDetector
import us.tractat.kuilt.liveness.PartitionEvent
import us.tractat.kuilt.quilter.MonotonicMillis
import us.tractat.kuilt.quilter.checkReplicationTimeUnderTestDispatcher
import us.tractat.kuilt.raft.ClientIdentity
import us.tractat.kuilt.raft.ClusterConfig
import us.tractat.kuilt.raft.InMemoryRaftStorage
import us.tractat.kuilt.raft.LogNeedsUpdateException
import us.tractat.kuilt.raft.NodeId
import us.tractat.kuilt.raft.RaftConfig
import us.tractat.kuilt.raft.RaftNode
import us.tractat.kuilt.raft.RaftRole
import us.tractat.kuilt.raft.RaftStorage
import us.tractat.kuilt.raft.SeamRaftTransport
import kotlin.random.Random
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** MuxSeam channel tag for the Raft consensus traffic in [gameHost] and [gameJoin]. */
internal const val RAFT_CHANNEL: Byte = 1

/**
 * The single named [us.tractat.kuilt.session.Room] channel view that carries **all** of
 * `gameOverRoom`'s game traffic. The game's own [MuxSeam] byte-tags (Raft, app-envelope, …) nest
 * *inside* this one channel view — so the game rides a `Room.channel(GAME_ROOM_CHANNEL)` [Seam]
 * without a second `room.incoming` collector (ADR-034-safe: the channel view is a shared-flow
 * projection of the room's single main loop, not a rival collector).
 */
internal const val GAME_ROOM_CHANNEL: String = "kuilt.game"

/**
 * MuxSeam channel tag carrying the single flooded broadcast plane when an `overlay` is supplied.
 *
 * **Commit-safety layering (#1370).** When a bootstrap path rides a gossip flood (a
 * [us.tractat.kuilt.gossip.GossipSeam] star/mesh overlay), the flood is confined to *this one*
 * channel of the raw-seam mux. Raft ([RAFT_CHANNEL]) and heartbeat ([HEARTBEAT_CHANNEL]) sit as
 * sibling channels **below** the flood, so unicast consensus traffic — which never touches the
 * flood (`SeamRaftTransport`/`HeartbeatPartitionDetector` send only via `sendTo`, and
 * `GossipSeam.sendTo` is a bare pass-through) — cannot be laundered by the overlay's
 * origin-restamping (`GossipSeam.dispatchInbound` sets `sender = frame.origin`). A crafted
 * `GossipFrame(origin = <a voter>, payload = [RAFT_CHANNEL]…)` re-floods only inside this channel's
 * sub-mux, which has no Raft channel, so it is discarded before it can reach the engine with a
 * forged `from`. Presence and the application-envelope [NamedMux] ride *above* the flood (they need
 * room-wide broadcast); Raft and heartbeat ride *below* it.
 *
 * `overlay == null` (LAN / roster-given / in-memory) is a first-class flat topology: there is no
 * flood plane, so every channel — Raft, presence, app, heartbeat — sits directly on the one mux and
 * the wire layout is byte-identical to the pre-#1370 arrangement.
 */
internal const val BROADCAST_CHANNEL: Byte = 0

/**
 * MuxSeam channel tag for the lobby presence traffic in [gameHost].
 */
internal const val PRESENCE_CHANNEL: Byte = 2

/**
 * MuxSeam channel tag carrying the application-envelope [NamedMux] in every bootstrap path.
 *
 * Named application channels ([GameSession.appChannel]) are nested as a [NamedMux] under this
 * single reserved tag, so the app wire-layout (`[3][len][name]…`) is identical across
 * [gameNode], [gameHost], and [gameJoin]. The mux's 256-tag ceiling bounds only internal
 * channels (raft/presence/app-envelope); application channels live in the unbounded [NamedMux]
 * name namespace, never on a reserved tag.
 */
internal const val APP_ENVELOPE_CHANNEL: Byte = 3

/**
 * MuxSeam channel tag for heartbeat ping/pong frames used by [HeartbeatPartitionDetector]
 * in voter liveness monitoring.
 *
 * One [HeartbeatPartitionDetector] per remote voter shares this channel (distinguishing peers
 * by [PeerId] in its internal filtering). Heartbeat frames never reach the application layer —
 * they are consumed by the detectors' inner collection loops, which subscribe to the per-peer
 * [GamePerPeerSeam] views that filter the channel's shared incoming flow. A joiner runs no detector
 * and answers these pings through [answerHeartbeatPings].
 */
internal const val HEARTBEAT_CHANNEL: Byte = 4

/**
 * MuxSeam channel tag reserved for the cross-server **Raft relay** ([ConsensusPlacement.federatedCore]).
 *
 * Carved over the *same* session mux as the Raft channel (tag 1), so the relay channel's `selfId`
 * and peer ids are byte-identical to the ids the Raft [NodeId]s derive from — the first Task-1-review
 * contract (a node's relay-channel `PeerId` string == its Raft `NodeId` string). Every bootstrap path
 * exposes this channel via [ConsensusBinding.channel]; only the federated placement requests it (to
 * wrap its transport to send/receive on it). For every other placement the channel is never
 * provisioned, so it produces no wire traffic and the off-federation wire stays byte-identical.
 */
internal const val RAFT_RELAY_CHANNEL: Byte = 5

/**
 * MuxSeam channel tag reserved for **cross-server learner-roster exchange**
 * ([ConsensusPlacement.federatedCore]).
 *
 * In a federation the game's players are spread over several core servers, and the committed Raft
 * log must reach *every* player — but the leader only sees the players local to its own server, so
 * it never admits (and never replicates to) a player behind a *different* server. This channel closes
 * that gap: each core server unicasts its own local roster (`seam.peers − core`) to every *other* core
 * member over this tag, so the current leader can admit learners from the **union** of all servers'
 * local rosters rather than just its own.
 *
 * Carved over the *same* session mux as the Raft channel (tag 1) and the relay channel (tag 5), so a
 * roster frame's `sender` is the byte-identical peer id its Raft [NodeId] derives from — which is what
 * lets a receiver run the first-hop authenticity check (`NodeId(sender.value) ∈ core`) that keeps a
 * spoke player from injecting membership. It rides **below** the gossip overlay for the same reason
 * the Raft and relay channels do (#1370): it carries authority-bearing membership data that the
 * overlay's origin-restamping must never touch. Every bootstrap path exposes this channel via
 * [ConsensusBinding.channel]; only the federated placement's admission loop requests it (to read and
 * write it), so for every other placement the channel is never provisioned and the off-federation
 * wire stays byte-identical.
 */
internal const val CORE_ROSTER_CHANNEL: Byte = 6

/**
 * A thin [Seam] adapter that presents only frames from [targetPeerId] via [rawShared].
 *
 * Analogous to `PerPeerSeam` in [kuilt-session][us.tractat.kuilt.session.SeamRoom]: because
 * [Seam.incoming] is single-collection (ADR-034), [gameHost] fans the liveness channel's
 * incoming stream into a [MutableSharedFlow] and each [HeartbeatPartitionDetector] subscribes
 * to a filtered view via this class — one instance per monitored voter.
 *
 * [broadcast] and [sendTo] delegate to [delegate] unchanged so the detector can still send
 * ping frames directly. [close] is a no-op — lifecycle is owned by [gameHost], not this view.
 */
internal class GamePerPeerSeam(
    private val delegate: Seam,
    private val targetPeerId: PeerId,
    private val rawShared: MutableSharedFlow<Swatch>,
) : Seam {
    override val selfId: PeerId get() = delegate.selfId
    override val peers: StateFlow<Roster> get() = delegate.peers
    override val state: StateFlow<SeamState> get() = delegate.state
    override val capability: StateFlow<TransportCapability> get() = delegate.capability
    override val incoming: Flow<Swatch> get() = rawShared.filter { it.sender == targetPeerId }
    override suspend fun broadcast(payload: ByteArray): Unit = delegate.broadcast(payload)
    override suspend fun sendTo(peer: PeerId, payload: ByteArray): Unit = delegate.sendTo(peer, payload)
    override val maxPayloadBytes: Int? get() = delegate.maxPayloadBytes
    override fun arrivedFrom(peer: PeerId): Long? = delegate.arrivedFrom(peer)
    override suspend fun flush(timeout: Duration): FlushOutcome = delegate.flush(timeout)
    override suspend fun close(reason: CloseReason): Unit = Unit
}

/**
 * Thrown by [gameHost] when another peer on the same session has already declared itself host.
 *
 * Exactly one peer per session must call [gameHost]; a duplicate declaration is always a
 * programming error on unarbitrated fabrics. The exception is thrown *before* any Raft
 * bootstrap so the conflicting peer fails fast rather than entering an inconsistent state.
 */
public class DuplicateHostException(
    message: String = "another peer already declared host for this session — exactly one gameHost per session is required",
) : IllegalStateException(message)

/**
 * Thrown by [gameJoin] when the host signals that admission is closed and this peer is not
 * in the final voter set.
 *
 * This is the roster-full case: the host's admission loop reached `peerCount` and exited before
 * this peer called [gameJoin]. There are no available seats. The caller should surface this as a
 * user-visible error (e.g. "game is full") rather than retrying — the roster is a committed Raft
 * cluster config and cannot be grown without the host's cooperation.
 */
public class RosterFullException(
    message: String = "the game roster is full — all seats were filled before this peer joined",
) : IllegalStateException(message)

/**
 * Thrown by [gameJoin] when the host never signals admission (neither admits nor closes the roster)
 * within the [gameJoin] `joinAdmissionTimeout` bound.
 *
 * Distinct from [RosterFullException] so callers can diagnose "host gone / crashed mid-handshake"
 * vs "roster was full" without inspecting the message string. On timeout, the caller may retry
 * [gameJoin] (the host may still be starting up) or surface a connectivity-problem message.
 */
public class JoinTimeoutException(
    message: String = "timed out waiting for the host to admit or reject this peer",
) : IllegalStateException(message)

/**
 * Thrown by [gameSpectate] when the host's spectator gallery is closed — either because
 * the host did not enable spectators (`allowSpectators = false`, the default) or because
 * [maxSpectators] has already been reached.
 *
 * Distinct from [SpectateTimeoutException] so callers can diagnose "spectators are disabled
 * or the gallery is full" vs "host gone / crashed mid-handshake". Surface this as a
 * user-visible error (e.g. "spectating is not allowed for this game") rather than retrying at once. A full
 * gallery can have a place later. Close the seam: a peer that stays connected is still taken for a spectator
 * who waits, and gets that place.
 */
public class SpectatorsClosedException(
    message: String = "spectators are not allowed or the spectator cap has been reached",
) : IllegalStateException(message)

/**
 * Thrown by [gameSpectate] when the host never signals spectator admission or rejection
 * within the [gameSpectate] `spectateAdmissionTimeout` bound.
 *
 * Distinct from [SpectatorsClosedException] so callers can diagnose "host gone / crashed
 * mid-handshake" from "spectators are disabled / gallery full". On timeout, the caller may
 * retry [gameSpectate] (the host may still be starting up) or surface a connectivity error.
 */
public class SpectateTimeoutException(
    message: String = "timed out waiting for the host to admit or reject this spectator",
) : IllegalStateException(message)

/**
 * Controls when [gameHost] returns the leader [RaftNode] to the caller.
 *
 * - [FullMembership] (the default) suspends until **all** `peerCount` voters have joined; the
 *   leader is returned only once the roster is complete. This is the original bootstrap behaviour.
 * - [Quorum] returns as soon as a **majority** of `peerCount` voters are present
 *   (`peerCount / 2 + 1`), so the game can start without blocking on the slowest or absent peer.
 *   [gameHost] then keeps admitting the remaining ("latecomer") voters in the background on the
 *   caller's scope for the life of the session — the admission door stays open until the roster
 *   reaches `peerCount`, so a latecomer joins and is promoted *whenever* it connects, however late.
 *   Its `gameJoin` only ever suspends in the normal learner-waiting-for-promotion sense, which
 *   always resolves; there is no window after which a join is silently dead. (A peer connecting
 *   once the roster is already full is the separate, deferred concern in #587.)
 *
 * This is an explicit functional mode — which path runs decides whether the host blocks on full
 * membership — so it is a named enum rather than a boolean flag (per the optional≠tuning convention).
 */
public enum class ReturnPolicy { FullMembership, Quorum }

/**
 * Constructs a [RaftNode] over [seam] for a session whose full voter roster is
 * already known to every peer (e.g. from matchmaking). Every peer builds the
 * identical [ClusterConfig.ofVoters] and Raft's own election picks the leader —
 * symmetric, no pre-Raft coordination step required.
 *
 * This is the *roster-given* bootstrap path: call it when every participating
 * peer's identity is known before the session starts. For the *appoint-the-host*
 * path (dynamic join without a fixed roster), see `gameHost`/`gameJoin`.
 *
 * **Internal multiplexing.** [gameNode] wraps [seam] in a [MuxSeam] so Raft traffic (channel
 * tag 1) and the application-envelope [NamedMux] (channel tag 3) share the one underlying
 * [Seam]. This costs Raft one extra tag byte per frame versus an unmuxed seam — the accepted
 * price of a uniform [GameSession] return type and ride-along app channels across all three
 * bootstrap paths. Drive consensus through [GameSession.node]; ride extra traffic over
 * [GameSession.appChannel].
 *
 * **Do not collect `seam.incoming` after calling this.** Once the returned
 * [GameSession] is running, the internal [MuxSeam] is the sole consumer of
 * `seam.incoming` (ADR-034 single-collection). A second collector races the
 * Raft engine and drops messages, causing silent liveness failures.
 *
 * @param seam The [Seam] connecting this peer to the rest of the cluster.
 *   This peer's identity ([Seam.selfId]) must appear in [voterIds].
 * @param voterIds The full set of voter [NodeId]s for the cluster. Every peer
 *   must pass the same set; Raft's election then picks one leader symmetrically.
 * @param storage Durable Raft state (term, vote, log). Defaults to
 *   [InMemoryRaftStorage] (non-durable, suitable for short-lived sessions or
 *   tests). Inject a persistent implementation for crash-recovery.
 * @param raftConfig Timing and behaviour parameters. Production callers use the
 *   default [RaftConfig] (real-clock, `expectVirtualTime = false`). Tests pass
 *   `RaftConfig(expectVirtualTime = true)` — this is the *only* supported path
 *   to virtual-time execution; `gameNode` deliberately does not expose
 *   `expectVirtualTime` as its own parameter (D4).
 * @param identity How this peer obtains its Raft §8 dedup id. [ClientIdentity.Auto] (default) mints
 *   a per-incarnation auto id (at-least-once forwarding, no cross-crash dedup). A **durable** peer
 *   passes [ClientIdentity.Durable] with a stable id and serial floor it persists itself, and replays
 *   the same `requestId` on [TurnSequencer.propose] after a restart. It takes that pinned form only:
 *   the one-argument propose is refused. See [us.tractat.kuilt.raft.ClientSessionTable].
 * @param placement Where this session's consensus authority lives. The default
 *   [ConsensusPlacement.SessionOwned] seats [voterIds] directly — today's roster-given behaviour.
 *   [ConsensusPlacement.serverCore] seats a fixed voter core instead (all core nodes vote; a
 *   non-core caller rides as a learner, admitted by the core leader — the `voterIds` roster is
 *   superseded by the core). [ConsensusPlacement.preBuilt] hands the session a caller-constructed
 *   node (e.g. a test double) — `storage`/`raftConfig` are then unused for node construction.
 *
 * @throws IllegalArgumentException if this peer's [NodeId] is not in [voterIds] (under
 *   [AuthoritySeating.SessionPeers] placements only — a [AuthoritySeating.CoreVoters] caller may
 *   legitimately be a non-voting player).
 * @param overlay Optional gossip-flood wrapper for the **broadcast plane only**. When `null` (the
 *   default — LAN, roster-given, in-memory), the session is flat: Raft, presence, and the app
 *   [NamedMux] all ride one mux directly over [seam], byte-identical to the pre-overlay layout. When
 *   non-null (e.g. `{ starOverlay(it, random, clock) }` for a room star, `{ policyOverlay(it, …) }`
 *   for a federated core), the flood is confined to the [BROADCAST_CHANNEL] sub-mux and Raft stays
 *   **below** it — the commit-safety layering of #1370, which keeps a crafted `GossipFrame` from
 *   laundering a forged consensus `from`. The lambda runs on the bootstrap [CoroutineScope] so a
 *   started overlay (`starOverlay`/`policyOverlay` call `.start(this)`) is tied to the session's
 *   lifetime.
 *
 * @sample us.tractat.kuilt.game.sampleGameNode
 */
public fun CoroutineScope.gameNode(
    seam: Seam,
    voterIds: Set<NodeId>,
    storage: RaftStorage = InMemoryRaftStorage(),
    raftConfig: RaftConfig = RaftConfig(),
    identity: ClientIdentity = ClientIdentity.Auto,
    placement: ConsensusPlacement = ConsensusPlacement.SessionOwned,
    overlay: (CoroutineScope.(Seam) -> Seam)? = null,
): GameSession {
    val bootstrap = bootstrapRosterGiven(seam, voterIds, storage, raftConfig, identity, placement, overlay)
    return GameSession(bootstrap.node, seam, bootstrap.appMux)
}

/**
 * The consensus [node] plus application-envelope [appMux] built by the roster-given bootstrap,
 * before either is wrapped in a [GameSession] (or the room-backed [RoomGameSession]) return type.
 */
internal class RosterGivenBootstrap(val node: RaftNode, val appMux: NamedMux)

/**
 * The shared roster-given wiring behind both [gameNode] (returns a plain [GameSession]) and
 * [gameOverRoom] (returns a [RoomGameSession]): builds the [MuxSeam], the Raft [node] for the given
 * [placement], the placement's admission loop, and the application-envelope [appMux] over [seam].
 *
 * @param voterIds full voter roster; this peer's [NodeId] must appear in it under a
 *   [AuthoritySeating.SessionPeers] placement (a [AuthoritySeating.CoreVoters] caller may be a
 *   non-voting learner).
 */
internal fun CoroutineScope.bootstrapRosterGiven(
    seam: Seam,
    voterIds: Set<NodeId>,
    storage: RaftStorage,
    raftConfig: RaftConfig,
    identity: ClientIdentity,
    placement: ConsensusPlacement,
    overlay: (CoroutineScope.(Seam) -> Seam)?,
): RosterGivenBootstrap {
    val self = NodeId(seam.selfId.value)
    if (placement.seating is AuthoritySeating.SessionPeers) {
        require(self in voterIds) {
            "this peer (${seam.selfId.value}) must be in voterIds $voterIds"
        }
    }
    val mux = MuxSeam(seam, this)
    val binding = ConsensusBinding(
        self = self,
        transport = SeamRaftTransport(mux.channel(RAFT_CHANNEL)),
        sessionMembership = ClusterConfig.ofVoters(voterIds),
        storage = storage,
        raftConfig = raftConfig,
        identity = identity,
        channels = mux::channel,
    )
    val node = placement.node(this, binding)
    // The placement owns its own learner-admission policy (a fixed-core placement launches a loop
    // here; SessionOwned/preBuilt do nothing) — see ConsensusPlacement.launchAdmission. This replaces
    // the earlier inline `serverCore`-only scan so the federated placement can substitute its own
    // cross-server roster-exchange admission without gameNode having to distinguish the two
    // (both seat AuthoritySeating.CoreVoters, so `seating` alone cannot).
    placement.launchAdmission(this, node, binding, seam)
    val appMux = appMuxOver(mux, overlay)
    return RosterGivenBootstrap(node, appMux)
}

/**
 * Host a game session over [seam]: check for duplicate hosts, bootstrap a
 * singleton-voter cluster, then admit each connecting peer as learner→voter until
 * the cluster reaches the [returnAt] watermark, then returns a [GameSession] whose
 * [GameSession.node] is the leader.
 *
 * **Return policy.** With the default [ReturnPolicy.FullMembership], [gameHost] suspends until all
 * [peerCount] voters have joined before returning. With [ReturnPolicy.Quorum] it returns as soon as
 * a majority (`peerCount / 2 + 1`) are present and continues admitting the remaining voters in the
 * background — see [ReturnPolicy].
 *
 * **Precondition: exactly one `gameHost` per session.** This function detects a
 * duplicate host via lobby presence before bootstrapping Raft and throws
 * [DuplicateHostException] if another peer already declared itself host.
 *
 * **Deterministic duplicate-host arbitration.** The check declares this peer as host on the
 * lobby presence channel, then waits — bounded by [hostDeclarationTimeout] — until presence
 * has converged with every peer connected at that moment (each peer, host or joiner, announces
 * itself), and only then inspects the declared-host set. This replaces an earlier fixed 1 ms
 * window that on a real fabric elapsed before any network round-trip, silently passing two
 * concurrent hosts. When the converged set holds more than one declared host, the lowest-NodeId
 * declarant is elected the canonical host and proceeds; every other declared host throws
 * [DuplicateHostException]. Because every peer has converged on the same set, they independently
 * agree on the winner with no extra round-trip — a *genuinely* simultaneous race therefore
 * resolves to exactly one host instead of collapsing the session (the earlier behaviour, where
 * every declarant threw). Exactly-one-`gameHost` remains the caller's precondition: a losing
 * host still fails loud, and if it was needed to reach [peerCount] the winner blocks on it like
 * any missing peer.
 *
 * **Internal multiplexing.** [gameHost] wraps [seam] in a [MuxSeam] so that Raft
 * traffic (channel tag 1), lobby presence traffic (channel tag 2), and the application-envelope
 * [NamedMux] (channel tag 3) share the single underlying [Seam] without violating the ADR-034
 * single-collection contract. [gameJoin] applies the same tags so both sides communicate on
 * matching frames. The caller passes a plain [Seam] in both cases — muxing is an internal
 * implementation detail; ride extra application traffic over [GameSession.appChannel].
 *
 * @param peerCount Total number of voters (including the host) the cluster must reach.
 * @param returnAt When to return the leader [RaftNode] — at [ReturnPolicy.FullMembership] (default)
 *   or at [ReturnPolicy.Quorum]. See [ReturnPolicy]. In [ReturnPolicy.Quorum] mode the remaining
 *   voters are admitted in the background, on this scope, for the life of the session — the
 *   admission door stays open until the roster reaches [peerCount], so a latecomer joins whenever
 *   it connects, however late. A peer arriving once the roster is already full is the separate,
 *   deferred concern in #587.
 * @param allowSpectators Whether to admit peers that call [gameSpectate]. Disabled by default —
 *   a [gameSpectate] call when spectators are off is rejected immediately with
 *   [SpectatorsClosedException] rather than hanging. Spectators are permanent non-voting learners;
 *   see [gameSpectate].
 * @param maxSpectators Maximum number of spectators to admit. Ignored when [allowSpectators] is
 *   `false`. Once this cap is reached, additional [gameSpectate] calls throw
 *   [SpectatorsClosedException]. Must be ≥ 0. A spectator who comes back through [gameJoin] and gets a
 *   seat frees his place, and so does one whose link is gone for longer than the `reconnectWindow` of
 *   [livenessConfig]. With no [livenessConfig] a spectator who is gone keeps it.
 * @param storage Durable Raft state. Defaults to [InMemoryRaftStorage].
 * @param raftConfig Timing and behaviour parameters. Tests pass
 *   `RaftConfig(expectVirtualTime = true)` — this is the only supported path to
 *   virtual-time execution (D4).
 * @param livenessConfig Optional configuration for per-voter [HeartbeatPartitionDetector]s.
 *   When non-null, [gameHost] launches one detector per admitted voter and — on the leader —
 *   automatically evicts a voter whose [HeartbeatConfig.reconnectWindow] expires without
 *   recovery ([PartitionEvent.PeerLost]), then re-opens the admission loop so a replacement
 *   can join. When null (the default) no liveness monitoring is performed; callers that need
 *   automatic seat reclamation must pass a [HeartbeatConfig]. This is an explicit opt-in
 *   because the feature carries observable timing state; omitting it for sessions that have
 *   their own membership management (e.g. `gameNode`) is a supported use case.
 * @param clock The time of day, for heartbeat liveness and for the count on what this host declares to the
 *   lobby, so that it replaces what an earlier run under the same peer id left there. **Required** — no wall-clock default,
 *   so a virtual-time caller can never silently fall through to the system clock (the same
 *   "optional ≠ tuning" convention `clusterClient` follows). Production callers pass
 *   `{ kotlin.time.Clock.System.now() }`; tests inject a controllable clock.
 *   Read with or without a [livenessConfig].
 * @param hostDeclarationTimeout Upper bound on the presence-convergence wait before the
 *   duplicate-host check proceeds regardless. This is genuine tuning, not a functional
 *   switch: a connected-but-silent peer (or a real fabric whose round-trip exceeds the
 *   bound) only weakens detection, never disables the host. The default is sized to clear a
 *   typical WAN round-trip; raise it on high-latency fabrics, lower it where joiners are
 *   known-local.
 * @param identity How this host obtains its Raft §8 dedup id. [ClientIdentity.Auto] (default) mints
 *   a per-incarnation auto id (at-least-once forwarding, no cross-crash dedup). A **durable** host
 *   passes [ClientIdentity.Durable] with a stable id and serial floor it persists itself, and replays
 *   the same `requestId` on [TurnSequencer.propose] after a restart. It takes that pinned form only:
 *   the one-argument propose is refused. See [us.tractat.kuilt.raft.ClientSessionTable].
 * @param placement How this session obtains its consensus node. The default
 *   [ConsensusPlacement.SessionOwned] constructs the singleton-then-grown host node — today's
 *   behaviour. [ConsensusPlacement.preBuilt] hands the bootstrap a caller-constructed node (e.g. a
 *   test double pinned to Leader) that the presence/admission machinery then drives unchanged.
 *   Must seat [AuthoritySeating.SessionPeers]: the appoint-the-host path promotes session peers to
 *   voters, which contradicts a fixed external core — bootstrap a server-core session via
 *   [gameNode] with [ConsensusPlacement.serverCore].
 * @param presenceClock The monotonic time the lobby presence replicator ([GamePresence]) times peer
 *   eviction and its stale-digest skip on. Separate from [clock], which is wall time for heartbeat
 *   liveness: never pass a wall clock here. Production leaves the default,
 *   [MonotonicMillis.System]. Under a `TestDispatcher` this call throws
 *   while this is still the default, so a test must pass
 *   `MonotonicMillis { testScheduler.currentTime }`.
 * @param presenceRandom The RNG the presence replicator draws its anti-entropy peer from.
 *   Production leaves the default, [Random.Default]. Under a `TestDispatcher` this call throws
 *   while this is still the default, so a test must pass a
 *   seeded `Random(seed)`.
 * @param overlay Optional gossip-flood wrapper for the broadcast plane (presence + app). When
 *   `null` (the default), presence, app, Raft, and heartbeat all ride one flat mux over [seam].
 *   When non-null, only presence and the app [NamedMux] ride the flood ([BROADCAST_CHANNEL]); Raft
 *   ([RAFT_CHANNEL]) and heartbeat ([HEARTBEAT_CHANNEL]) stay **below** it, so a crafted
 *   `GossipFrame` cannot launder a forged consensus/liveness `from` (the commit-safety layering of
 *   #1370). The lambda runs on the bootstrap [CoroutineScope]. See [gameNode] for the full
 *   rationale.
 * @throws IllegalArgumentException if [peerCount] < 1, [maxSpectators] < 0, or [placement] does
 *   not seat [AuthoritySeating.SessionPeers].
 * @throws DuplicateHostException if another peer on the same session already declared host.
 * @throws LogNeedsUpdateException if [storage] holds a game that this kuilt is too old to read, because a newer one wrote part of it. That can
 *   happen to a host who comes back. Ask the user for an update, and keep [storage]: the updated app calls this again with it and the game
 *   goes on, with nothing lost. The part may be one that the group never agreed on, so a later try can succeed without an update.
 *   Nothing uses [storage] any more, and this peer is no longer declared as the host. Close [seam] yourself: it cannot be used for another try.
 *   This device takes no part in the game until the update. Its vote is missing too, and nobody is seated or evicted meanwhile.
 * @throws us.tractat.kuilt.core.PayloadTooLarge if seating a voter needs a membership entry larger
 *   than [seam] can carry. Thrown only before this returns. A player or spectator who does not fit
 *   later is logged and tried again, and the game goes on without them.
 *
 * @sample us.tractat.kuilt.game.sampleGameHostJoin
 */
public suspend fun CoroutineScope.gameHost(
    seam: Seam,
    peerCount: Int,
    returnAt: ReturnPolicy = ReturnPolicy.FullMembership,
    allowSpectators: Boolean = false,
    maxSpectators: Int = 0,
    storage: RaftStorage = InMemoryRaftStorage(),
    raftConfig: RaftConfig = RaftConfig(),
    livenessConfig: HeartbeatConfig? = null,
    clock: () -> Instant,
    hostDeclarationTimeout: Duration = DEFAULT_HOST_DECLARATION_TIMEOUT,
    identity: ClientIdentity = ClientIdentity.Auto,
    placement: ConsensusPlacement = ConsensusPlacement.SessionOwned,
    @IntroducedAt("0.7.9") presenceClock: MonotonicMillis = MonotonicMillis.System,
    @IntroducedAt("0.7.9") presenceRandom: Random = Random.Default,
    overlay: (CoroutineScope.(Seam) -> Seam)? = null,
): GameSession {
    require(peerCount >= 1) { "peerCount must be >= 1" }
    require(maxSpectators >= 0) { "maxSpectators must be >= 0" }
    requireSessionPeerSeating(placement, entryPoint = "gameHost")
    checkReplicationTimeUnderTestDispatcher(
        scope = this,
        entryPoint = "gameHost",
        clockParameter = "presenceClock",
        clock = presenceClock,
        randomParameter = "presenceRandom",
        random = presenceRandom,
    )

    val mux = MuxSeam(seam, this)
    val raftSeam = mux.channel(RAFT_CHANNEL)
    val (presenceSeam, appMux) = broadcastPlane(mux, overlay)

    val presence = checkNotDuplicateHost(
        GamePresence(presenceSeam, this, raftConfig.expectVirtualTime, presenceClock, presenceRandom, clock.asClock()),
        presenceSeam,
        hostDeclarationTimeout,
    )

    val self = NodeId(seam.selfId.value)
    val node = placement.node(
        this,
        ConsensusBinding(
            self = self,
            transport = SeamRaftTransport(raftSeam),
            sessionMembership = ClusterConfig.ofVoters(setOf(self)),
            storage = storage,
            raftConfig = raftConfig,
            identity = identity,
            channels = mux::channel,
        ),
    )
    if (!node.leadsUnlessTooOld()) {
        // The caller gets no session to close these with.
        withContext(NonCancellable) { node.close() }
        // It fails if the link has gone. The app has to learn all the same that it must update.
        runCatchingCancellable { presence.declareVacate() }
        node.awaitLastWrite()
        throw LogNeedsUpdateException()
    }

    // The one membership writer the admission, spectator and eviction loops share (#3135).
    val membership = HostMembership(node, self)
    val latecomerLoop = admitToReturnPolicy(seam, membership, peerCount, presence, returnAt)
    val spectatorLoop = launchSpectatorManagement(seam, membership, presence, allowSpectators, maxSpectators, livenessConfig?.reconnectWindow)

    // Voter liveness monitoring — optional; enabled when the caller supplies a [livenessConfig].
    // The leader observes PeerLost events and evicts the dead voter, then re-opens the admission
    // loop for a replacement. Graceful leave (vacate signal) is also handled here.
    val livenessMonitor = livenessConfig?.let {
        VoterLivenessMonitor(this, node, seam, mux, membership, peerCount, latecomerLoop, presence, it, clock).also { monitor -> monitor.start() }
    }

    return GameSession(node, seam, appMux, presence, livenessMonitor, listOfNotNull(latecomerLoop, spectatorLoop))
}

/**
 * Join a game session over [seam] hosted by exactly one [gameHost]. Starts as a non-voting
 * learner and waits until the host admits this peer as a voter. Returns the local [GameSession]
 * (its [GameSession.node] is the admitted follower) once admitted.
 *
 * **Coming back.** A peer that returns with its old [storage] waits for the group too. That log can name it as a
 * voter although it was evicted since, so its seat counts only once a leader has spoken to it in this run.
 *
 * **An app that is too old.** If a newer kuilt has written something in the log that this one cannot read, this returns all the same once the peer
 * has its seat. Watch [us.tractat.kuilt.raft.RaftNode.needsUpdate] on [GameSession.node], and ask the user for an update.
 *
 * **Roster-full detection.** If the host has already filled all `peerCount` seats and published
 * an admission-closed signal, [gameJoin] throws [RosterFullException] instead of suspending
 * indefinitely. This is the host-authoritative path: the signal travels over the same presence
 * channel as the duplicate-host check, so it converges deterministically under virtual time.
 *
 * **Backstop timeout.** If neither admission nor an admission-closed signal arrives within
 * [joinAdmissionTimeout], [gameJoin] throws [JoinTimeoutException] — distinct from
 * [RosterFullException] so callers can tell "host gone / crashed" from "roster was full". The
 * backstop is a fallback for real-fabric scenarios (host crashed mid-handshake, network partition);
 * the structural signal is the primary path. Under virtual time the backstop fires promptly.
 *
 * **Internal multiplexing.** [gameJoin] wraps [seam] in a [MuxSeam] and routes Raft traffic
 * on channel tag 1, lobby presence on channel tag 2, the application-envelope [NamedMux]
 * on channel tag 3, and heartbeat answers on channel tag 4 — matching [gameHost]'s channels — so
 * both sides communicate on compatible frames. The caller passes a plain [Seam]; muxing is
 * internal. Ride extra application traffic over [GameSession.appChannel].
 *
 * **Presence announcement.** Before awaiting admission, this peer announces itself as a
 * non-host participant on the presence channel. This is what lets [gameHost]'s
 * duplicate-host convergence wait observe contact with each connected joiner instead of
 * blocking on it until the timeout elapses.
 *
 * **Do not collect `seam.incoming` after calling this** (ADR-034 single-collection).
 *
 * @param storage Durable Raft state. Defaults to [InMemoryRaftStorage].
 * @param raftConfig Timing and behaviour parameters. Tests pass
 *   `RaftConfig(expectVirtualTime = true)` (D4).
 * @param joinAdmissionTimeout Upper bound on waiting for the host to either admit this peer or
 *   signal admission-closed. If this bound expires before either signal arrives, [gameJoin]
 *   throws [JoinTimeoutException]. The default is sized to clear a typical WAN round-trip and
 *   a full Raft election cycle; lower it in test scenarios where you want the backstop to fire
 *   quickly under virtual time.
 * @param identity How this joiner obtains its Raft §8 dedup id. [ClientIdentity.Auto] (default)
 *   mints a per-incarnation auto id (at-least-once forwarding, no cross-crash dedup). A **durable**
 *   joiner passes [ClientIdentity.Durable] with a stable id and serial floor it persists itself, and
 *   replays the same `requestId` on [TurnSequencer.propose] after a restart. It takes that pinned form
 *   only: the one-argument propose is refused. See [us.tractat.kuilt.raft.ClientSessionTable].
 * @param placement How this session obtains its consensus node. The default
 *   [ConsensusPlacement.SessionOwned] constructs the learner-awaiting-promotion node — today's
 *   behaviour. [ConsensusPlacement.preBuilt] hands the bootstrap a caller-constructed node (e.g. a
 *   test double) that the admission wait then observes unchanged. Must seat
 *   [AuthoritySeating.SessionPeers] — see [gameHost].
 * @param presenceClock The monotonic time the lobby presence replicator ([GamePresence]) times peer
 *   eviction and its stale-digest skip on. Production leaves the default,
 *   [MonotonicMillis.System]. Under a `TestDispatcher` this call throws
 *   while this is still the default, so a test must pass
 *   `MonotonicMillis { testScheduler.currentTime }`. See [gameHost].
 * @param presenceRandom The RNG the presence replicator draws its anti-entropy peer from.
 *   Production leaves the default, [Random.Default]. Under a `TestDispatcher` this call throws
 *   while this is still the default, so a test must pass a
 *   seeded `Random(seed)`.
 * @param presenceWallClock The time of day, so that what this peer declares replaces what an earlier run under the same
 *   peer id left on the others' boards. Not [presenceClock], which starts again with each run. Production leaves the
 *   default, [Clock.System]. Under a `TestDispatcher` this call throws while this is still the default, so a
 *   test must pass a `Clock` that reads virtual time.
 * @param overlay Optional gossip-flood wrapper for the broadcast plane (presence + app); `null`
 *   (default) gives a flat mux. When non-null it must match the host's overlay so both sides speak
 *   the same broadcast envelope; Raft/heartbeat stay below the flood (#1370). See [gameNode].
 * @throws IllegalArgumentException if [placement] does not seat [AuthoritySeating.SessionPeers].
 * @throws RosterFullException if the host has already filled all seats and this peer is not in
 *   the final voter set.
 * @throws JoinTimeoutException if neither admission nor a roster-full signal arrives within
 *   [joinAdmissionTimeout]. After this one and [RosterFullException] this peer's node goes on until the scope is cancelled (#4942). So
 *   call this in a scope of its own, and cancel that before another try with the same [storage].
 *
 * @sample us.tractat.kuilt.game.sampleGameHostJoin
 */
public suspend fun CoroutineScope.gameJoin(
    seam: Seam,
    storage: RaftStorage = InMemoryRaftStorage(),
    raftConfig: RaftConfig = RaftConfig(),
    joinAdmissionTimeout: Duration = DEFAULT_JOIN_ADMISSION_TIMEOUT,
    identity: ClientIdentity = ClientIdentity.Auto,
    placement: ConsensusPlacement = ConsensusPlacement.SessionOwned,
    @IntroducedAt("0.7.9") presenceClock: MonotonicMillis = MonotonicMillis.System,
    @IntroducedAt("0.7.9") presenceRandom: Random = Random.Default,
    @IntroducedAt("0.8.0") presenceWallClock: Clock = Clock.System,
    overlay: (CoroutineScope.(Seam) -> Seam)? = null,
): GameSession {
    requireSessionPeerSeating(placement, entryPoint = "gameJoin")
    checkReplicationTimeUnderTestDispatcher(
        scope = this,
        entryPoint = "gameJoin",
        clockParameter = "presenceClock",
        clock = presenceClock,
        randomParameter = "presenceRandom",
        random = presenceRandom,
    )
    checkWallClockUnderTestDispatcher(this, entryPoint = "gameJoin", parameter = "presenceWallClock", presenceWallClock)
    val mux = MuxSeam(seam, this)
    val raftSeam = mux.channel(RAFT_CHANNEL)
    val (presenceSeam, appMux) = broadcastPlane(mux, overlay)

    val self = NodeId(seam.selfId.value)

    // Announce presence (non-host) so the host's convergence wait sees us promptly.
    val presence = GamePresence(presenceSeam, this, raftConfig.expectVirtualTime, presenceClock, presenceRandom, presenceWallClock)
    answerHeartbeatPings(mux.channel(HEARTBEAT_CHANNEL), presence)
    presence.declarePresent()

    // Start as a learner with no known voters. The host's changeMembership will commit a
    // config that promotes us to voter; recomputeMembership then transitions role to Follower.
    val node = placement.node(
        this,
        ConsensusBinding(
            self = self,
            transport = SeamRaftTransport(raftSeam),
            sessionMembership = ClusterConfig(voters = emptySet(), learners = setOf(self)),
            storage = storage,
            raftConfig = raftConfig,
            identity = identity,
            channels = mux::channel,
        ),
    )

    awaitAdmissionOrThrow(node, presence, self, joinAdmissionTimeout)
    return GameSession(node, seam, appMux, presence)
}

/**
 * Join a game session over [seam] as a **permanent, non-voting spectator learner**.
 *
 * A spectator receives the full committed log (log replication + chunked InstallSnapshot)
 * and follows the game live, but **never votes** and **never counts toward quorum**. The
 * session's voter quorum is unaffected by how many spectators are present — two voters can
 * still commit with a spectator watching.
 *
 * **Host opt-in required.** The host must call [gameHost] with `allowSpectators = true` and
 * `maxSpectators >= 1`. If spectators are disabled (the default) or the cap is already reached,
 * [gameSpectate] throws [SpectatorsClosedException] — never a silent hang. It does so once no leader has
 * spoken to this peer for `raftConfig.electionTimeoutMax`, since a spectator who comes back to a full
 * gallery can still have his place in it.
 *
 * **Coming back.** A spectator who returns with his old [storage] waits for the host like any other. If the
 * host is gone, that ends in [SpectateTimeoutException].
 *
 * **An app that is too old.** If a newer kuilt has written something in the log that this one cannot read, this returns all the same. Watch
 * [us.tractat.kuilt.raft.RaftNode.needsUpdate] on [GameSession.node], and ask the user for an update.
 *
 * **No promotion.** A spectator's [GameSession.node] role stays [RaftRole.Learner]. Unlike [gameJoin]'s
 * learner, he is not promoted to voter on admission. To play, he closes this session and comes back
 * through [gameJoin], under the same peer id if he likes, and gets a seat if one is open. A player the
 * host has evicted gets none again in this session once every seat has been taken for the first time.
 * Promoting a spectator mid-game, which handing a live game's leadership to him would need, is deferred
 * to #1445. One thing can still seat him: any peer can write his entry on the lobby board (#3080), and
 * the host believes one that says he plays.
 *
 * **Losing his place.** With a `livenessConfig` the host gives a spectator's place away once his link has
 * been gone for longer than the `reconnectWindow`. If his link comes back later he is let in again when a
 * place is free. If the gallery is full by then, he gets no more of the game, and nothing tells him.
 *
 * **Coming back to watch after leaving a seat.** A voter who called [GameSession.leave] and returns here
 * under the same peer id gives his seat up first, and is a learner once the host has freed it. Only a
 * host with a `livenessConfig` frees it. On a host without one he is still a voter: this returns, he
 * follows the game, and his role is not [RaftRole.Learner].
 *
 * **Internal multiplexing.** [gameSpectate] wraps [seam] in a [MuxSeam] and routes Raft
 * traffic on channel tag 1, lobby presence on channel tag 2, and the application-envelope
 * [NamedMux] on channel tag 3 — matching [gameHost]'s channels. The caller passes a plain
 * [Seam]; muxing is internal. Ride extra application traffic over [GameSession.appChannel].
 *
 * **Do not collect `seam.incoming` after calling this** (ADR-034 single-collection).
 *
 * @param storage Durable Raft state. Defaults to [InMemoryRaftStorage].
 * @param raftConfig Timing and behaviour parameters. Tests pass
 *   `RaftConfig(expectVirtualTime = true)` (D4).
 * @param spectateAdmissionTimeout Upper bound on waiting for the host to either admit this
 *   spectator or signal spectators-closed. If this bound expires before either signal arrives,
 *   [gameSpectate] throws [SpectateTimeoutException]. The default is sized to clear a typical
 *   WAN round-trip; lower it in tests where you want the backstop to fire quickly.
 * @param identity How this spectator obtains its Raft §8 dedup id. [ClientIdentity.Auto] (default)
 *   mints a per-incarnation auto id. A spectator never proposes, so this is rarely needed; accepted
 *   for symmetry with the other bootstrap paths. See [us.tractat.kuilt.raft.ClientSessionTable].
 * @param placement How this session obtains its consensus node. The default
 *   [ConsensusPlacement.SessionOwned] constructs the permanent-learner node — today's behaviour.
 *   Must seat [AuthoritySeating.SessionPeers] — see [gameHost].
 * @param presenceClock The monotonic time the lobby presence replicator ([GamePresence]) times peer
 *   eviction and its stale-digest skip on. Production leaves the default,
 *   [MonotonicMillis.System]. Under a `TestDispatcher` this call throws
 *   while this is still the default, so a test must pass
 *   `MonotonicMillis { testScheduler.currentTime }`. See [gameHost].
 * @param presenceRandom The RNG the presence replicator draws its anti-entropy peer from.
 *   Production leaves the default, [Random.Default]. Under a `TestDispatcher` this call throws
 *   while this is still the default, so a test must pass a
 *   seeded `Random(seed)`.
 * @param presenceWallClock The time of day, so that what this peer declares replaces what an earlier run under the same
 *   peer id left on the others' boards. Not [presenceClock], which starts again with each run. Production leaves the
 *   default, [Clock.System]. Under a `TestDispatcher` this call throws while this is still the default, so a
 *   test must pass a `Clock` that reads virtual time.
 * @param overlay Optional gossip-flood wrapper for the broadcast plane (presence + app); `null`
 *   (default) gives a flat mux. When non-null it must match the host's overlay; Raft/heartbeat stay
 *   below the flood (#1370). See [gameNode].
 * @throws IllegalArgumentException if [placement] does not seat [AuthoritySeating.SessionPeers].
 * @throws SpectatorsClosedException if the host has spectators disabled or the cap is full.
 * @throws SpectateTimeoutException if neither admission nor a spectators-closed signal arrives
 *   within [spectateAdmissionTimeout]. After this one and [SpectatorsClosedException] this peer's node goes on until the scope is
 *   cancelled (#4942). So call this in a scope of its own, and cancel that before another try with the same [storage].
 */
public suspend fun CoroutineScope.gameSpectate(
    seam: Seam,
    storage: RaftStorage = InMemoryRaftStorage(),
    raftConfig: RaftConfig = RaftConfig(),
    spectateAdmissionTimeout: Duration = DEFAULT_SPECTATE_ADMISSION_TIMEOUT,
    identity: ClientIdentity = ClientIdentity.Auto,
    placement: ConsensusPlacement = ConsensusPlacement.SessionOwned,
    @IntroducedAt("0.7.9") presenceClock: MonotonicMillis = MonotonicMillis.System,
    @IntroducedAt("0.7.9") presenceRandom: Random = Random.Default,
    @IntroducedAt("0.8.0") presenceWallClock: Clock = Clock.System,
    overlay: (CoroutineScope.(Seam) -> Seam)? = null,
): GameSession {
    requireSessionPeerSeating(placement, entryPoint = "gameSpectate")
    checkReplicationTimeUnderTestDispatcher(
        scope = this,
        entryPoint = "gameSpectate",
        clockParameter = "presenceClock",
        clock = presenceClock,
        randomParameter = "presenceRandom",
        random = presenceRandom,
    )
    checkWallClockUnderTestDispatcher(this, entryPoint = "gameSpectate", parameter = "presenceWallClock", presenceWallClock)
    val mux = MuxSeam(seam, this)
    val raftSeam = mux.channel(RAFT_CHANNEL)
    val (presenceSeam, appMux) = broadcastPlane(mux, overlay)

    val self = NodeId(seam.selfId.value)

    // Announce spectate intent so the host can enumerate spectator-intending replicas.
    val presence = GamePresence(presenceSeam, this, raftConfig.expectVirtualTime, presenceClock, presenceRandom, presenceWallClock)
    presence.declareSpectate()

    // Start as a learner with no known voters. The host will commit a config that includes
    // this peer in the learners set; the spectator never leaves Learner role.
    val node = placement.node(
        this,
        ConsensusBinding(
            self = self,
            transport = SeamRaftTransport(raftSeam),
            sessionMembership = ClusterConfig(voters = emptySet(), learners = setOf(self)),
            storage = storage,
            raftConfig = raftConfig,
            identity = identity,
            channels = mux::channel,
        ),
    )

    awaitSpectatorAdmissionOrThrow(node, presence, self, spectateAdmissionTimeout, raftConfig.electionTimeoutMax)
    return GameSession(node, seam, appMux)
}

/**
 * Builds the application-envelope [NamedMux] for [gameNode], placing it above the [overlay] flood
 * when one is supplied and directly on [mux] otherwise.
 *
 * `overlay == null` (LAN / roster-given / in-memory): the app envelope rides [APP_ENVELOPE_CHANNEL]
 * of the raw-seam [mux] directly — flat, byte-identical to the pre-#1370 layout.
 *
 * `overlay != null`: the flood is confined to [BROADCAST_CHANNEL]. The overlay wraps that one
 * channel, a second mux ([bmux]) rides the overlay, and the app envelope lives on the *sub-mux's*
 * [APP_ENVELOPE_CHANNEL] — so application broadcasts flood room-wide while Raft ([RAFT_CHANNEL], a
 * sibling channel of [mux]) stays below the flood and cannot be laundered by origin-restamping.
 */
private fun CoroutineScope.appMuxOver(mux: MuxSeam, overlay: (CoroutineScope.(Seam) -> Seam)?): NamedMux =
    if (overlay == null) {
        NamedMux(mux.channel(APP_ENVELOPE_CHANNEL), this)
    } else {
        val bmux = MuxSeam(overlay(mux.channel(BROADCAST_CHANNEL)), this)
        NamedMux(bmux.channel(APP_ENVELOPE_CHANNEL), this)
    }

/**
 * Builds the broadcast plane — the presence [Seam] and the application-envelope [NamedMux] — for the
 * appoint-the-host paths ([gameHost] / [gameJoin] / [gameSpectate]), placing **both** above the
 * [overlay] flood when one is supplied and directly on [mux] otherwise.
 *
 * Presence must ride the flood (its [Quilter] broadcasts deltas room-wide), so it sits on the same
 * plane as the app envelope: the raw [mux] when `overlay == null`, or a sub-mux over the overlay
 * when non-null. Raft ([RAFT_CHANNEL]) and heartbeat ([HEARTBEAT_CHANNEL]) are sibling channels of
 * the *outer* [mux] and therefore stay below the flood — the commit-safety layering of #1370.
 */
private fun CoroutineScope.broadcastPlane(
    mux: MuxSeam,
    overlay: (CoroutineScope.(Seam) -> Seam)?,
): Pair<Seam, NamedMux> {
    val plane = if (overlay == null) mux else MuxSeam(overlay(mux.channel(BROADCAST_CHANNEL)), this)
    return plane.channel(PRESENCE_CHANNEL) to NamedMux(plane.channel(APP_ENVELOPE_CHANNEL), this)
}

/**
 * Guards the appoint-the-host bootstrap paths against a [AuthoritySeating.CoreVoters] placement.
 *
 * [gameHost]'s admission machinery promotes session peers into voter seats (learner→voter), and
 * [gameJoin]'s admission signal is that promotion — both contradict a fixed external voter core,
 * where session peers must stay learners forever. The server-core topology bootstraps via
 * [gameNode] today; a hosted-path equivalent is a later slice of the unified-overlay plan.
 */
private fun requireSessionPeerSeating(placement: ConsensusPlacement, entryPoint: String) {
    require(placement.seating is AuthoritySeating.SessionPeers) {
        "$entryPoint promotes session peers to voter seats and supports only " +
            "AuthoritySeating.SessionPeers placements — bootstrap a server-core session via " +
            "gameNode with ConsensusPlacement.serverCore(...)"
    }
}

/**
 * Waits for the host's answer to a spectator, with a backstop timeout.
 *
 * Returns normally once a leader has let him in ([spectatorAnswers]). Throws [SpectatorsClosedException] if the gallery
 * is closed to him. Throws [SpectateTimeoutException] if [timeout] elapses before either.
 */
private suspend fun awaitSpectatorAdmissionOrThrow(
    node: RaftNode,
    presence: GamePresence,
    self: NodeId,
    timeout: Duration,
    leaderSpeaksWithin: Duration,
) {
    val admitted = withTimeoutOrNull(timeout) {
        spectatorAnswers(node, presence, self, leaderSpeaksWithin).first()
    } ?: throw SpectateTimeoutException()

    if (!admitted) throw SpectatorsClosedException()
}

/**
 * Whether somebody leads the group and has spoken to this node in this run. While the whole group waits for an update, the one who leads serves
 * nobody and no node shows a [RaftNode.leader], but [RaftNode.groupWaitsForUpdate] comes from it (#4572).
 */
private fun RaftNode.aLeaderSpeaks(): Flow<Boolean> = combine(leader, groupWaitsForUpdate) { leader, waits -> leader != null || waits }

/** [RaftNode.awaitLeadership], which would wait for good on a node that is too old for its log. Returns `false` on such a node. */
private suspend fun RaftNode.leadsUnlessTooOld(): Boolean =
    combine(role, needsUpdate) { role, tooOld -> if (tooOld) false else if (role is RaftRole.Leader) true else null }.filterNotNull().first()

/** For a node that was closed: it still writes what was on its way to it, and fails a later request once that is done. */
private suspend fun RaftNode.awaitLastWrite() {
    runCatchingCancellable { readIndex() }
}

/** Runs [host] on a [seam] that the caller of the entry point never sees, and closes it if nobody can host there because this app is too old. */
internal suspend fun closedIfTooOld(seam: Seam, host: suspend (Seam) -> GameSession): GameSession =
    try {
        host(seam)
    } catch (e: LogNeedsUpdateException) {
        withContext(NonCancellable) { seam.close() }
        throw e
    }

/** What the host has said to a spectator so far. */
private enum class SpectatorAnswer { None, Admitted, Closed }

/**
 * Emits `true` once a leader has let the spectator [self] in, and `false` once the gallery is closed to him.
 *
 * **Let in** is a [RaftNode.commitIndex] above zero, once [aLeaderSpeaks]. A leader speaks to a node only
 * once its own config has it, and the node cannot tell a config that names it from the one it was started with. The
 * leader is asked for because a restored snapshot sets the commit index with no host in sight (#4923).
 *
 * On a node that is too old for the first thing in its log the commit index stays at zero. [RaftNode.needsUpdate] counts as well then, so that
 * he gets his session, and his app can ask for the update (#4572).
 *
 * **Closed** is a mark for everybody on the board, and it stands while the gallery is full. So a spectator who comes back
 * can still have his place under it. The mark counts once no leader has spoken to him as a learner for
 * [leaderSpeaksWithin], in which a leader speaks to everyone in its config. A former voter whose seat is not free yet
 * hears the leader too, but has no place, so a closed gallery turns him away.
 */
@OptIn(ExperimentalCoroutinesApi::class)
private fun spectatorAnswers(
    node: RaftNode,
    presence: GamePresence,
    self: NodeId,
    leaderSpeaksWithin: Duration,
): Flow<Boolean> =
    combine(presence.spectatorsClosed, node.commitIndex, node.needsUpdate, node.aLeaderSpeaks(), node.membership) { closed, commitIndex, tooOld, spoken, config ->
        val heard = spoken && (commitIndex > 0L || tooOld)
        when {
            heard && (!closed || self in config.learners) -> SpectatorAnswer.Admitted
            closed -> SpectatorAnswer.Closed
            else -> SpectatorAnswer.None
        }
    }.distinctUntilChanged().transformLatest { answer ->
        when (answer) {
            SpectatorAnswer.None -> Unit
            SpectatorAnswer.Admitted -> emit(true)
            SpectatorAnswer.Closed -> {
                delay(leaderSpeaksWithin)
                emit(false)
            }
        }
    }

/**
 * Suspends until [predicate] matches an element of this flow, then emits [value] — the shared
 * shape behind [asAdmissionFlow] and [asRejectionFlow]: each races a "did the thing happen" signal against a timeout via [merge]
 * and [kotlinx.coroutines.flow.first], so they all reduce to "wait for a match, then emit a
 * fixed Boolean".
 */
private fun <T> Flow<T>.firstMatchThenEmit(value: Boolean, predicate: (T) -> Boolean): Flow<Boolean> =
    flow {
        first(predicate)
        emit(value)
    }

/**
 * Races admission against roster-full signal, with a backstop timeout.
 *
 * Returns normally once [node] has a seat from a leader ([asAdmissionFlow]). Throws [RosterFullException]
 * if [presence] signals admission-closed and [self] is not in the final voter set. Throws
 * [JoinTimeoutException] if [timeout] elapses before either signal arrives.
 */
private suspend fun awaitAdmissionOrThrow(
    node: RaftNode,
    presence: GamePresence,
    self: NodeId,
    timeout: Duration,
) {
    val admitted = withTimeoutOrNull(timeout) {
        merge(
            node.asAdmissionFlow(self),
            presence.admissionClosed.asRejectionFlow(self),
        ).first()
    } ?: throw JoinTimeoutException()

    if (!admitted) throw RosterFullException()
}

/**
 * `true` once this node's config names [self] as a voter and a leader has spoken to the node in this run (#4921).
 *
 * The leader is asked for because the config alone can be an old log's, which still seats a player who was evicted
 * since. A leader speaks to nobody outside its own config. [RaftNode.role] cannot answer this: it reads `Follower` on
 * every node that has not read its storage yet.
 *
 * The config is the latest in the node's log, not the latest committed one, which [RaftNode] does not show. So a
 * promotion that is undone because the host lost its leadership can still pass for a seat. So can the old seat of a
 * player who comes back with an empty log, while the host is seating him again: a long log arrives in several messages,
 * and after an early one its latest config can be the one that seated him before (#4924).
 */
private fun RaftNode.asAdmissionFlow(self: NodeId): Flow<Boolean> =
    combine(membership, aLeaderSpeaks()) { config, spoken -> spoken && self in config.voters }
        .firstMatchThenEmit(true) { seated -> seated }

/**
 * Maps the admission-closed flow to a Boolean emission: `false` when admission is closed and
 * [self] is not in the final voter set (i.e. this peer is rejected).
 *
 * Emits nothing if `self` IS in the final voter set — the admission flow wins in that case.
 */
private fun Flow<Set<NodeId>?>.asRejectionFlow(self: NodeId): Flow<Boolean> =
    firstMatchThenEmit(false) { voters -> voters != null && self !in voters }

/**
 * Declares this peer as host via [GamePresence] on [presenceSeam], waits — bounded by
 * [timeout] — until presence has converged with every peer connected at declaration time,
 * then arbitrates duplicate declarations by lowest NodeId.
 *
 * The convergence signal is honest under both clocks: it suspends until [GamePresence.announced]
 * contains an entry for every currently-connected peer (each peer announces itself — host via
 * `declareHost`, joiner via `declarePresent`), so the check inspects a genuinely-exchanged view
 * rather than a fixed time window. Under virtual time this completes as soon as the queued
 * Quilter coroutines deliver; under real time it waits for the actual round-trip. If a connected
 * peer never announces (e.g. it crashed mid-handshake, or a real-fabric round-trip exceeds
 * [timeout]), the wait falls through after [timeout] and the check proceeds on whatever has
 * converged — weaker detection, never a stuck host.
 *
 * When more than one host has declared, the lowest-NodeId declarant wins (returns normally to
 * proceed as the canonical host) and every other declared host throws (#584). Because every peer
 * converges on the same declared-host set, they agree on the winner without coordination.
 *
 * Returns the [GamePresence] instance so the caller can publish further signals (e.g.
 * [GamePresence.declareAdmissionClosed]) on the same presence channel after this check.
 *
 * @throws DuplicateHostException if another replica with a lower NodeId has also declared host.
 */
private suspend fun checkNotDuplicateHost(
    presence: GamePresence,
    presenceSeam: Seam,
    timeout: Duration,
): GamePresence {
    presence.declareHost()

    val connectedNow = (presenceSeam.peers.value - presenceSeam.selfId).map { ReplicaId(it.value) }.toSet()
    withTimeoutOrNull(timeout) {
        presence.announced.first { announced -> connectedNow.all { it in announced } }
    }

    val declaredHosts = presence.declaredHosts()
    if (declaredHosts.size <= 1) return presence // this peer is the only declared host — proceed.

    // Deterministic arbitration (#584): every peer has converged on the same declared-host set,
    // so each independently elects the lowest-NodeId declarant as the canonical host with no
    // extra round-trip. The winner proceeds; every other declared host fails fast. This replaces
    // the earlier all-or-nothing behaviour where a simultaneous race left the session with no
    // host at all (every declarant threw).
    val winner = declaredHosts.minByOrNull { it.value }
    if (presence.replica != winner) throw DuplicateHostException()
    return presence
}

/**
 * Default upper bound on [gameHost]'s presence-convergence wait. Sized to clear a typical WAN
 * round-trip; the wait normally returns much sooner, the moment presence has converged with the
 * connected peers. Exposed as the [gameHost] `hostDeclarationTimeout` parameter for tuning.
 */
private val DEFAULT_HOST_DECLARATION_TIMEOUT = 2.seconds

/**
 * Default backstop for [gameJoin]'s admission wait. Sized to clear a typical WAN round-trip
 * plus a full Raft election cycle. The structural signal ([GamePresence.admissionClosed]) is
 * the primary path; this fires only when the host crashes or the network partitions. Exposed
 * as the [gameJoin] `joinAdmissionTimeout` parameter for tuning (lower it in tests). Internal
 * (not private) so [gameJoinRoom] can reuse the same default.
 */
internal val DEFAULT_JOIN_ADMISSION_TIMEOUT = 10.seconds

/**
 * Default backstop for [gameSpectate]'s admission wait. Sized similarly to [gameJoin]'s.
 * Exposed as the [gameSpectate] `spectateAdmissionTimeout` parameter for tuning.
 */
private val DEFAULT_SPECTATE_ADMISSION_TIMEOUT = 10.seconds

/**
 * Admits synchronously up to [gameHost]'s return watermark — the full roster in
 * [ReturnPolicy.FullMembership] mode, a majority in [ReturnPolicy.Quorum] mode — then either
 * keeps admitting the remaining voters in the background or, if the roster is already full,
 * publishes admission-closed synchronously.
 *
 * The background loop (Quorum mode) runs on `this` (the caller's scope), so it stays alive until
 * the roster reaches [peerCount] or the scope is cancelled at session end — the admission door
 * does not close on a timer, so a latecomer is admitted whenever it connects, however late. A
 * leadership lost while it seats one ends that attempt, and it goes on once this host leads again
 * ([HostMembership.keepAdmitting], #3114). So does a config too large for the transport (#2721).
 * Before the watermark there is no session yet, so there either failure is thrown to [gameHost]'s
 * caller. Any other failure, a give-up included, propagates
 * (fail-loud, no swallow); cancellation tears admission down. Every membership change goes through
 * [membership], which the spectator and eviction loops share.
 *
 * @return the background loop's job, or null if the roster is already full.
 */
private suspend fun CoroutineScope.admitToReturnPolicy(
    seam: Seam,
    membership: HostMembership,
    peerCount: Int,
    presence: GamePresence,
    returnAt: ReturnPolicy,
): Job? {
    val returnThreshold = when (returnAt) {
        ReturnPolicy.FullMembership -> peerCount
        ReturnPolicy.Quorum -> peerCount / 2 + 1
    }
    admitVotersUntil(seam, membership, target = returnThreshold, presence)

    if (membership.voters.value.size < peerCount) {
        return launch {
            membership.keepAdmitting { admitVotersUntil(seam, membership, target = peerCount, presence) }
            presence.declareAdmissionClosed(membership.voters.value)
        }
    } else {
        // FullMembership mode (or Quorum with peerCount == 1): the roster is already full.
        // Publish the signal synchronously so any joiner that arrives after this point can
        // detect the full roster immediately without waiting for the background loop.
        presence.declareAdmissionClosed(membership.voters.value)
        return null
    }
}

/**
 * Launches [gameHost]'s reactive spectator management, running persistently in the background.
 * On every new spectator declaration:
 *   - If [allowSpectators] and the [maxSpectators] cap is not yet reached → admit the peer as a
 *     permanent learner.
 *   - Otherwise → publish spectators-closed. It stands until a place comes free, and for good if
 *     [allowSpectators] is `false`.
 *
 * A spectator gives his place up in two ways (#4837): he comes back to play and gets a seat, or his link is gone
 * for longer than [reconnectWindow]. Only the second goes by his link. The first goes by his entry on the board, which any
 * peer can write (#3080): while he is connected and a seat is open, a false "present" takes him out of the gallery and
 * seats him. He tells nobody that he leaves, since [GameSession.leave] does nothing for a spectator. With no
 * [reconnectWindow] nobody decides that he is gone, as for a voter's seat.
 *
 * A voter who left and came back to watch can still hold his seat (#3684). While the gallery is open he
 * waits, without holding up anyone else or taking a place, until the seat is free. The liveness monitor
 * frees it. With no monitor nobody does, so he stays a voter: he follows the game as one, and never
 * enters the gallery. A closed gallery turns him away, seated or not.
 *
 * Rejection is REACTIVE, not proactive: the `:sc` signal is only published AFTER a would-be
 * spectator has declared, guaranteeing that its Quilter is already subscribed and will receive
 * the rejection Delta. Publishing `:sc` eagerly (before any declaration) would race against the
 * peer's MuxSeam setup and silently lose the frame under StandardTestDispatcher.
 */
private fun CoroutineScope.launchSpectatorManagement(
    seam: Seam,
    membership: HostMembership,
    presence: GamePresence,
    allowSpectators: Boolean,
    maxSpectators: Int,
    reconnectWindow: Duration?,
): Job =
    launch {
        if (reconnectWindow != null) launch { freePlacesOfTheGone(seam, membership, reconnectWindow) }
        val placeFree = membership.spectators.map { allowSpectators && it.size < maxSpectators }
        val placed = combine(membership.spectators, membership.voters) { spectators, voters -> spectators + voters }
        membership.keepAdmitting {
            while (true) {
                // Only this loop admits spectators, so a place that is free stays free while it waits for the next one.
                if (placeFree.first()) {
                    presence.declareSpectatorsOpen()
                    membership.admitSpectator(nextSpectatorPeer(presence, seam, excluded = placed))
                } else if (somebodyIsTurnedAway(placeFree) { nextSpectatorPeer(presence, seam, excluded = membership.spectators) }) {
                    presence.declareSpectatorsClosed()
                    placeFree.first { it }
                }
            }
        }
    }

/** Waits for [nextSpectator] in a full gallery. `false` if a place comes free first. */
private suspend fun somebodyIsTurnedAway(placeFree: Flow<Boolean>, nextSpectator: suspend () -> NodeId): Boolean =
    merge(
        flow {
            nextSpectator()
            emit(true)
        },
        placeFree.filter { it }.map { false },
    ).first()

/**
 * Takes each spectator out whose link has been gone for all of [window], until cancelled. A link that comes back stops
 * the count. A link that is up and silent is not counted: a spectator answers no pings.
 */
private suspend fun freePlacesOfTheGone(seam: Seam, membership: HostMembership, window: Duration) {
    fun isAway(spectator: NodeId) = PeerId(spectator.value) !in seam.peers.value
    membership.keepAdmitting {
        coroutineScope {
            val gone = Channel<NodeId>(Channel.UNLIMITED)
            launch {
                val counting = mutableMapOf<NodeId, Job>()
                combine(membership.spectators, seam.peers) { _, _ -> }.collect {
                    val away = membership.spectators.value.filter(::isAway).toSet()
                    (counting.keys - away).forEach { counting.remove(it)?.cancel() }
                    (away - counting.keys).forEach { spectator ->
                        counting[spectator] = launch {
                            delay(window)
                            gone.send(spectator)
                        }
                    }
                }
            }
            // The change is made here, so that a link that comes back does not cancel it half way.
            for (spectator in gone) membership.dismissSpectator(spectator) { isAway(spectator) }
        }
    }
}

/**
 * Admit connecting voter peers as learner→voter until the cluster reaches [target] voters.
 *
 * Drives the shared admit loop used by both the synchronous return-watermark phase and the
 * background latecomer phase of [gameHost], and by [VoterLivenessMonitor]'s replacement. Each
 * promotion goes through [membership], which keeps every other member. Skips any admitted spectator
 * — a permanent learner must not consume a voter seat — until he says that he has come back to play,
 * and any peer in [excluded],
 * which is asked again each time the peers or the voters change.
 *
 * A joiner gets its seat once it has caught up (#4906), which mostly takes one round. One that takes longer stays a learner,
 * and is tried again after the others, for as long as there is a seat. So one that is away holds up neither the game nor,
 * for long, the players behind it. The host tries often at first, and then about ten times a second. Whoever still waits when the
 * [target] is reached is taken out of the group, and the loop that fills the seats after that starts with it anew. If there
 * is no such loop, or no seat, it stays out: a learner reads the game.
 *
 * The roster can fill without this loop, when a failed eviction turns out to have been undone (#4636).
 * This returns then, rather than seat one voter too many.
 */
internal suspend fun admitVotersUntil(
    seam: Seam,
    membership: HostMembership,
    target: Int,
    presence: GamePresence,
    excluded: () -> Set<NodeId> = { emptySet() },
) {
    var behind = emptySet<NodeId>()
    val asked = mutableSetOf<NodeId>()
    while (membership.voters.value.size < target) {
        val skipped = behind
        val joiner = if (skipped.isEmpty()) {
            nextVoterPeer(seam, membership, target, excluded, presence)
        } else {
            withTimeoutOrNull(CATCH_UP_PAUSE) { nextVoterPeer(seam, membership, target, { excluded() + skipped }, presence) }
        }
        behind = when {
            joiner == null -> {
                withTimeoutOrNull(ASK_AGAIN_PAUSE) { membership.voters.first { it.size >= target } }
                emptySet()
            }
            membership.seat(joiner, target, tries = if (asked.add(joiner)) CATCH_UP_TRIES else 1) -> skipped
            else -> skipped + joiner
        }
    }
    membership.dismissJoiners()
}

/**
 * [HostMembership.admitVoter] until [joiner] has caught up, for at most [tries], with a [CATCH_UP_PAUSE] after each. The
 * next one is not picked at once: it may be a peer that has not said yet that it only wants to watch.
 */
private suspend fun HostMembership.seat(joiner: NodeId, seats: Int, tries: Int): Boolean {
    repeat(tries) {
        if (admitVoter(joiner, seats)) return true
        delay(CATCH_UP_PAUSE)
    }
    return false
}

/** How long the host waits before it tries again to seat a joiner that has not caught up yet. */
private val CATCH_UP_PAUSE = 10.milliseconds
private const val CATCH_UP_TRIES = 25

/** How long it waits once everybody it could seat has had [CATCH_UP_TRIES]. They are on slow links, or away. */
private val ASK_AGAIN_PAUSE = 100.milliseconds

/**
 * Suspends until a voter-intending peer appears in [seam.peers] that is neither an admitted voter,
 * an admitted spectator who still watches, nor in [excluded], then returns that peer's [NodeId]. Returns null if the
 * roster reaches [target] voters first.
 *
 * Spectator NodeIds are excluded: they are identified by checking [presence.spectating] and
 * mapping to [NodeId]. This ensures a spectator peer connecting to the mesh never consumes
 * a voter seat — the voter loop simply waits past it for the next non-spectator peer.
 */
private suspend fun nextVoterPeer(
    seam: Seam,
    membership: HostMembership,
    target: Int,
    excluded: () -> Set<NodeId>,
    presence: GamePresence,
): NodeId? {
    // Combine peers, declared spectators and the admitted rosters so the exclusion set refreshes whenever
    // any of them changes: a spectator that declares just before connecting is still excluded, one that
    // comes back to play is not (#4828, #4837), and a peer another admission loop has just admitted is not picked again.
    return combine(
        seam.peers,
        presence.spectating,
        presence.playing,
        membership.voters,
        membership.spectators,
    ) { peerSet, _, _, voters, spectators ->
        // The board is read here: what its two flows deliver can be older than the peer that `peers` shows.
        val inTheGallery = spectators - presence.players().map { NodeId(it.value) }.toSet()
        val allExcluded = voters + inTheGallery + excluded() + presence.spectators().map { NodeId(it.value) }
        val full = voters.size >= target
        NextVoter(full, peerSet.map { NodeId(it.value) }.firstOrNull { !full && it !in allExcluded })
    }
        .first { it.rosterFull || it.joiner != null }
        .joiner
}

private class NextVoter(val rosterFull: Boolean, val joiner: NodeId?)

/**
 * Suspends until a new spectator-intending peer appears in [presence.spectators] whose NodeId
 * is not in [excluded], then returns that peer's [NodeId]. [excluded] is read again as it changes.
 *
 * Matches presence declarations to connected peers via [seam.peers] to ensure the declaring
 * replica is actually reachable before trying to admit it.
 */
private suspend fun nextSpectatorPeer(
    presence: GamePresence,
    seam: Seam,
    excluded: Flow<Set<NodeId>>,
): NodeId {
    // Combine spectator declarations with connected peers so the result stays fresh as
    // new declarations arrive, a returning peer's included, or new peers connect.
    return combine(presence.spectating, seam.peers, excluded) { _, peerSet, excludedIds ->
        // Read here, as in [nextVoterPeer].
        val spectatorNodeIds = presence.spectators().map { NodeId(it.value) }.toSet()
        val connectedPeerIds = peerSet.map { NodeId(it.value) }.toSet()
        (spectatorNodeIds intersect connectedPeerIds - excludedIds).firstOrNull()
    }
        .filterNotNull()
        .first()
}
