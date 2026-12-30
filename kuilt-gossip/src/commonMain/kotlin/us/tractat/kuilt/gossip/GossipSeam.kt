package us.tractat.kuilt.gossip

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.launch
import us.tractat.kuilt.core.CloseReason
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.FlushOutcome
import us.tractat.kuilt.core.FrameOverflow
import us.tractat.kuilt.core.Overflow
import us.tractat.kuilt.core.PayloadTooLarge
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Principal
import us.tractat.kuilt.core.PrincipalRoster
import us.tractat.kuilt.core.Reach
import us.tractat.kuilt.core.Roster
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.Spool
import us.tractat.kuilt.core.Swatch
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.core.fabric.FeatureSupport
import us.tractat.kuilt.core.fabric.LinkFeatures
import us.tractat.kuilt.core.fabric.Paced
import us.tractat.kuilt.core.flushWithin
import us.tractat.kuilt.core.mapCapability
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.liveness.HeartbeatConfig
import us.tractat.kuilt.liveness.HeartbeatPartitionDetector
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import us.tractat.kuilt.core.SeamTorn

private val logger = KotlinLogging.logger("us.tractat.kuilt.gossip.GossipSeam")

private fun LinkFeatures.withoutPaced(): LinkFeatures = LinkFeatures.of { feature -> if (feature == Paced) NOT_PACED else this[feature] }

private val NOT_PACED =
    FeatureSupport.None("a broadcast does not wait for a slow neighbour and drops the oldest frames queued for it; only a sendTo waits")

