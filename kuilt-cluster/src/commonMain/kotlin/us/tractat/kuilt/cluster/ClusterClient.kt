/**
 * # kuilt-cluster — server-cluster facade for kuilt-raft
 *
 * `ClusterClient` is the client-side entry point: it wraps a Raft learner node,
 * proposes commands through the leader (forwarding is handled by the engine), and
 * exposes a stable API for tier-(a) failover tests.
 *
 * See `module.md` for the full scope and S3a/S3b/S3c breakdown.
 */
@file:OptIn(ExperimentalVersionOverloading::class)

package us.tractat.kuilt.cluster

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.Tag
import us.tractat.kuilt.core.util.ExponentialBackoff
import us.tractat.kuilt.identity.DeviceKeyStore
import us.tractat.kuilt.raft.ClientId
import us.tractat.kuilt.raft.ClientIdentity
import us.tractat.kuilt.raft.ClusterConfig
import us.tractat.kuilt.raft.Committed
import us.tractat.kuilt.raft.InMemoryRaftStorage
import us.tractat.kuilt.raft.LogEntry
import us.tractat.kuilt.raft.NodeId
import us.tractat.kuilt.raft.RaftConfig
import us.tractat.kuilt.raft.RaftEnvelope
import us.tractat.kuilt.raft.RaftNode
import us.tractat.kuilt.raft.RaftRole
import us.tractat.kuilt.raft.RaftTransport
import us.tractat.kuilt.raft.raftNode
import us.tractat.kuilt.session.Room
import us.tractat.kuilt.session.ActAs
import us.tractat.kuilt.session.SeamRoomFactory
import us.tractat.kuilt.session.partition.EndpointSelector
import us.tractat.kuilt.session.partition.RoundRobinEndpointSelector
import us.tractat.kuilt.session.partition.ServerClusterReconnect
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

private val log = KotlinLogging.logger("us.tractat.kuilt.cluster.ClusterClient")

/** Base delay before the next endpoint after a failed join (full jitter, per [ExponentialBackoff]). */
private val JOIN_BACKOFF_BASE: Duration = 200.milliseconds

/** Cap on that delay: while the whole cluster is down, a client dials at least this often. */
private val JOIN_BACKOFF_CAP: Duration = 30.seconds

/**
 * A Raft learner-client that proposes commands through the cluster leader and
 * exposes the committed log stream for state-machine application.
 *
 * Obtain an instance via [clusterClientWithNode] (tests / caller-managed transport)
 * or via the [CoroutineScope.clusterClient] extension (production relay-room usage,
 * available in S3b once the Seam-reconnect transport adapter is wired).
 *
 * ## Exactly-once proposals
 *
 * [propose] (no-arg overload) delegates to [RaftNode.propose], which draws a monotonic
 * `requestId` internally, in memory, for this incarnation only. It is refused under
 * [ClientIdentity.Durable].
 *
 * [propose] with an explicit [requestId] is the public cross-crash exactly-once overload:
 * callers that persist a [requestId] and replay it after a crash get at-most-once
 * application of the command, via [us.tractat.kuilt.raft.ClientSessionTable.shouldApply].
 *
 * ## Failover model (S3a API contract; S3b wires the production path)
 *
 * On transport tear the underlying [ServerClusterReconnect] advances to the next
 * endpoint. The new server holds no seat for the client's device key — each server keeps its seats
 * and reconnect windows in memory — so it admits the client as a new member: a cross-server
 * reconnect is always a fresh join, **not** an error.
 *
 * @see clusterClientWithNode for the test / caller-managed-transport construction path.
 */
