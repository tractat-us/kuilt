package us.tractat.kuilt.gossip

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import us.tractat.kuilt.core.CoreInternalApi
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.fabric.AddedLink
import us.tractat.kuilt.core.fabric.ConnectionSource
import us.tractat.kuilt.core.fabric.LinkAdmission
import us.tractat.kuilt.core.fabric.Mesh
import us.tractat.kuilt.core.fabric.MeshLimits
import us.tractat.kuilt.core.fabric.acceptPump
import us.tractat.kuilt.core.fabric.forLog
import us.tractat.kuilt.core.fabric.hubMesh
import kotlin.coroutines.CoroutineContext
import kotlin.random.Random
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

private val logger = KotlinLogging.logger("us.tractat.kuilt.gossip.HostedOverlay")

/**
 * Wrap [base] in a gossip-relay layer under an explicit [topology] policy, with **zero recompute
 * jitter**, started on the receiver scope. The generalization of [starOverlay] (which is just
 * `policyOverlay(base, FullFanout, …)`): the same started-[GossipSeam] relay interior, but the
 * dissemination *shape* is whatever [TopologyPolicy] the caller passes — [FullFanout] (the hub
 * star), [RandomKRegular] (the k-regular partial mesh), or [TwoTier] (a federated server core +
 * client periphery). Broadcasts flood along the policy's active view; [Seam.sendTo]
 * [us.tractat.kuilt.core.Seam.sendTo] goes to its one recipient with no relay header — the tested unicast
 * invariant that keeps per-recipient traffic off the flood path is independent of the shape.
 *
 * Zero jitter is deliberate, not tuning, and it carries across every shape passed here — the two
 * shipped structural/full policies ([FullFanout], [TwoTier]) are **deterministic** functions of
 * the roster (and, for [TwoTier], the core + attachment), so the anti-lockstep jitter buys them
 * nothing and only opens a window where a freshly admitted peer is missing from the flood targets
 * — a broadcast in that window would skip the peer and leave a per-origin seq gap it then
 * reorder-holds behind (#1309). The view recomputes synchronously with each roster change instead.
 * (A caller wanting jittered recompute for an isotropic random mesh constructs [GossipSeam]
 * directly; this overlay is the deterministic-shape composition path.)
 *
 * @param base the local endpoint this node relays over — a hub's fanout seam, a spoke's link to
 *   the hub, or a server/client's link into a two-tier graph.
 * @param topology the dissemination shape — who this node eager-floods broadcasts to. **Required**:
 *   the overlay's whole job is to name a shape, so there is no default (unlike [GossipSeam], whose
 *   default is [FullFanout]).
 * @param random RNG for overlay bookkeeping (and for a policy that owns selection randomness, e.g.
 *   [RandomKRegular]); tests inject a seeded instance.
 * @param clock Clock for the overlay's per-neighbour liveness detectors. **Required** — no
 *   wall-clock default, so a virtual-time caller can never silently fall through to the system
 *   clock. Production callers pass `{ kotlin.time.Clock.System.now() }`.
 */
public fun CoroutineScope.policyOverlay(
    base: Seam,
    topology: TopologyPolicy,
    random: Random = Random.Default,
    clock: () -> Instant,
): Seam = GossipSeam(
    base = base,
    random = random,
    clock = clock,
    topology = topology,
    jitter = Duration.ZERO..Duration.ZERO,
).also { it.start(this) }