/**
 * A relaying [Seam] over a [base] seam, exposing **two views
 * of the endpoints** (`docs/gossip-mesh-design.md`):
 *
 * - **active-neighbour view** ([activePeers]) — the peers this node pushes
 *   deltas to and GCs against: every link by default, about k of them under
 *   [RandomKRegular]. Shaped by the injected [TopologyPolicy] and
 *   maintained by an internal [GossipView].
 * - **membership view** ([peers]) — everyone the base seam links to, the pool
 *   anti-entropy samples. Delegated straight from [base]: on a full-mesh base that is
 *   the whole room, on a partial mesh only this device's direct links.
 *
 * **Every link by default, a sample by choice.** The default [FullFanout] relays to
 * every link, so on a mesh where not everyone links to everyone each device still gets
 * a relayed frame from every neighbour it has. That is safe on any mesh, and costs
 * the most on a full one: a broadcast to N fully linked devices puts (N − 1)² frames on
 * the wire. For a large room whose members are **all linked to each other**, pass
 * [RandomKRegular]: [broadcast] then floods to about k active neighbours and costs at
 * most N·k frames. Never pass it on a partial mesh: a device whose only links all leave
 * it out of their sample gets no relayed frame at all.
 *
 * **Relayed dissemination (Phase 3).** [broadcast] wraps the payload in a
 * [GossipFrame] (origin id + per-origin sequence + a hop-budget TTL) and
 * eager-floods it to the active neighbours. On receive, [incoming] decodes the
 * frame, delivers the payload to the application **once and in per-origin send
 * order** — keyed by the `(origin, seq)` pair in a bounded [GossipDedup], which
 * holds reordered frames for contiguous release — and, while the TTL permits,
 * decrements the budget and re-floods to *this* node's active neighbours minus
 * the peer the frame arrived from. So a broadcast reaches the whole overlay
 * device-to-device along active-view edges, dedup terminates the flood (a node
 * relays each message at most once), and the TTL is only a hard cap against
 * pathological loops. Anything a flood drops is backstopped by anti-entropy
 * (Phase 1), so the overlay need only be *usually* connected. [sendTo] goes
 * straight to [base] (point-to-point, never relayed), which on a full-mesh
 * transport can reach any connected peer directly.
 *
 * **Single-collection [incoming] (ADR-034).** [GossipSeam] is the *single*
 * collector of `base.incoming`. Its [start] loop fans every inbound [Swatch] to
 * an internal `rawIncoming` bus that the per-neighbour detectors subscribe to,
 * and keeps its own ping and pong frames out of [incoming]. A heartbeat that the layer
 * above sends with [sendTo], as a room does, arrives there like any other frame. Collect
 * [incoming] exactly once; wrap with `shareIn` for fan-out.
 *
 * **Reverse-edge liveness.** A sampled active view is directed (an independent per-peer
 * k-out sample), so a peer may watch this node without being watched back. An
 * inbound ping from such a peer is answered with a pong directly (see
 * [answerUnwatchedPing]) — otherwise the watcher's detector would starve and tear
 * every asymmetric edge down, collapsing the overlay to mutual-only edges.
 *
 * **A neighbour that goes quiet.** A neighbour silent for [HeartbeatConfig.timeout] is not
 * broadcast to, though its link is up. It is still pinged once an interval while it stays linked,
 * and is broadcast to again within two intervals of answering. What it missed in between is not
 * resent here: anti-entropy repairs that. [HeartbeatConfig.reconnectWindow] has no effect.
 *
 * **Lifecycle.** Call [start] once with a scope you own; it launches the inbound
 * loop and the [GossipView] under a seam-owned child coroutine. Closing this seam or
 * completing the base's inbound flow cancels that coroutine, including view workers
 * and neighbour detectors, without cancelling the caller's scope. Scheduling
 * inherits that scope; randomness uses [random], time uses [clock].
 *
 * @param base the underlying seam; its roster is [peers], the whole room on a full mesh.
 * @param random seeded RNG, seeded per-peer by the caller. It drives view-recompute jitter;
 *   neighbour selection draws only from the [topology]'s own randomness.
 * @param clock injected time source for the per-neighbour detectors; never the wall clock.
 * @param topology the overlay shape — which peers this node eager-floods to (see
 *   [TopologyPolicy]). Defaults to [FullFanout], every link; pass
 *   `RandomKRegular(random)` for a large room whose members are all linked to each
 *   other. Only broadcast dissemination is shaped; [sendTo] always goes to that one
 *   peer alone, with no relay header.
 * @param jitter per-peer view-recompute jitter window (see [GossipView]); a zero range
 *   makes recompute synchronous, which deterministic tests rely on.
 * @param initialTtl hop budget stamped on a locally-originated broadcast. Dedup is
 *   what terminates the flood; this is only a generous hard cap, comfortably above
 *   the overlay diameter at the tens–low-hundreds target scale.
 * @param reorderGrace how long a relayed frame held for an earlier same-origin gap
 *   waits before the gap is abandoned and the held run released in order (see
 *   [GossipDedup]). Multi-path relay reordering resolves within a few hops'
 *   latency, so a gap older than this is a genuine flood drop (anti-entropy
 *   backstops it) or a pre-join seq (a late joiner first sights an origin
 *   mid-stream) — either way the held frames must not wait forever. Measured on
 *   the seam's own sweep ticker (dispatcher time — virtual under a test
 *   dispatcher), never on [clock], which is the liveness time source and may be
 *   frozen (#1309).
 * @param relay how a new broadcast is told from a repeat. Everything above about [GossipFrame]
 *   headers, order and [reorderGrace] describes the default, [RelayPolicy.InOrder]. Under
 *   [RelayPolicy.NewestPerAuthor] the app checks each payload instead, and [sendTo] throws.
 */