public class ClusterClient internal constructor(
    private val raftNode: RaftNode,
    /**
     * The job whose end releases what this client started besides [raftNode]: the reconnect loop, which
     * leaves its room and closes the relay as it ends, and stops the relay transport's pumps once it
     * has. An already-completed job when the caller manages the transport itself
     * ([clusterClientWithNode]).
     */
    private val connection: Job,
) {
    /**
     * The committed log stream — collect this to apply state-machine entries.
     *
     * Single-collection contract (mirrors [RaftNode.committed]): collect once per
     * [ClusterClient]; fan out with `shareIn` if multiple consumers are needed.
     */
    public val committed: Flow<Committed> get() = raftNode.committed

    /** The Raft role this client node holds (always [RaftRole.Learner] in the relay model). */
    public val role: StateFlow<RaftRole> get() = raftNode.role

    /**
     * Proposes [command] with an auto-minted, monotonic `requestId`.
     *
     * Suspends until a quorum commits the entry. On transport tear the Raft engine
     * throws [us.tractat.kuilt.raft.LeadershipLostException]; callers can retry with
     * the same `requestId` via the [propose(command, requestId)] overload.
     *
     * Returns the committed [LogEntry] — guaranteed to appear in [committed].
     *
     * @throws us.tractat.kuilt.raft.AutoSerialRefusedException if this client was built with
     *   [ClientIdentity.Durable], whose floor could not cover a serial the node drew for itself. Use
     *   the overload with a `requestId`.
     */
    public suspend fun propose(command: ByteArray): LogEntry =
        raftNode.propose(command)

    /**
     * Proposes [command] with a caller-pinned [requestId] for cross-crash exactly-once dedup.
     *
     * The caller must persist [requestId] before invoking this method: under
     * [ClientIdentity.Durable], as that identity's new `issuedThrough`. A retry with the same
     * [requestId] and the **same command bytes** coalesces to the original committed entry via
     * [us.tractat.kuilt.raft.ClientSessionTable.shouldApply]. A [requestId] names one command:
     * never reuse it for a different one. Retry before issuing a higher one, which abandons this one:
     * [ClientIdentity.Durable] says why.
     *
     * @throws us.tractat.kuilt.raft.RequestIdConflictException if the leader still holds a
     *   committed result for [requestId] and [command] differs from it. Nothing was appended; do
     *   not retry under the same [requestId].
     */
    public suspend fun propose(command: ByteArray, requestId: Long): LogEntry =
        raftNode.propose(command, requestId)

    /**
     * Close this client and end its connection: no further dials reach the fabric, the room it joined
     * has been left, and the relay transport's pumps have stopped. Idempotent.
     *
     * A join still in flight is cancelled. If the fabric finishes it anyway and hands back a seam, this
     * call waits for that and closes the seam. A fabric whose dial outlives the cancel without handing
     * anything back breaks [Loom.weave]'s contract and keeps its link, out of reach of this call.
     *
     * After this call further [propose] calls throw, but [committed] does **not** complete: it is a hot
     * flow on the real engine, so a collector of it stays suspended until its own scope is cancelled.
     * As [RaftNode.close] says, collectors tied directly to the owning scope stay parked until that scope
     * ends; none of them dials.
     *
     * Runs to the end even if the caller is already cancelled, since a host usually closes its clients
     * from a teardown path. Called from inside the reconnect loop itself, through a [Loom] that closes
     * the client, it returns without waiting for that loop, which ends at its next suspension.
     *
     * **How long it can take.** It waits for the room's leave, which is shielded from cancellation, sends
     * its goodbye first and closes the seam only after that. The goodbye is given one heartbeat interval,
     * and never more than 5 seconds, against a peer that has stopped reading. A seam whose send ignores
     * cancellation can take longer, and the seam's own close has no bound here.
     */
    public suspend fun close() {
        // Read before the shield: inside it, the current job's parent is NonCancellable, not the caller.
        val caller = currentCoroutineContext()[Job]
        withContext(NonCancellable) {
            // Stop dialling first, and wait last, so a seam slow to close cannot hold up the node.
            connection.cancel()
            try {
                raftNode.close()
            } catch (failure: Throwable) {
                log.warn(failure) { "cluster-client: node close failed" }
            }
            if (caller?.isOrDescendsFrom(connection) != true) connection.join()
        }
    }
}

/**
 * Constructs a [ClusterClient] wrapping [raftNode] directly.
 *
 * This is the primary construction path for:
 * - **Tests** — pass a `FakeRaftNode` from `:kuilt-raft-test` or a sim-wired real
 *   [RaftNode] from `MultiNodeRaftSim`.
 * - **Callers managing their own transport** — construct a [RaftNode] over a
 *   `SeamRaftTransport`, then wrap it here.
 *
 * The S3b [CoroutineScope.clusterClient] extension will be the production relay-room entry
 * point once the Seam-reconnect transport adapter is available.
 */
public fun clusterClientWithNode(raftNode: RaftNode): ClusterClient =
    ClusterClient(raftNode, connection = Job().apply { complete() })

/**
 * Configuration for a [ClusterClient]'s endpoint rotation on transport tear.
 *
 * Passed to [CoroutineScope.clusterClient] (S3b) and available for tests that exercise
 * the reconnect policy in isolation.
 *
 * @param endpoints Ordered list of server endpoint [Tag]s. Must be non-empty.
 * @param selector Strategy for picking the next endpoint after a tear. Defaults to
 *   deterministic round-robin starting at index 0.
 */
