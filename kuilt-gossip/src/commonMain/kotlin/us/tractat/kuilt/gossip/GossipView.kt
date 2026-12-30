package us.tractat.kuilt.gossip

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import us.tractat.kuilt.core.CloseReason
import us.tractat.kuilt.core.FlushOutcome
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.PumpFailure
import us.tractat.kuilt.core.PumpVerdict
import us.tractat.kuilt.core.Roster
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.Swatch
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.core.pumpLatestIn
import us.tractat.kuilt.liveness.HeartbeatConfig
import us.tractat.kuilt.liveness.HeartbeatPartitionDetector
import us.tractat.kuilt.liveness.PartitionEvent
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

private val logger = KotlinLogging.logger("us.tractat.kuilt.gossip.GossipView")

/**
 * The live, self-healing partial view of the gossip overlay for one peer.
 *
 * [GossipView] turns a roster [StateFlow] into a continuously-maintained
 * [active]-neighbour set (the ~k peers this node gossips deltas with and GCs
 * against) plus an ordered [spares] standby list. It is the "membership/view
 * manager" of `docs/gossip-mesh-design.md` Phase 2 — the runtime counterpart of
 * the pure [partialView] selection function.
 *
 * **Derivation.** On every roster change the view is reconciled against the
 * [topology] policy's target view — for the default [FullFanout], every link; for
 * [RandomKRegular], a seeded random k-out sample
 * (`k = recommendedActiveViewSize(N)`) — after a per-peer
 * **jitter** drawn from [jitter] so peers don't recompute in lockstep and storm
 * the overlay. The policy owns *selection* (which peers, and any randomness);
 * this manager owns *stability*: recompute is churn-minimising — healthy active
 * neighbours are retained across recomputes and only freed slots are filled
 * (from [spares] first, then fresh policy picks) — so a single join/leave does
 * not reshuffle the whole overlay.
 *
 * **Liveness.** One [HeartbeatPartitionDetector] runs per active neighbour, and per
 * failed one, over a shared [rawIncoming] fan-out (the SeamRoom-style composer the design calls for;
 * see [PerPeerSeam]). When a detector reports [PartitionEvent.PeerUnresponsive] or
 * [PartitionEvent.PeerLost] the edge is treated as down: the neighbour is dropped,
 * the next spare is promoted immediately (reactive healing), and the view is
 * reconciled.
 *
 * **A failed peer is probed, not forgotten (#3685).** It is excluded from selection, and its
 * detector keeps running: one ping every [HeartbeatConfig.interval], for as long as the peer
 * stays in the roster and this view runs. Pinging matters as well as listening. After a sleep
 * both sides may have given up on each other, and then neither would send. Any frame from the
 * peer counts as hearing it, not only a pong, because that is what keeps an active neighbour
 * active. The detector then reports [PartitionEvent.PeerRecovered], within two intervals of the
 * peer answering, and the peer is eligible again. It takes a free place, or becomes a spare: it
 * never pushes out the neighbour that replaced it.
 *
 * **Determinism (required).** All scheduling runs on the [start] scope's
 * dispatcher; all randomness draws from the injected [random] and the
 * [topology]'s own seeded RNG, if it has one; the
 * clock is the injected [clock]. State is confined to a single command-processing
 * coroutine (an actor over [commands]) so there are no locks and event ordering
 * is deterministic. Tests drive virtual time with `StandardTestDispatcher` +
 * bounded `advanceTimeBy`/`runCurrent` and **never** `advanceUntilIdle` (the
 * heartbeat timers re-arm forever).
 *
 * @param selfId this peer's id; never selected into the view.
 * @param seam the base multi-peer seam; per-peer detectors send ping/pong through it.
 * @param roster the base seam's live roster (includes [selfId]): the whole room on a full mesh,
 *   only the direct links on a partial one. The view's source of truth.
 * @param rawIncoming a fan-out of the base seam's inbound frames. The owner (e.g.
 *   `GossipSeam`) is the single collector of `seam.incoming` and re-publishes each
 *   [Swatch] here, so the per-peer detectors can subscribe without contending for
 *   the single-consumer `seam.incoming` channel (ADR-034).
 * @param random a **seeded** RNG, seeded per-peer by the caller so peers choose
 *   independently. Drives the recompute jitter only.
 * @param clock injected time source for the per-peer detectors; never the wall clock.
 * @param config heartbeat timings of the per-peer detectors. [HeartbeatConfig.reconnectWindow] is
 *   not used: a quiet peer is probed until it leaves the roster.
 * @param topology the overlay shape — which peers fill the active view. Owns all
 *   selection randomness; defaults to [FullFanout], every link.
 */