/**
 * Wrap [base] in the star-relay policy layer: a [GossipSeam] with [FullFanout] and **zero
 * recompute jitter**, started on the receiver scope. A thin alias for
 * [policyOverlay]`(base, FullFanout, …)` — the star is the full-fanout special case; the general
 * form ([policyOverlay]) drives any [TopologyPolicy] with the same started-seam interior and the
 * same zero-jitter determinism.
 *
 * This is the relay interior every hub-star composition shares — [hostedOverlay] applies it to
 * an accept-pumped mesh, and a per-room game composition applies it to each
 * [us.tractat.kuilt.core.RoomHubSeam] (and, spoke-side, to each session-mux channel). Wrapped
 * this way, a spoke's broadcast is re-flooded by the hub to every other spoke while
 * [Seam.sendTo][us.tractat.kuilt.core.Seam.sendTo] goes to its one recipient with no relay header — the
 * tested unicast invariant that keeps per-recipient traffic off the flood path.
 *
 * Zero jitter is deliberate, not tuning: the [FullFanout] view is deterministic (everyone), so
 * the anti-lockstep jitter buys nothing and only opens a window where a freshly admitted spoke
 * is missing from the flood targets — a broadcast in that window would skip the spoke and leave
 * a per-origin seq gap it then reorder-holds behind (#1309). The view recomputes synchronously
 * with each roster change instead.
 *
 * @param base the star's local endpoint — the hub's fanout seam, or a spoke's link to the hub.
 * @param random RNG for overlay bookkeeping; tests inject a seeded instance.
 * @param clock Clock for the overlay's per-neighbour liveness detectors. **Required** — no
 *   wall-clock default, so a virtual-time caller can never silently fall through to the system
 *   clock. Production callers pass `{ kotlin.time.Clock.System.now() }`.
 */
public fun CoroutineScope.starOverlay(
    base: Seam,
    random: Random = Random.Default,
    clock: () -> Instant,
): Seam = policyOverlay(base, FullFanout, random, clock)

/**
 * Compose a started hub [Seam] from a [ConnectionSource]: an initially-empty [hubMesh] wrapped in
 * a [GossipSeam] with [FullFanout] (the hub floods every broadcast to all spokes),
 * plus an accept-pump that [addLink][us.tractat.kuilt.core.fabric.Mesh.addLink]s each accepted
 * [us.tractat.kuilt.core.fabric.Connection] so clients join the running hub as they connect. The
 * pump coroutine lives on the receiver scope and is torn down with it.
 *
 * A failed admit (torn or garbled spoke — client drops before or during the greeting
 * preamble, or a link the [admission] policy rejects) is best-effort: the bad connection is dropped
 * and the pump continues accepting the next one. This mirrors [us.tractat.kuilt.core.fabric.Mesh]'s
 * own per-link tolerance in its read loop. Cancellation still propagates so the pump exits cleanly
 * when the receiver scope is torn down.
 *
 * The returned hub seam is a [us.tractat.kuilt.core.PrincipalRoster]: principals attached to
 * accepted connections (a `KtorConnectionSource` `principalExtractor`, or
 * [us.tractat.kuilt.core.withPrincipal] in tests) are observable per admitted peer.
 *
 * This is the production form of the in-memory star the test harness composes by hand; the harness
 * is re-expressed on top of it so there is one composition path.
 *
 * @param admission Per-link admission policy, enforced at the hub mesh between each spoke's
 *   greeting and its publication. Defaults to [LinkAdmission.AcceptAll] (today's open
 *   behaviour); once supplied, the policy is authoritative for **every** spoke, including
 *   unattested ones. A rejected spoke surfaces as one debug-logged drop and the hub keeps serving.
 * @param limits as on [hostedMesh].
 */
public suspend fun CoroutineScope.hostedOverlay(
    selfId: PeerId,
    source: ConnectionSource,
    dispatcher: CoroutineContext,
    random: Random = Random.Default,
    clock: () -> Instant = { Clock.System.now() },
    admission: LinkAdmission = LinkAdmission.AcceptAll,
    handshakeTimeout: Duration = 10.seconds,
    limits: MeshLimits = MeshLimits(),
): Seam = starOverlay(hostedMesh(selfId, source, dispatcher, admission, handshakeTimeout, limits), random, clock)