public data class ClusterEndpoints(
    val endpoints: List<Tag>,
    val selector: EndpointSelector = RoundRobinEndpointSelector(startIndex = 0),
) {
    init {
        require(endpoints.isNotEmpty()) { "endpoints must be non-empty" }
    }

    /** Builds the [ServerClusterReconnect] helper for these endpoints. */
    public fun toReconnect(): ServerClusterReconnect =
        ServerClusterReconnect(endpoints = endpoints, selector = selector)
}

/**
 * Constructs a [ClusterClient] connected to the relay-room cluster.
 *
 * Manages the full connect → use → reconnect lifecycle:
 * 1. Connects to the initial endpoint via [loom].
 * 2. Backs a [ManagedSeam] with the resulting [us.tractat.kuilt.core.Seam].
 * 3. Constructs a single [RaftNode] over a [playerRelayTransport] on that seam — it lives
 *    for the [ClusterClient] lifetime, across reconnects.
 * 4. On transport tear: advances [ServerClusterReconnect] to the next endpoint,
 *    re-joins via [loom], and swaps the backing [us.tractat.kuilt.core.Seam] in the
 *    [ManagedSeam] — the [RaftNode] is **not** recreated.
 * 5. If a join throws, the first one included, logs it, moves to the next endpoint and tries again after
 *    a randomised wait that grows to 30 seconds. It never gives up, so a client may be started before
 *    its servers are. An [Error] is not retried: it reaches the receiver scope.
 *
 * ## Cross-server resume
 *
 * A cross-server failover is always a fresh join (#532): each server keeps its seats and its
 * reconnect windows in memory, per room instance, so the next server holds no seat for the client's
 * device key. This extension therefore always performs a plain `loom.join()` on every reconnect:
 * there is no attempt to restore a seat at the Seam level.
 *
 * ## Dispatcher injection
 *
 * The [CoroutineScope] receiver IS the dispatcher injection point. All background work
 * (reconnect loop, relay coroutines inside [ManagedSeam]) runs on the caller's
 * dispatcher. No real-clock defaults are introduced.
 *
 * @param loom The [Loom] fabric for connecting to server endpoints.
 * @param clusterEndpoints Endpoint list and rotation policy.
 * @param clientNodeId Stable [NodeId] for this client — must be in [ClusterConfig.learners].
 * @param clusterConfig Full cluster membership (voters + this learner).
 * @param raftConfig Raft timing and dedup configuration.
 * @param deviceKeyStore This client's device key store. **Required**: see
 *   [us.tractat.kuilt.session.SeamRoomFactory] for why, and what to pass. Every room the reconnect
 *   loop joins, on any endpoint, is this one device, so they all share it.
 * @param actAs Who this client speaks as, on every join the reconnect loop makes: see
 *   [us.tractat.kuilt.session.ActAs]. **Required**, and a value rather than a provider: a client is
 *   one learner for its whole life, so a failover never rejoins as someone else. A device with no
 *   personas passes `ActAs.Device`.
 * @param deviceId This client's device id, the app's own. **Required**, beside [deviceKeyStore]: every
 *   join the reconnect loop makes sends it, and each server records it as the member's
 *   `MemberIdentity.deviceId`. Read once per join, so a reconnect after the id changed sends the new
 *   one; see [us.tractat.kuilt.session.SeamRoomFactory]. A client acting as a persona sends the
 *   persona's own `localDeviceId` instead and never calls this.
 * @param identity How this client obtains its Raft §8 dedup id. [ClientIdentity.Auto] (default)
 *   mints a per-incarnation id; pass [ClientIdentity.Durable] with a stable [ClientId] and its
 *   persisted floor for cross-crash exactly-once. **The floor is what makes a restart survivable:**
 *   this client keeps its log in memory, so replication brings the earlier incarnation's entries
 *   back on every boot. A floor covering them makes them this id's own. One behind them fails its
 *   node with [us.tractat.kuilt.raft.ClientIdCollisionException], unless the voters have compacted
 *   past them: the client then boots clean, and its next serial is a reuse a consumer's table drops.
 * @param clock Injected clock for session resume-token timestamps. **Required** — no real-clock
 *   default (prevents silent virtual-time breakage per the "optional ≠ tuning" policy).
 *   Threaded into the room-layer [SeamRoomFactory], which stamps reconnect-token `issuedAt`
 *   timestamps and drives partition detection. (Cross-*server* resume is always terminally refused
 *   per the in-memory per-room reconnect registry, so the token is issued but never consumed
 *   across a failover — the clock still governs same-server room timing.)
 * @param instance This process's name among the processes that share [deviceKeyStore], such as one
 *   browser tab among several (#4256), passed to the room factory as its `instance`. Two clients of
 *   one device acting as one persona need two names, or they present one peer id and take each
 *   other's seat. Keep it the same when the process comes back. `null`, the default, names none and
 *   leaves the id as it was. See [us.tractat.kuilt.session.SeamRoomFactory].
 * @throws IllegalArgumentException if [clusterConfig] has no voters and does not name [clientNodeId]
 *   among its learners — the bootstrap shape `raftNode` refuses. A config with the cluster's voters in
 *   it, as documented above, never reaches this.
 */