public class GossipView(
    private val selfId: PeerId,
    private val seam: Seam,
    private val roster: StateFlow<Set<PeerId>>,
    private val rawIncoming: SharedFlow<Swatch>,
    private val random: Random,
    private val clock: () -> Instant,
    config: HeartbeatConfig = HeartbeatConfig(),
    private val spareCount: Int = DEFAULT_SPARE_COUNT,
    private val jitter: ClosedRange<Duration> = DEFAULT_JITTER,
    private val topology: TopologyPolicy = FullFanout,
) {
    // A detector stops for good when its reconnect window runs out. This one never does, so it
    // goes on pinging a quiet peer until [reconcileDetectors] stops it (#3685).
    private val detectorConfig = config.copy(reconnectWindow = Duration.INFINITE)

    private val _active = MutableStateFlow<Set<PeerId>>(emptySet())

    /** The active neighbours this peer gossips deltas with and GCs against. */
    public val active: StateFlow<Set<PeerId>> = _active.asStateFlow()

    private val _spares = MutableStateFlow<List<PeerId>>(emptyList())

    /** Ordered standby list; [spares]`.first()` is promoted on the next neighbour loss. */
    public val spares: StateFlow<List<PeerId>> = _spares.asStateFlow()

    // ── Single-consumer state (mutated only inside processCommands) ────────────

    private val commands = Channel<Command>(Channel.UNLIMITED)
    private val detectors = mutableMapOf<PeerId, DetectorHandle>()

    // Peers whose edge is currently down; excluded from selection, and still watched by the
    // detector that reported them. A peer leaves when that detector hears it again, or when it
    // leaves the roster (pruned on each reconcile).
    private var failed: Set<PeerId> = emptySet()

    private sealed interface Command {
        data class RosterChanged(val roster: Set<PeerId>) : Command

        /** [detector] reported [peer]'s edge down; it counts only while [detector] still watches [peer]. */
        data class EdgeDown(
            val peer: PeerId,
            val detector: HeartbeatPartitionDetector,
        ) : Command

        /** [detector] heard [peer] again; it counts only while [detector] still watches [peer]. */
        data class EdgeUp(
            val peer: PeerId,
            val detector: HeartbeatPartitionDetector,
        ) : Command
    }

    private class DetectorHandle(
        val detector: HeartbeatPartitionDetector,
        val eventsJob: Job,
    )

    /**
     * Starts the view manager on [scope]. Launches the command processor (sole
     * mutator of view state) and the roster watcher (jittered recompute trigger).
     * The view stays empty until the first jittered recompute completes.
     * If drawing the jitter fails, such as a throw from [random], the failure is logged, the roster
     * is applied without the delay, and the watcher goes on.
     * When the command processor terminates, it empties the active and spare
     * views after its last reconciliation, so no in-flight update can restore them.
     */
    public fun start(scope: CoroutineScope) {
        scope.launch {
            try {
                for (command in commands) handle(scope, command)
            } finally {
                _spares.value = emptyList()
                _active.value = emptySet()
            }
        }
        roster.pumpLatestIn(
            scope,
            onFailure = { half, cause ->
                when (half) {
                    PumpFailure.ITEM -> {
                        logger.error(cause) { "gossip view: ${selfId.value} could not draw a jitter → applying the roster now" }
                        // The delay only spreads recomputes out. Dropping the change instead would leave a
                        // room that then stays stable without it for good: a StateFlow never repeats a value.
                        commands.trySend(Command.RosterChanged(roster.value))
                    }
                    PumpFailure.UPSTREAM ->
                        logger.error(cause) { "gossip view: ${selfId.value} lost its roster → neighbours no longer follow it" }
                }
                PumpVerdict.CONTINUE
            },
            name = "gossip-view-roster[${selfId.value}]",
        ) { current ->
            delay(jitterMillis())
            commands.send(Command.RosterChanged(current))
        }
    }

    private suspend fun handle(
        scope: CoroutineScope,
        command: Command,
    ) {
        when (command) {
            is Command.RosterChanged -> reconcile(scope, command.roster)
            is Command.EdgeDown -> {
                if (!isCurrent(command.peer, command.detector)) return
                failed = failed + command.peer
                reconcile(scope, roster.value)
            }
            is Command.EdgeUp -> {
                if (!isCurrent(command.peer, command.detector)) return
                failed = failed - command.peer
                reconcile(scope, roster.value)
            }
        }
    }

    /**
     * Whether [detector] still watches [peer]. A report from one that has since been stopped, and
     * perhaps replaced, is stale (#3672): the peer it names may be back under a new detector that
     * never saw it go quiet. Acted on, a stale edge-down would drop that healthy neighbour, and
     * the new detector, which reports only changes, would never say it recovered. A stale report
     * gets here two ways: queued behind the roster change that stopped its detector, or sent late
     * by a collector that lost its thread, since a send to the unlimited [commands] does not
     * suspend and so ignores the cancel.
     */
    private fun isCurrent(
        peer: PeerId,
        detector: HeartbeatPartitionDetector,
    ): Boolean {
        val current = detectors[peer]?.detector === detector
        if (!current) logger.debug { "gossip view: ignoring a report about $peer from a replaced detector" }
        return current
    }

    /**
     * Recomputes the view against [currentRoster]: asks [topology] for a fresh
     * target view over the live (non-failed) roster, retains healthy active
     * neighbours, and fills freed slots from spares-then-target, then reconciles
     * the running detector set to match [active] and [failed]. Selection — which peers, and
     * any randomness — is the policy's; this manager owns only stability:
     * retention, spare promotion, and failed-peer exclusion.
     */
    private suspend fun reconcile(
        scope: CoroutineScope,
        currentRoster: Set<PeerId>,
    ) {
        failed = failed intersect currentRoster
        val liveRoster = currentRoster - failed
        val candidates = liveRoster - selfId

        // The policy's ideal view for the live roster; its size is the target k.
        val target = topology.activeView(selfId, liveRoster)

        val keep = _active.value.filter { it in candidates }
        val keepSet = keep.toSet()
        val needed = (target.size - keep.size).coerceAtLeast(0)

        // Promote existing spares before fresh target picks, so a freed slot is
        // healed by the next spare deterministically.
        val spareFirst = _spares.value.filter { it in candidates && it !in keepSet }
        val spareFirstSet = spareFirst.toSet()
        val fillOrder = spareFirst + target.filter { it !in keepSet && it !in spareFirstSet }

        val promoted = fillOrder.take(needed)
        val newActive = (keep + promoted).toSet()

        // Refill the standby list: unconsumed fill candidates first, topped up by a
        // fresh policy draw over the not-selected remainder (empty for FullFanout,
        // whose view already covers everyone).
        val leftover = fillOrder.drop(needed)
        val leftoverSet = leftover.toSet()
        val standby = topology.activeView(selfId, liveRoster - newActive).filter { it !in leftoverSet }
        val newSpares = (leftover + standby).take(spareCount)

        reconcileDetectors(scope, watched = newActive + failed)
        _spares.value = newSpares
        _active.value = newActive
    }

    private suspend fun reconcileDetectors(
        scope: CoroutineScope,
        watched: Set<PeerId>,
    ) {
        val toStop = detectors.keys - watched
        val toStart = watched - detectors.keys
        for (peer in toStop) stopDetector(peer)
        for (peer in toStart) startDetector(scope, peer)
    }

    private fun startDetector(
        scope: CoroutineScope,
        peer: PeerId,
    ) {
        val link = PerPeerSeam(seam, peer, rawIncoming)
        val detector = HeartbeatPartitionDetector(link, peer, detectorConfig, clock)
        val eventsJob =
            scope.launch {
                detector.events.collect { event -> onDetectorEvent(event, detector) }
            }
        // Registered before it starts, so the first event it reports already names the current
        // detector. Not load-bearing today: the identity is checked only by this same command
        // processor, which cannot reach an EdgeDown before this call returns, and the detector's
        // events channel buffers whatever it reports in the meantime.
        detectors[peer] = DetectorHandle(detector, eventsJob)
        detector.start(scope)
    }

    private suspend fun onDetectorEvent(
        event: PartitionEvent,
        detector: HeartbeatPartitionDetector,
    ) {
        when (event) {
            is PartitionEvent.PeerUnresponsive,
            is PartitionEvent.PeerLost,
            -> commands.send(Command.EdgeDown(event.peerId, detector))
            // Broadcasts missed while it was quiet are anti-entropy's to repair, not this view's.
            is PartitionEvent.PeerRecovered -> commands.send(Command.EdgeUp(event.peerId, detector))
        }
    }

    /**
     * **Test-visibility.** The detector currently watching [peer], or null. It reads state the
     * command processor owns, so a test calls it only while that processor is idle — on virtual
     * time, after `runCurrent`. No production caller reads this.
     */
    internal fun detectorForTest(peer: PeerId): HeartbeatPartitionDetector? = detectors[peer]?.detector

    /**
     * **Test-visibility.** Hand [event] over as the collector of [detector] would (#3672). A test
     * passes a detector that has since been stopped and replaced, standing in for a collector that
     * took the event, then lost its thread before handing it over while its peer left the active view
     * and came back under a new detector.
     */
    internal suspend fun handleDetectorEventForTest(
        event: PartitionEvent,
        detector: HeartbeatPartitionDetector,
    ) {
        onDetectorEvent(event, detector)
    }

    private suspend fun stopDetector(peer: PeerId) {
        val handle = detectors.remove(peer) ?: return
        handle.eventsJob.cancel()
        handle.detector.stop()
    }

    private fun jitterMillis(): Long {
        val lo = jitter.start.inWholeMilliseconds
        val hi = jitter.endInclusive.inWholeMilliseconds
        return if (hi <= lo) lo else lo + random.nextLong(hi - lo + 1)
    }

    public companion object {
        /** Default standby-list length kept beyond the active view. */
        public const val DEFAULT_SPARE_COUNT: Int = 2

        /** Default per-peer recompute jitter window. */
        public val DEFAULT_JITTER: ClosedRange<Duration> = 50.milliseconds..200.milliseconds
    }
}