/**
 * Compose the **raw** accept-pumped hub mesh from a [ConnectionSource]: an initially-empty
 * [hubMesh] plus the accept-pump that [addLink][us.tractat.kuilt.core.fabric.Mesh.addLink]s each
 * accepted [us.tractat.kuilt.core.fabric.Connection] as clients connect. This is [hostedOverlay]
 * **without** the star-relay flood — the seam whose `sendTo` reaches each spoke directly and whose
 * `broadcast` is *not* re-flooded.
 *
 * This is the seam a commit-safe game bootstrap wants as its **base**: pass it to
 * `gameHost(seam = hostedMesh(...), overlay = { starOverlay(it, …) })` so consensus (Raft +
 * heartbeat) is muxed **below** the flood while only the broadcast plane rides the star relay
 * (#1370). Do **not** re-introduce `gameHost(seam = hostedOverlay(...))` — that puts the whole mux,
 * Raft included, *above* the flood, so the overlay's origin-restamping can launder a forged
 * consensus frame.
 *
 * The returned mesh is a [us.tractat.kuilt.core.PrincipalRoster]: principals attached to accepted
 * connections are observable per admitted peer (see [hostedOverlay]). The pump coroutine lives on
 * the receiver scope and is torn down with it; a failed admit is best-effort (the bad connection is
 * dropped and the pump keeps accepting).
 *
 * It logs what the mesh tells of its spokes ([us.tractat.kuilt.core.fabric.MeshEvent]), each at debug.
 *
 * @param admission Per-link admission policy, enforced at the hub mesh between each spoke's
 *   greeting and its publication. Defaults to [LinkAdmission.AcceptAll].
 * @param handshakeTimeout Ceiling on a single spoke's greeting+publication; a spoke that
 *   connects but never completes its preamble is abandoned and closed after this, so it can never wedge
 *   the accept pump. Each accepted spoke is admitted concurrently, so a slow handshake never starves
 *   later spokes either. Defaults to 10s.
 * @param limits how long the hub waits for a spoke, and how much it holds. **It may hold [MeshLimits.maxQueuedBytes] for each spoke,** so a
 *   server with many of them may want less than the default 4 MiB.
 */
public suspend fun CoroutineScope.hostedMesh(
    selfId: PeerId,
    source: ConnectionSource,
    dispatcher: CoroutineContext,
    admission: LinkAdmission = LinkAdmission.AcceptAll,
    handshakeTimeout: Duration = 10.seconds,
    limits: MeshLimits = MeshLimits(),
): Seam {
    val hubMesh = hubMesh(
        selfId, connections = emptyList(), dispatcher = dispatcher, admission = admission, limits = limits,
        onEvent = { event -> logger.debug { "hostedMesh: $event" } },
    )
    acceptPump(
        source = source,
        handshakeTimeout = handshakeTimeout,
        onFailure = {
            // An accept-source failure, a torn/garbled spoke (client dropped during the Hello
            // preamble), an admission-rejected link (LinkRejectedException), or a handshake timeout
            // surfaces here. Log the failure and keep accepting — the hub and admitted links stay intact.
            logger.debug { "hostedMesh: accept-source failure or rejected/torn/slow spoke — ${it.message}" }
        },
        handle = { conn ->
            val added = hubMesh.addLink(conn)
            if (added !is AddedLink.Live) logger.debug { "hostedMesh: a spoke's link is not in use: $added" }
        },
    )
    launch { logWhoIsKeptOut(hubMesh) }
    return hubMesh
}

/**
 * One line when [hub] begins to keep a spoke out, and one when that ends. Its user is cut off for up to two minutes, and nothing else says so:
 * the spoke may dial many times in that time, or never.
 */
@OptIn(CoreInternalApi::class) // The far end chose its id, so a log line takes no more than [forLog] of it.
private suspend fun logWhoIsKeptOut(hub: Mesh) {
    var before = emptySet<PeerId>()
    hub.refused.collect { now ->
        // The set is emptied when the hub ends. Nobody is let in then.
        if (hub.state.value is SeamState.Torn) return@collect
        (now - before).forEach { logger.info { "hostedMesh: ${it.forLog()} stopped reading more than once, and is kept out for now" } }
        (before - now).forEach { logger.info { "hostedMesh: ${it.forLog()} may come back now" } }
        before = now
    }
}