public fun CoroutineScope.clusterClient(
    loom: Loom,
    clusterEndpoints: ClusterEndpoints,
    clientNodeId: NodeId,
    clusterConfig: ClusterConfig,
    raftConfig: RaftConfig,
    deviceKeyStore: DeviceKeyStore,
    actAs: ActAs,
    deviceId: () -> String,
    identity: ClientIdentity = ClientIdentity.Auto,
    clock: () -> Instant,
    @IntroducedAt("0.7.9") instance: String? = null,
): ClusterClient {
    val reconnect = clusterEndpoints.toReconnect()
    return buildClusterClient(
        scope = this,
        loom = loom,
        reconnect = reconnect,
        clientNodeId = clientNodeId,
        clusterConfig = clusterConfig,
        raftConfig = raftConfig,
        deviceKeyStore = deviceKeyStore,
        actAs = actAs,
        deviceId = deviceId,
        identity = identity,
        clock = clock,
        instance = instance,
    )
}

/**
 * Internal wiring: creates the [ManagedSeam], the relay [RaftTransport], the [RaftNode],
 * and the reconnect loop.
 *
 * Separated from the public extension so tests can inject a pre-configured [ServerClusterReconnect].
 *
 * ## The relay dialect (identity-preserving, dest-routed)
 *
 * The client's Raft transport is a [playerRelayTransport] over a swappable [ManagedSeam]:
 * every send is wrapped as `RaftRelay(origin = clientId, dest = <leader NodeId>)` and
 * addressed to the single relay server; every inbound relay frame surfaces as
 * `RaftEnvelope(from = relay.origin)` — the **true voter**, never the relay id. The inner
 * transport is a [NoPeerRaftTransport] so every Raft send is forced through the relay.
 *
 * A down-frame is trusted only when its `origin` is a **current voter**, read live from
 * [RaftNode.membership] per frame (see [playerRelayTransport]) — so the relay server need
 * not be a voter and a co-player cannot forge an `AppendEntries` the server forwards down.
 *
 * ## Startup sequence
 *
 * [ManagedSeam] starts with no backing seam — [broadcast]/[sendTo] drop until the first
 * [ManagedSeam.swap]. The [RaftNode] is constructed immediately (non-suspend); the
 * `voters` provider reads its live membership (falling back to the configured voters until
 * the node reference is assigned, which happens before any frame flows). The reconnect
 * loop (launched in [scope]) performs the first `SeamRoomFactory.join()` and swaps in the
 * resulting `room.channel("raft")` seam.
 *
 * ## Room-level join
 *
 * Each connect uses [SeamRoomFactory] so the client participates in the admit handshake
 * expected by [us.tractat.kuilt.websocket.KtorRoomHost] / [us.tractat.kuilt.cluster.ServerCluster].
 * The Raft transport rides on [Room.channel] `"raft"`, which provides admit-gated message
 * delivery, isolated from session-layer frames. On transport tear [SeamState.Torn] propagates from
 * the underlying seam through to the channel seam, triggering the reconnect loop, which leaves that
 * room and swaps the [ManagedSeam] — the [RoutedRaftTransport] and [RaftNode] live untouched across
 * failover.
 *
 * A cross-server reconnect is always a fresh join (#532): the next server holds no seat for the
 * client, so no restore is attempted.
 */