/**
 * A thin [Seam] view presenting only frames from [targetPeerId], drawn from the
 * shared [rawIncoming] fan-out. Lets one [HeartbeatPartitionDetector] per
 * neighbour subscribe to its peer's ping/pong traffic without contending for the
 * single-consumer [Seam.incoming] channel. [broadcast]/[sendTo] delegate
 * unchanged; [close] is a no-op (the view does not own the link lifecycle).
 *
 * Gossip-local twin of `SeamRoom`'s private `PerPeerSeam` (`:kuilt-session`),
 * duplicated because `:kuilt-gossip` deliberately does not depend on
 * `:kuilt-session`.
 */
internal class PerPeerSeam(
    private val delegate: Seam,
    private val targetPeerId: PeerId,
    private val rawIncoming: SharedFlow<Swatch>,
) : Seam {
    override val selfId: PeerId get() = delegate.selfId
    override val peers: StateFlow<Roster> get() = delegate.peers
    override val state: StateFlow<SeamState> get() = delegate.state
    override val capability: StateFlow<TransportCapability> get() = delegate.capability

    /**
     * The delegate's budget, verbatim (#2058). This view re-filters an existing fan-out and both its
     * send paths hand the payload down unchanged, so it adds no bytes and has nothing to subtract —
     * but leaving [Seam]'s `null` in place would discard a bound the seam underneath does know.
     */
    override val maxPayloadBytes: Int? get() = delegate.maxPayloadBytes

    override val incoming: Flow<Swatch>
        get() = rawIncoming.filter { it.sender == targetPeerId }

    override suspend fun broadcast(payload: ByteArray): Unit = delegate.broadcast(payload)

    override suspend fun sendTo(
        peer: PeerId,
        payload: ByteArray,
    ): Unit = delegate.sendTo(peer, payload)

    override fun arrivedFrom(peer: PeerId): Long? = delegate.arrivedFrom(peer)

    override suspend fun flush(timeout: Duration): FlushOutcome = delegate.flush(timeout)

    override suspend fun close(reason: CloseReason) = Unit
}