public class GossipSeam(
    private val base: Seam,
    random: Random,
    private val clock: () -> Instant,
    config: HeartbeatConfig = HeartbeatConfig(),
    spareCount: Int = GossipView.DEFAULT_SPARE_COUNT,
    jitter: ClosedRange<Duration> = GossipView.DEFAULT_JITTER,
    private val initialTtl: Int = DEFAULT_TTL,
    topology: TopologyPolicy = FullFanout,
    policy: DeliveryPolicy = DeliveryPolicy.Reliable,
    private val reorderGrace: Duration = DEFAULT_REORDER_GRACE,
    relay: RelayPolicy = RelayPolicy.InOrder,
) : Seam, PrincipalRoster {
    init {
        require(reorderGrace > Duration.ZERO) { "reorderGrace must be positive (was $reorderGrace)" }
    }

    // Broadcast bus for raw inbound frames; per-neighbour detectors subscribe here
    // so they never contend for the single-consumer base.incoming channel.
    private val rawIncoming = MutableSharedFlow<Swatch>(extraBufferCapacity = RAW_BUFFER)

    // Application frames delivered to the single [incoming] collector. A bounded [Spool]
    // (not a SharedFlow): it never drops a frame for a collector that subscribes after a
    // send, and — closed when the inbound loop ends (base seam Torn) — its [Spool.incoming]
    // **completes**, honouring the Seam termination contract that consumers like Quilter
    // rely on to self-clean. Delivery is bounded/backpressured (no UNLIMITED inbound queue);
    // `deliver` runs on the single base.incoming collector, so it holds no lock.
    private val spool =
        Spool<Swatch>(
            when (relay) {
                RelayPolicy.InOrder -> policy
                // One worker checks, relays and delivers, so waiting for a slow app here would stop
                // this device relaying for everyone else.
                is RelayPolicy.NewestPerAuthor -> policy.copy(overflow = Overflow.DROP_OLDEST)
            },
        )

    // Null under RelayPolicy.InOrder, where [dedup] decides what is new.
    private val newest: NewestPerAuthorRelay? =
        when (relay) {
            RelayPolicy.InOrder -> null
            is RelayPolicy.NewestPerAuthor -> NewestPerAuthorRelay(relay, tick = reorderGrace / 2)
        }

    // Relay frames on their way out. A direct send goes round it, but waits its turn: see [sendTo].
    private val outgoing = OutgoingLinks(send = base::sendTo)

    // Publish the child job atomically with respect to close: a concurrent start
    // must either be refused or launch into the job that close cancels.
    private val lifecycleLock = reentrantLock()
    private var workerJob: Job? = null
    private var stopped = false

    // Per-origin broadcast sequence counter. Guarded by a lock (not dispatcher
    // confinement) so concurrent broadcast() callers get distinct sequence numbers
    // even under a multi-threaded dispatcher.
    private val seqLock = reentrantLock()
    private var seqCounter = 0L

    // Dedup + per-origin reorder buffer for relay frames — terminates the flood (a node
    // relays each message at most once) and releases same-origin frames to the app in
    // send order (#1272). Bounded to O(origins) steady-state via a per-origin contiguous
    // high-water mark plus a small reorder window (#675). Mutated only inside the single
    // inbound event loop (ADR-034 single-collection), so it needs no lock.
    private val dedup = GossipDedup()

    // The pongs [answerUnwatchedPing] has sent and the fabric has not yet taken, by who they are for.
    // Touched only by the inbound event loop, so it needs no lock.
    private val pongsOnTheirWay = mutableMapOf<PeerId, Job>()

    // The dedup/reorder time source: a monotonic ms counter advanced by the sweep ticker
    // on the single inbound event loop — i.e. **dispatcher time** (virtual under a test
    // dispatcher), quantized to reorderGrace/2. NEVER the injected [clock]: that is the
    // liveness time source and may legitimately be frozen (harnesses freeze it to keep the
    // heartbeat detectors quiescent), and a held frame's release must not depend on it —
    // an un-replicated one-shot broadcast has no anti-entropy backstop, so an unbounded
    // hold is a silent drop (#1309). Quantization means a blocked gap releases within
    // [reorderGrace/2, reorderGrace] of the frame being held — the grace is a straggler
    // heuristic, not a precise deadline.
    private var dedupNowMs = 0L

    private val view =
        GossipView(
            selfId = base.selfId,
            seam = base,
            roster = base.peers,
            rawIncoming = rawIncoming.asSharedFlow(),
            random = random,
            clock = clock,
            config = config,
            spareCount = spareCount,
            jitter = jitter,
            topology = topology,
        )

    /**
     * The active-neighbour view — deltas/GC target set. By default every link, so [peers] less
     * [selfId]; under [RandomKRegular] a strict subset once the base links to more than k peers.
     */
    public val activePeers: StateFlow<Set<PeerId>> get() = view.active

    /** Ordered standby neighbours promoted on active-neighbour loss. */
    public val spares: StateFlow<List<PeerId>> get() = view.spares

    override val selfId: PeerId get() = base.selfId

    /**
     * The base seam's roster (includes [selfId]); the anti-entropy sampling pool. On a full-mesh
     * base that is the whole room. On a partial mesh, where not every device links to every other,
     * it is this device's direct links only: a device two hops away is reached by [broadcast]'s
     * relay but is not listed here, and a [sendTo] to it fails with
     * [us.tractat.kuilt.core.PeerNotConnected].
     */
    override val peers: StateFlow<Roster> get() = base.peers

    /**
     * Host-verified principals of the base seam's linked peers, delegated to [base] when it is a
     * [PrincipalRoster] (a hub mesh with attested links); a constant empty map otherwise.
     */
    override val attestedPrincipals: StateFlow<Map<PeerId, Principal>>
        get() = (base as? PrincipalRoster)?.attestedPrincipals ?: EMPTY_ROSTER

    override val state: StateFlow<SeamState> get() = base.state

    /**
     * The base's, with two exceptions:
     *
     * - [Reach.FLOODED]: peers pass a [broadcast] on, and never a [sendTo].
     * - No [Paced], also where the base's links have it. A [broadcast] does not wait for a slow neighbour and drops the oldest frames queued
     *   for it. Only a [sendTo] waits.
     */
    override val capability: StateFlow<TransportCapability> =
        base.capability.mapCapability { it.copy(reach = Reach.FLOODED, features = it.features.withoutPaced()) }

    /**
     * The base's budget less the relay header this overlay adds (#2058).
     *
     * Held back **unconditionally**, even though only one of the two send paths pays it: [broadcast]
     * wraps the payload in a [GossipFrame] so receivers can dedup and re-flood it, while [sendTo]
     * adds the four bytes of a [MarkedFrame] at most, which is less. [Seam.maxPayloadBytes] settles which of the two the
     * published number follows — "subtract unconditionally, even when the overhead is only paid on
     * some routes", because a budget that moved with the route is a TOCTOU trap for a caller that
     * reads it and then sends.
     *
     * (#2058's own table filed this decorator under "adds no bytes". It does; the wrap above is it.)
     *
     * `null` stays `null` — a base that names no ceiling has told this overlay nothing — and the
     * result is floored at zero, so a base tighter than the relay header publishes `0` rather than a
     * negative budget. Read through per call: the base's number moves.
     *
     * Under [RelayPolicy.NewestPerAuthor] each hop writes a header naming itself, so a relay whose
     * peer id is longer than this device's needs that many bytes more than is held back here.
     */
    override val maxPayloadBytes: Int?
        get() = base.maxPayloadBytes?.let { (it - GossipFrame.headerBytesFor(selfId)).coerceAtLeast(0) }


    /** What the peers' apps sent. The overlay's own heartbeats are left out; those of a room or a node over it come through. */
    override val incoming: Flow<Swatch> = spool.incoming

    private sealed interface InboundEvent {
        /** A frame from the single `base.incoming` collection. */
        class Frame(val swatch: Swatch) : InboundEvent

        /** Periodic tick releasing reorder-held frames whose gap outlived [reorderGrace]. */
        data object Sweep : InboundEvent

        /** Sentinel: `base.incoming` completed (the base seam tore). */
        data object BaseCompleted : InboundEvent
    }

    /**
     * Starts the inbound event loop and the [GossipView]. Call exactly once;
     * starting after [close] does nothing.
     *
     * The loop is the sole collector of `base.incoming` (ADR-034), merged with a
     * periodic reorder-grace sweep tick so **all** dedup/reorder mutation and all
     * [spool] delivery happen on one coroutine — no second mutator, no lock, and
     * released frames can never interleave out of order. When the base seam tears
     * its `incoming` completes, the loop ends and cancels all seam workers,
     * including the sweep ticker and view detectors. [spool] is closed so this
     * seam's own [incoming] completes too — propagating Torn to our consumers.
     *
     * Under `Overflow.FAIL`, a frame [spool] has no room for closes this seam and its base, with the
     * [FrameOverflow] as the reason.
     */
    public fun start(scope: CoroutineScope) {
        val job = lifecycleLock.withLock {
            if (stopped) return
            check(workerJob == null) { "GossipSeam.start must be called exactly once" }
            // A coroutine owner reports failures refused by a supervisor parent;
            // a plain Job can absorb them. LAZY publishes the handle before execution.
            scope.launch(start = CoroutineStart.LAZY) { runWorkers() }.also { workerJob = it }
        }
        // Cancellation can precede the inbound launch's first dispatch, in which
        // case its finally never runs. Completion still closes the app surface.
        job.invokeOnCompletion { spool.close() }
        job.start()
    }

    private suspend fun CoroutineScope.runWorkers() {
        outgoing.open(this)
        view.start(this)
        launch { base.peers.collect { outgoing.keepOnly(it) } }
        newest?.let { relay ->
            launch { relay.keepTime() }
            launch {
                relay.run { accepted ->
                    flood(ownFrame(accepted.payload), except = accepted.link, accepted.entry)
                    spool.deliver(Swatch(accepted.payload, accepted.link, accepted.arrived.sequence))
                }
            }
        }
        val frames =
            flow {
                base.incoming.collect { swatch -> emit(InboundEvent.Frame(swatch)) }
                emit(InboundEvent.BaseCompleted)
            }
        val sweeps =
            flow {
                while (true) {
                    delay(reorderGrace / 2)
                    emit(InboundEvent.Sweep)
                }
            }
        try {
            merge(frames, sweeps)
                .takeWhile { it !is InboundEvent.BaseCompleted }
                .collect { event ->
                    when (event) {
                        is InboundEvent.Frame -> dispatchInbound(event.swatch, workers = this)
                        is InboundEvent.Sweep -> {
                            dedupNowMs += (reorderGrace / 2).inWholeMilliseconds
                            deliver(dedup.releaseExpired(dedupNowMs, reorderGrace.inWholeMilliseconds))
                        }
                        is InboundEvent.BaseCompleted -> Unit
                    }
                }
        } catch (refused: FrameOverflow) {
            // Only `Overflow.FAIL` refuses a frame. This loop is the one thing that delivers, so ending it
            // alone would leave a seam that hears nothing and still reads `Woven` (#2817).
            logger.error(refused) { "gossip: ${selfId.value} cannot deliver a frame → closing" }
            close(CloseReason.Error(refused))
        } finally {
            stopWorkers()
        }
    }

    /**
     * Routes one inbound frame: fan it to the per-neighbour detectors, answer + drop
     * this overlay's heartbeats, pass direct frames up as their sender was given them
     * ([MarkedFrame]), and dedup/reorder + relay gossip frames. Under [RelayPolicy.NewestPerAuthor] every frame but a heartbeat goes
     * to [newest] instead, which only queues it. Runs only on the single inbound event loop, so [dedup] is
     * accessed without a lock.
     */
    private suspend fun dispatchInbound(
        swatch: Swatch,
        workers: CoroutineScope,
    ) {
        rawIncoming.emit(swatch)
        if (swatch.isHeartbeat()) {
            answerUnwatchedPing(swatch, workers)
            return
        }
        if (newest != null) {
            newest.offer(swatch, linked = peers.value)
            return
        }

        MarkedFrame.unmarked(swatch)?.let { direct ->
            spool.deliver(direct)
            return
        }
        val frame = GossipFrame.tryDecode(swatch)
        if (frame == null) {
            // A raw point-to-point sendTo frame (or any non-gossip frame): deliver as-is.
            spool.deliver(swatch)
            return
        }
        // Our own broadcast looped back along the overlay — we already have it.
        if (frame.origin == selfId) return
        // Already seen this broadcast; dedup terminates the flood. A fresh frame may
        // still be *held* for delivery (an earlier same-origin frame is outstanding):
        // Seam.incoming promises per-sender send order and we re-stamp sender = origin,
        // so same-origin frames are released contiguously (#1272). Relay is never held —
        // gap-fill latency must not compound per hop.
        val admission = dedup.admit(frame, dedupNowMs)
        if (!admission.isNew) return

        deliver(admission.deliverable)
        // Re-flood to our own active neighbours minus the peer it arrived from,
        // until the hop budget runs out.
        if (frame.ttl > 1) flood(frame.decremented(), except = swatch.sender)
    }

    /** Surfaces released relay frames to the app, re-stamped with the origin as sender. */
    private suspend fun deliver(released: List<GossipFrame>) {
        for (frame in released) {
            spool.deliver(Swatch(payload = frame.payload, sender = frame.origin, sequence = frame.seq))
        }
    }

    /**
     * Answers an inbound heartbeat ping from a peer this node does not itself watch
     * — the reverse-edge-liveness half of the directed overlay.
     *
     * Under [RandomKRegular] the active view is an independent per-peer k-out sample, so edges are
     * **directed**: a peer may watch us without us watching it back. Its detector's
     * pings would otherwise go unanswered (no local detector matches that sender),
     * so the watcher would tear the edge down after its timeout and blacklist us —
     * collapsing the overlay to mutual-only edges. Answering here needs no
     * reconciliation on roster or view churn, and it leaves the k-out
     * view and detector set untouched — k-regularity is preserved; the pong merely
     * makes an existing directed edge observable from the watcher's side.
     *
     * Pings from an **active** neighbour are answered by that neighbour's own
     * detector (ping → pong inside [HeartbeatPartitionDetector]), so this is for
     * the asymmetric case. The active-view check races benignly with view
     * churn: a double pong is harmless, and a missed pong is retried by the
     * watcher's next ping one interval later. A neighbour that went quiet also gets a
     * double pong, from here and from the detector still probing it, until it is active again.
     *
     * The inbound loop does not wait for the pong, because a watcher that has stopped reading can
     * hold one up for ever (#4477). It gets no second one until the first is out, and the first is
     * given up at the next ping from anyone once the watcher has left.
     */
    private fun answerUnwatchedPing(
        swatch: Swatch,
        workers: CoroutineScope,
    ) {
        if (!swatch.startsWithBytes(PING_PREFIX_BYTES)) return
        dropFinishedPongs()
        val watcher = swatch.sender ?: return
        if (watcher in view.active.value || watcher in pongsOnTheirWay) return
        // Undispatched, so a fabric that takes the frame at once has it before this returns.
        pongsOnTheirWay[watcher] = workers.launch(start = CoroutineStart.UNDISPATCHED) {
            runCatchingCancellable { base.sendTo(watcher, PONG_PAYLOAD) }
                .onFailure { logger.debug { "gossip pong: dropping reply to $watcher — ${it.message}" } }
        }
    }

    private fun dropFinishedPongs() {
        val linked = peers.value
        pongsOnTheirWay.filterKeys { it !in linked }.values.forEach { it.cancel() }
        pongsOnTheirWay.values.removeAll { !it.isActive }
    }

    /**
     * Eager-flood to the active neighbours only. A defined no-op when the active
     * view is empty (alone in the session, or the view has not reconciled yet),
     * matching the [Seam] broadcast contract.
     *
     * **This never waits for a neighbour, so it puts no brake on a sender.** Each neighbour has a queue
     * and a sender of its own, and a slow one holds up only itself. A neighbour that is keeping up has
     * been sent the frame by the time this returns. For one that is not, the frame is queued, and
     * **at 1024 frames or 8 MiB the oldest queued frame is dropped**. Anti-entropy repairs that for a
     * replicated structure. An app whose broadcasts are said once, with nothing to repair them, can
     * pace itself with [flush]. Queued frames go when the neighbour leaves or this seam closes, so call
     * [flush] before a [close] that must not lose the last of them.
     *
     * The no-op **must not consume a per-origin seq**: the flood reaches nobody, so
     * a burned seq would be a permanent phantom gap — every future receiver would
     * first-sight this origin mid-stream and reorder-hold (up to a full
     * [reorderGrace]) everything sent after it (#1309). The check races benignly
     * with view reconciliation: a view that empties between the check and the flood
     * burns one seq into a gap the grace bounds, and a view that fills gains
     * receivers for the already-stamped frame.
     *
     * The payload is wrapped in a fresh origin-stamped [GossipFrame] so receivers
     * can dedup and relay it across the overlay (see the class KDoc).
     *
     * A `Torn` overlay throws [SeamTorn] (`state` delegates to [base]),
     * honouring the shared [Seam] send contract — a torn transport cannot deliver, so
     * swallowing the send would hide the failure. This is distinct from the empty-view
     * no-op below: an empty active view is a *live* seam with nobody to flood to yet
     * (recoverable), whereas `Torn` is terminal death (#1390).
     *
     * Under [RelayPolicy.NewestPerAuthor] the payload must be one the policy's `read` accepts. One
     * whose counter is not above its author's highest is not sent, because every neighbour that has
     * heard the author would drop it.
     *
     * @throws IllegalArgumentException under [RelayPolicy.NewestPerAuthor], if `read` refuses
     *   [payload]. What `read` throws is thrown on.
     */
    override suspend fun broadcast(payload: ByteArray) {
        if (state.value is SeamState.Torn) throw SeamTorn("broadcast on a Torn seam")
        if (view.active.value.isEmpty()) return
        val entry = newest?.let { relay ->
            relay.admitOwn(payload) ?: run {
                logger.debug { "gossip broadcast: not sent, its author already has a higher counter" }
                return
            }
        }
        flood(ownFrame(payload), except = null, entry)
    }

    /** [payload] under a header of this device's own, with the whole hop budget. */
    private fun ownFrame(payload: ByteArray): GossipFrame = GossipFrame.origin(selfId, nextSeq(), initialTtl, payload)

    /**
     * Queue [frame] for every active neighbour except [except] (the peer it arrived from, or `null`
     * for a locally-originated broadcast). Waits for none of them.
     *
     * Best-effort per neighbour: a frame dropped from a full queue, or whose send fails (e.g. a
     * neighbour that just left the base roster), is not resent here. [entry] is what the payload is,
     * under [RelayPolicy.NewestPerAuthor].
     */
    private fun flood(
        frame: GossipFrame,
        except: PeerId?,
        entry: RelayEntry? = null,
    ) {
        val encoded = frame.encode()
        for (peer in view.active.value) if (peer != except) outgoing.offer(peer, encoded, entry)
    }

    private fun nextSeq(): Long = seqLock.withLock { ++seqCounter }

    /** Tracked relay-dedup entries — O(origins). Test-only window onto the bound (#675). */
    internal val trackedDedupEntries: Int get() = dedup.trackedEntryCount

    /** Authors remembered under [RelayPolicy.NewestPerAuthor]. Test-only window onto the bound. */
    internal val trackedAuthors: Int get() = newest?.trackedAuthors ?: 0

    /**
     * Sends [payload] straight to [peer] over the [base] seam, never relayed. It waits
     * for the broadcasts already queued for [peer], so it never overtakes one. The bytes go as they are, except that a frame
     * which starts like one of this overlay's own gets four bytes in front, and the far end takes them off ([MarkedFrame]).
     *
     * @throws PayloadTooLarge when [payload] is over [maxPayloadBytes].
     * @throws UnsupportedOperationException always, under [RelayPolicy.NewestPerAuthor]: a direct
     *   frame carries nothing the policy could check, so the receiver would drop it.
     */
    override suspend fun sendTo(
        peer: PeerId,
        payload: ByteArray,
    ) {
        if (newest != null) throw UnsupportedOperationException("sendTo is not available under RelayPolicy.NewestPerAuthor")
        // The published budget holds on this route too, though the header is not paid here.
        maxPayloadBytes?.let { budget ->
            if (payload.size > budget) throw PayloadTooLarge(payload.size, budget, reservedBytes = GossipFrame.headerBytesFor(selfId))
        }
        outgoing.awaitSent(peer)
        // The mark fits: the budget keeps room for a broadcast's header, which is longer.
        base.sendTo(peer, MarkedFrame.toSend(payload))
    }

    /** The base's, so only a neighbour has one. A frame that was passed on counts for the neighbour that passed it on. */
    override fun arrivedFrom(peer: PeerId): Long? = base.arrivedFrom(peer)

    /**
     * Waits for the frames queued for each neighbour, and then for [base]'s own flush, whose answer this
     * gives. So over a base that can't tell, it is [FlushOutcome.Unsupported], but only after this
     * seam's queues have gone. One neighbour that has stopped reading is enough for
     * [FlushOutcome.TimedOut]. One that leaves meanwhile does not count against the answer: [peers] tells who left.
     * [FlushOutcome.Failed] once this seam is closed, or its scope has ended.
     *
     * It can also wait for one frame for each neighbour that was sent after the call: the first that [base] gets while this
     * goes from the one wait to the other. It never waits for more, so a busy sender cannot hold it up for ever.
     */
    override suspend fun flush(timeout: Duration): FlushOutcome =
        flushWithin(timeout) {
            if (outgoing.awaitAllSent()) {
                base.flush(Duration.INFINITE)
            } else {
                FlushOutcome.Failed(SeamTorn("this seam ended with frames still queued"))
            }
        }

    /** Closes [base] and drops the frames still queued for a neighbour. Call [flush] first to wait for them. */
    override suspend fun close(reason: CloseReason) {
        try {
            base.close(reason)
        } finally {
            stopWorkers()
        }
    }

    private fun stopWorkers() {
        val job = lifecycleLock.withLock {
            stopped = true
            workerJob
        }
        // Cancel outside the lock: completion handlers can run inline.
        job?.cancel()
        // The cancel ends the senders, but one whose send ignores it would keep a flush waiting.
        outgoing.close()
        spool.close()
    }

    private fun Swatch.isHeartbeat(): Boolean =
        startsWithBytes(PING_PREFIX_BYTES) || startsWithBytes(PONG_PREFIX_BYTES)

    private fun Swatch.startsWithBytes(prefix: ByteArray): Boolean {
        if (payloadSize < prefix.size) return false
        for (i in prefix.indices) if (byteAt(i) != prefix[i]) return false
        return true
    }

    public companion object {
        private const val RAW_BUFFER = 256

        // Constant roster for a base seam with no attestation concept — one shared instance,
        // never mutated.
        private val EMPTY_ROSTER: StateFlow<Map<PeerId, Principal>> =
            MutableStateFlow<Map<PeerId, Principal>>(emptyMap())

        // Generous default hop budget. Dedup terminates the flood; this only caps
        // pathological loops. Comfortably above the diameter of a k-regular overlay
        // at tens–low-hundreds peers (k ≈ 4–7 ⇒ diameter ≲ 4).
        private const val DEFAULT_TTL = 16

        /**
         * Default reorder-grace: generous against multi-path relay latency (≤ diameter
         * hops), small against the anti-entropy round that backstops abandoned gaps.
         */
        public val DEFAULT_REORDER_GRACE: Duration = 2.seconds

        // ASCII prefixes ⇒ a UTF-8 byte-prefix match is equivalent to the old decoded-String startsWith.
        private val PING_PREFIX_BYTES = HeartbeatPartitionDetector.PING_PREFIX.encodeToByteArray()
        private val PONG_PREFIX_BYTES = HeartbeatPartitionDetector.PONG_PREFIX.encodeToByteArray()

        // A bare pong frame, as HeartbeatPartitionDetector sends (prefix-matched by receivers).
        private val PONG_PAYLOAD = HeartbeatPartitionDetector.PONG_PREFIX.encodeToByteArray()
    }
}