internal fun buildClusterClient(
    scope: CoroutineScope,
    loom: Loom,
    reconnect: ServerClusterReconnect,
    clientNodeId: NodeId,
    clusterConfig: ClusterConfig,
    raftConfig: RaftConfig,
    deviceKeyStore: DeviceKeyStore,
    actAs: ActAs,
    deviceId: () -> String,
    identity: ClientIdentity,
    clock: () -> Instant,
    instance: String?,
): ClusterClient {
    val managedSeam = ManagedSeam(scope = scope, selfId = PeerId(clientNodeId.value))

    // Late-bound so `voters` reads the node's LIVE committed voters per frame. The
    // transport is constructed before the node, but no frame flows until the reconnect
    // loop's first swap — by then raftNodeRef is assigned. The clusterConfig fallback
    // covers only the pre-first-frame window and holds the same voter set anyway.
    var raftNodeRef: RaftNode? = null
    // A child of its own, drawn before the node runs: a Random is not thread-safe, and the node keeps
    // drawing election timeouts from raftConfig's.
    val joinBackoff = ExponentialBackoff(
        base = JOIN_BACKOFF_BASE,
        cap = JOIN_BACKOFF_CAP,
        random = Random(raftConfig.random.nextLong()),
    )
    val transport = playerRelayTransport(
        inner = NoPeerRaftTransport(clientNodeId),
        relayChannel = managedSeam,
        voters = { raftNodeRef?.membership?.value?.voters ?: clusterConfig.voters },
        scope = scope,
    )
    val raftNode = scope.raftNode(
        clusterConfig = clusterConfig,
        transport = transport,
        storage = InMemoryRaftStorage(),
        raftConfig = raftConfig,
        identity = identity,
    )
    raftNodeRef = raftNode

    // Reconnect loop: join (Room) → swap channel → await tear → leave → rotate → re-join → repeat.
    // A join that throws skips straight to the rotate, after a back-off.
    // It is the only owner of the room it joined, so every way it can end leaves that room.
    val reconnectLoop = scope.launch {
        val factory = SeamRoomFactory(loom = loom, scope = scope, clock = clock, deviceKeyStore = deviceKeyStore, actAs = { actAs }, deviceId = deviceId, instance = instance)
        var room: Room? = null
        var failedJoins = 0
        try {
            while (true) {
                // The shielded leave below cannot be interrupted and returning from it checks nothing,
                // so a cancel that landed during it would otherwise reach the fabric as one more dial.
                currentCoroutineContext().ensureActive()
                val joined = try {
                    factory.join(reconnect.currentEndpoint())
                } catch (failure: Exception) {
                    // Ours ends the loop. One the fabric minted is a failed join like any other (#3110).
                    currentCoroutineContext().ensureActive()
                    val wait = joinBackoff.delay(failedJoins++)
                    log.warn { "cluster-client: join failed, trying the next endpoint in $wait: $failure" }
                    reconnect.advanceEndpoint()
                    delay(wait)
                    continue
                }
                room = joined
                failedJoins = 0
                val channel = joined.channel("raft")
                managedSeam.swap(channel)

                // Wait for the current channel seam to tear (propagated from the underlying WS seam).
                channel.state.first { it is SeamState.Torn }

                // A torn room left alone keeps re-dialling its own endpoint to resume, and if that
                // worked this client would hold two rooms. Cross-server resume is always terminally
                // refused per #532, so leave it, rotate to the next endpoint and join fresh.
                room = null
                leaveShielded(joined)
                reconnect.onTransportTear()
            }
        } finally {
            withContext(NonCancellable) {
                try {
                    managedSeam.close()
                } catch (failure: Throwable) {
                    log.debug { "cluster-client: relay close failed: $failure" }
                }
            }
            room?.let { leaveShielded(it) }
        }
    }

    // Not in the loop's `finally`: a loop cancelled before its first dispatch never runs its body.
    reconnectLoop.invokeOnCompletion { transport.close() }

    return ClusterClient(raftNode, connection = reconnectLoop)
}

/** Best-effort, and shielded so a cancelled reconnect loop still gets it done. */
private suspend fun leaveShielded(room: Room) {
    withContext(NonCancellable) {
        try {
            room.leave()
        } catch (failure: Throwable) {
            log.debug { "cluster-client: room leave failed: $failure" }
        }
    }
}

/** Whether a coroutine running as this job would wait on itself by joining [ancestor]. */
@OptIn(ExperimentalCoroutinesApi::class)
private fun Job.isOrDescendsFrom(ancestor: Job): Boolean =
    generateSequence(this) { it.parent }.any { it === ancestor }

/**
 * A [RaftTransport] with no peers of its own: [RoutedRaftTransport] wraps it so every
 * Raft send (addressed to a node that is never a direct peer) is relayed, and every
 * inbound frame arrives via the relay rather than this empty [incoming].
 *
 * Safe because nothing in kuilt-raft's engine internals reads `transport.peers`; only the
 * [RoutedRaftTransport] decorator does, and it reads an empty inner-peer set as
 * "relay everything."
 */
private class NoPeerRaftTransport(override val selfId: NodeId) : RaftTransport {
    override val peers: StateFlow<Set<NodeId>> = MutableStateFlow(emptySet())
    override val incoming: Flow<RaftEnvelope> = emptyFlow()
    override suspend fun sendTo(peer: NodeId, message: ByteArray) {
        log.debug { "cluster-client: no-peer inner drop to $peer (all sends go via the relay)" }
    }
}
