package us.tractat.kuilt.nw

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock as withMutex
import kotlinx.coroutines.withContext
import us.tractat.kuilt.core.CloseReason
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.FabricAvailability
import us.tractat.kuilt.core.FlushOutcome
import us.tractat.kuilt.core.PayloadTooLarge
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.PeerNotConnected
import us.tractat.kuilt.core.PumpFailure
import us.tractat.kuilt.core.PumpVerdict
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.Spool
import us.tractat.kuilt.core.Swatch
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.core.TransportRole
import us.tractat.kuilt.core.fabric.Claim
import us.tractat.kuilt.core.flushWithin
import us.tractat.kuilt.core.pumpIn
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.stream.DEFAULT_MAX_FRAME_SIZE
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import us.tractat.kuilt.core.SeamTorn

private val log = KotlinLogging.logger("us.tractat.kuilt.nw.NwSeam")

/**
 * Monotonic milliseconds from an arbitrary fixed origin — the production default for [NwSeam]'s
 * `nowMillis`. Mirrors `:kuilt-quilter`'s `MonotonicMillis.System`: time is a dependency, so the seam
 * takes a provider and a test passes a controlled counter rather than racing a wall clock.
 */
private val seamMonotonicMillis: () -> Long = kotlin.time.TimeSource.Monotonic.markNow().let { origin ->
    { origin.elapsedNow().inWholeMilliseconds }
}

/**
 * Full-mesh [Seam] over an [NwApi] — one peer's symmetric view of an N-peer
 * Network.framework session.
 *
 * ## Architecture B — one demux loop, identity resolved inline
 * [NwApi.bytesReceived] is a SINGLE flow multiplexing every connection. `NwSeam`
 * collects it **exactly once** (one receive loop) and demuxes by [NwConnectionId] —
 * there is no per-connection machine/collector. The seam owns the connection lifecycle
 * from [NwApi.connectionOpened] onward; discovery + dialling belong to `NwLoom` (Task 2.7).
 *
 * Four collectors, all launched [CoroutineStart.UNDISPATCHED] at construction so they
 * subscribe **before** `NwLoom` triggers advertise/browse/dial (subscribe-before-trigger,
 * since [NwApi]'s flows are hot with no replay). They — and the seam's three other coroutines —
 * start from the `init` block at the **foot** of this class; see it for why that position is
 * load-bearing rather than stylistic (#2462).
 *
 *  1. **connectionOpened** — learns which endpoint a dialled connection was for, and sends our identity
 *     frame (a [NwFrameType.Hello] carrying an [NwHello]: this peer's [PeerId] plus this connection's
 *     per-connection dedup nonce), unless collector 2 already has.
 *  2. **bytesReceived** — the demux + inline handshake. Each decoded frame is classified by its leading
 *     [NwFrameType] byte (#2425): a [NwFrameType.Hello] on an unresolved connection resolves identity, a
 *     [NwFrameType.Data] on a resolved one is stamped with that sender and handed to the bounded
 *     [deliveryStage] (drained by [deliveryDrainLoop] into [incoming]) so a slow local consumer never
 *     wedges this shared loop's reads for other connections' handshakes (#1415), and a
 *     [NwFrameType.Goodbye] on a draining link ends that drain. A remote hello can arrive before the opened
 *     event does, so this collector sends our own hello first if nobody has (#4369), and resolves the
 *     link only once it is written. **Either type in the wrong position is refused**,
 *     which is what the type byte bought: classification used to be POSITIONAL ("the first frame is the
 *     hello"), so a duplicate hello reached the consumer as data and an early data frame was fed to
 *     `NwHello.decode`.
 *  3. **connectionClosed** — the fast, reason-carrying close EVENT path: evicts the peer (conn-identity
 *     guarded so a deduped loser's close can't evict the survivor) and, when the last remote drops,
 *     **re-forms to [SeamState.Weaving] rather than latching [SeamState.Torn]** (#1513) — peer loss is
 *     recoverable, not terminal.
 *  4. **connectionStates** — the ONE drop-tolerant per-connection [NwConnState] STATE signal (#1539),
 *     reconciled by [reconcileStates], which unifies the former separate viability (#1509) and
 *     closed-markers (#1522) collectors. Each emission is a snapshot of every tracked connection's latest
 *     state; the reconcile dispatches per entry:
 *      - **[NwConnState.PathLost]** — a `ready → waiting` path loss (#1478) that fires NO
 *        [NwApi.connectionClosed]. Arms a per-connection grace timer ([wovenPathGrace]); if the path does not
 *        recover before it expires the connection is evicted (last-remote ⇒ re-form to [SeamState.Weaving],
 *        #1513 — NOT [SeamState.Torn]). The timer lives HERE, not in [NwApi], because only the seam owns an
 *        injectable [scope] (the test dispatcher under `runTest`) — `RealNwApi` runs on a GCD queue with no
 *        injectable clock.
 *      - **[NwConnState.Viable]** — a recovery (or the healthy steady state); cancels any armed grace timer.
 *      - **[NwConnState.Closed]** — the drop-tolerant TEARDOWN authority backstopping collector 3. The
 *        [NwApi.connectionClosed] event is a lossy `tryEmit`; a dropped `failed`/`cancelled` close would strand
 *        a permanent zombie peer. `Closed` is terminal + monotone + dominant STATE, so the seam tears any
 *        still-tracked connection whose state is `Closed` IMMEDIATELY (no grace timer), reusing [removeByConn]
 *        verbatim (tombstone, grace-timer cancel, conn-identity guard, last-remote re-form). Double-fire with
 *        collector 3 is safe: whichever runs first removes + tombstones the conn, the other sees `cs == null` →
 *        unknown-conn no-op.
 *     Reconciling the latest value (rather than reacting to transitions) means a dropped/coalesced signal can
 *     never strand an armed timer, miss a loss, or lose a close; the seam acts ONLY on a state's PRESENCE,
 *     NEVER on a key's absence.
 *
 * ## Hello first, goodbye last (#4369)
 * One coroutine writes on each link, its writer ([writeLoop]), and it asks the link's [NwLinkOrder] for its turn.
 * Whichever of collectors 1 and 2 reaches the link first starts it, and the hello is its first write. A link is
 * published only once our hello is on it, so no data can overtake the hello. A frame is counted on the link in the
 * critical section that takes it from the queue, so a link retired meanwhile gets its goodbye behind that frame.
 * A collector waits for no write but the hello, and for that no longer than [stallBound], not counting outages.
 *
 * ## A queue for each link, and a peer that stops reading (#4368)
 * [broadcast] and [sendTo] put a frame on the queue of each peer's link, an [NwOutbox], and the writer hands it to
 * [NwApi.send], at most [MAX_WRITE_BYTES] at a time. A sender waits only while a queue has no room. So one peer
 * that does not read holds up nobody's queue but its own.
 *
 *  - **A link that takes nothing for [stallBound] is let go** ([letGoStalled]): disconnected, then evicted. What is
 *    timed is one hand-over, never the depth of the queue. That is what our transport takes, not what the peer reads,
 *    so a peer that reads slowly but steadily can be let go too (#4546). The clock stands still while the path is
 *    out ([unlessStalled]).
 *  - **Its peer is then refused for a while** ([recordStallLocked]), or it would be back within a redial, to stall again.
 *  - **When the dedup replaces a link, its queue goes to the front of the winner's** ([NwOutbox.moveTo]). Only the
 *    frame its writer has started on stays, and the winner writes nothing until that is out or the link is gone.
 *    That is at most [replacementBound] ([limitHoldBack]), after which the winner sends the frame itself.
 *
 * The design, its limits and what was rejected are in `docs/architecture/nw-send.md`.
 *
 * ## Duplicate links: the one with the greater rank is kept (direction-free)
 * A full mesh double-dials each pair, producing two connections to the same peer. Each [ConnState]
 * mints a random [nonce][ConnState.nonce] **once, when it is created** (in the `getOrPut` factory —
 * so the nonce is available no matter which of the two loops observes the connection first). Each
 * end sends its nonce in its [NwHello], with [drops], how many times it has dropped a peer. When a connection to
 * `remoteId` resolves and another to the same `remoteId` already exists, the survivor is the one with the **greater
 * [NwLinkRank]**: the higher sum of the two counts, and then the smaller canonical link nonce
 * — `canonicalLinkNonce(myNonce, remoteNonce)`, an order-independent function of the two nonces
 * (sort their hex, join `"lo:hi"`). Because both ends see the same two hellos, both compute the same
 * rank and pick the same survivor with **no coordination and no dependence on dial
 * direction or collector ordering**; the loser is **drained** (below) and its later close is a no-op
 * (conn-identity guard).
 *
 * The counts are for a link that only one end knows is dead (#4372). That end has dropped the peer, so its next hello
 * says a higher count, and the other end moves to the new link at once. A seam that starts again starts from zero, so
 * an end that reads a lower count than before sends the higher one back ([NwFrameType.Echo], [countsRead]). The design is
 * `docs/architecture/nw-rejoin.md`.
 *
 * The nonce rule is a port of `:kuilt-core`'s `MeshSeam` rule — the old direction-based
 * rule could wedge a pair to zero under a multi-threaded dispatcher (direction was written by one
 * collector and read by another with no happens-before); the nonce rule cannot.
 *
 * ## The graceful displacement drain (#2425)
 * The loser used to be dropped from [conns] and cancelled in the same breath. That is the field defect:
 * the seam publishes a peer on the first link to resolve, may rebind it ~10 ms later, and the abrupt
 * cancel destroys whatever the consumer wrote into that window — measured on hardware as 182 bytes lost
 * with `peers` still naming the peer and `state` still [SeamState.Woven] throughout. Since #2425 a
 * displaced link is instead marked **draining** ([draining], keyed by connId because redial churn can
 * produce concurrent drains to one peer):
 *
 *  - it **stays in [conns] and stays resolved**, so its inbound [NwFrameType.Data] is still attributed to
 *    its peer — the #1528 misparse hazard does not apply, because we know whose it is;
 *  - it is **never selected for a send**: [broadcast]/[sendTo] route through [registry], which names the
 *    winner, and [auditRegistryLocked] reports a [registry] entry that ever names a draining connId;
 *  - it is sent exactly **one [NwFrameType.Goodbye]**, outside [lock], as the last thing written to it: its writer
 *    says it once the frame it is on is out (#4369);
 *  - it terminates when both ends have said goodbye | a terminal close/receive error | the injected
 *    [drainBound], and only THEN is it disconnected, removed from [conns] and tombstoned. The end that said
 *    goodbye first disconnects, on reading the other's, and the other's drain ends on that close (#4369).
 *    Every #1528 tombstone obligation is relocated to drain-end, not removed.
 *
 * **Both dedup arms drain.** The keep arm also dropped its loser abruptly, and since both ends dedup onto
 * the same physical link, *our* keep-arm loser is the *remote's* replace-arm loser — with its window
 * frames in flight toward us. Fixing only the replace arm would leave the bug half-fixed in a way no
 * single-ended test can show.
 *
 * The `GOODBYE` is what makes the drain sound rather than an optimisation of it. #2467 proved the TLS-PSK
 * binding surfaces no TCP FIN, so terminating on "the remote cancelled" is self-defeating: that signal
 * exists only while the remote still cancels abruptly, and once both ends drain neither sends it — every
 * formation's drain would then run to the full bound and the ordering hold below would stall the healthy
 * path for that entire bound. [drainBound] is a **zombie-link backstop**, not the mechanism.
 *
 * ## The receiver ordering hold (#2425)
 * [Seam.incoming] promises frames in send order. The remote's stream is strictly loser-then-winner — it
 * writes on the link it published, rebinds, then writes on the winner — but *cross-link* ordering is not a
 * transport guarantee, so draining without a hold would trade silent loss for silent reordering. So a
 * per-peer hold ([orderingHolds]) is armed at the dedup and released once every draining link to that peer
 * has had its tail: the remote's `GOODBYE`, or the end of the drain if none comes. While it is armed, a frame
 * is buffered if a link the peer wrote on earlier is still to have its tail. So the WINNER's frames wait for every
 * DRAINING link, whatever its rank, and with two of those the newer one's wait for the older ([OrderingHold.replace],
 * #4368). Our own unfinished send keeps the link open, never the hold (#4369).
 *
 * One order is still wrong, and a receiver cannot see it from here: a link's hello comes after frames from the link that
 * replaced it. `docs/architecture/nw-send.md` has it.
 *
 * **The hold buffers and continues; it can never suspend the demux loop.** Both links' bytes arrive
 * through the single [bytesReceivedLoop], so a hold that suspended that loop on a winner frame could
 * never process the `GOODBYE` that would release it — the seam would wedge permanently. [stageInboundData]
 * is therefore append-and-return whenever the hold is armed and has room; the only lock it takes is
 * [stageMutex], whose other holders ([armOrderingHold], [releaseOrderingHold]) wait on nothing the demux
 * loop produces.
 *
 * **Sequence is stamped at release time**, inside [stageMutex], so stamped order is delivery order.
 * The buffer is bounded ([orderingHoldCapacity]); on overflow it **releases early with a WARN and accepts
 * the reorder** rather than backpressuring, which would reintroduce the deadlock by another route.
 *
 * ## Thread-safety
 * The [registry] and [conns] maps are shared across the four lifecycle collectors (each `collect` is
 * internally sequential, but they run concurrently) and the caller-driven [broadcast]/[sendTo].
 * All map access, and every [NwOutbox], is guarded by one [reentrantLock] (atomicfu). **No `suspend`/`api.*`
 * call ever runs under the lock** — what to write, disconnect or deliver is decided under it, and done outside it,
 * and so is every wake-up ([Wakeups]). The only other lock, [stageMutex], is never held together with it. Correct under a multi-threaded dispatcher; no single-thread-confinement crutch.
 *
 * ## Peer loss is recoverable — re-form, don't tear (#1513)
 * A dropped remote (a clean [NwApi.connectionClosed], a send-failure eviction, or a #1478 grace-timer
 * expiry) is NOT terminal: when the last remote leaves, the seam transitions [SeamState.Woven] →
 * [SeamState.Weaving] and resets [peers] to `{selfId}`, keeping [incoming] open and waiting for a peer
 * to (re)connect (`NwLoom` redials — #1513). `SeamState` blesses `Woven → Weaving` as the recoverable
 * "re-forming" transition; a later peer add flips it back to [SeamState.Woven] via [addRemotePeer].
 * [SeamState.Torn] latches on ONLY four paths — an explicit consumer [close], the initial
 * `NwLoom.weave` timeout (which routes through [close] as [CloseReason.Unreachable]), the byte stream
 * itself failing (`onBytesPumpFailure`, [CloseReason.Error]), and the delivery buffer refusing a frame
 * (`onDeliveryFailure`, [CloseReason.Error]); it is never a consequence of peer loss.
 *
 * ## The wedge watchdog — diagnostics for a formation that fails SILENTLY (#2420)
 * This fabric's characteristic failure is silence: a seam that has resolved a peer and cannot move a byte
 * over it emits nothing at all, so a wedged device and an idle one produce identical logs. Three signals
 * attack that, and the LEVEL SPLIT between them is deliberate — ERROR for a contract violation, WARN for
 * a condition. Do not flatten them:
 *
 *  - **[auditRegistryLocked] — ERROR.** A [registry] entry naming a connId absent from [conns]. That is
 *    contract-impossible per this class's own model, so it can only be a host-side bookkeeping bug. Run in
 *    every critical section that removes from [conns], plus periodically from the watchdog.
 *  - **[sweepInboundSilence] — WARN.** A settled peer whose live link has carried no inbound frame for at
 *    least one [inboundSilenceProbe]. A *condition*, not a bug — an application with nothing to say looks
 *    the same — reported once per silence episode per link.
 *  - **`nw.seam.publish-swap` — WARN**, from [resolveIdentity]'s dedup-replace arm. The peer was published
 *    on one connection, the consumer could see and write to it, and the seam then moved it to another and
 *    closed the first. It carries how wide that window was and how many frames were written into it. This
 *    is the one of the three that a two-sided byte ledger has actually implicated in a field wedge.
 *
 * Both log identities and state (connIds, peer ids, the dialled endpoint, `state`, `peers`, the whole
 * `peer→conn` registry), never sizes: a count says that something changed, the identities say what.
 * Neither ever tears, redials or remediates — the consuming application's own bounds are authoritative and
 * nothing here may race them. This is observability.
 *
 * ## [settledEndpoints] — the redial signal for `NwLoom`
 * `NwLoom`'s redial loop must know which discovered endpoints still need dialling. The seam is the only
 * layer that resolves a browse-time endpoint to a stable [PeerId] (via the [NwHello] handshake), so it
 * publishes [settledEndpoints]: the set of endpoint ids that need no (further) dial — either the endpoint
 * of a currently-connected peer, or an endpoint that resolved to `selfId` (a self-dial the guard drops).
 * The mapping is learned from whichever connection to a peer carried a non-null [NwConnectionOpened.endpoint]
 * (the outbound dial), so even when the surviving link is the *inbound* one, the peer's endpoint is still
 * known — this is what stops the double-dial dedup loser's close from provoking an endless redial storm.
 *
 * @param selfId this peer's stable identity, sent (with a per-connection nonce) as the first framed
 *   message on each connection.
 * @param api    the transport moving raw bytes over open connections.
 * @param scope  coroutine scope hosting the collectors; cancelled on teardown.
 * @param random source of per-connection dedup nonces; production defaults to [Random.Default], tests
 *   inject a seeded [Random] so the dedup tiebreak is deterministic.
 * @param policy delivery policy for the inbound [Spool] (default [DeliveryPolicy.Reliable]).
 * @param wovenPathGrace how long a path-lost (`ready → waiting`) connection is given to recover before
 *   the seam evicts it — re-forming to [SeamState.Weaving] if it was the last remote (#1478/#1513).
 *   Production default [DEFAULT_WOVEN_PATH_GRACE] (10s); tests inject a small value. Injected via
 *   [scope]'s (test) dispatcher, so it advances under virtual time.
 * @param inboundSilenceProbe how often the wedge watchdog sweeps ([inboundSilenceLoop]) — the granularity
 *   of the `nw.seam.inbound-silent` WARN and of the periodic [auditRegistryLocked] re-assertion (#2420).
 *   [Duration.ZERO] or negative disables the sweep entirely (the audit still runs at every mutation site).
 *   Production default [DEFAULT_INBOUND_SILENCE_PROBE]; tests inject a small value and drive it with
 *   `advanceTimeBy`.
 * @param drainBound how long a deduplicated loser is drained before the seam gives up on the remote's
 *   `GOODBYE` and disconnects it anyway (#2425). A **zombie-link backstop**, never the mechanism: on
 *   a healthy link the remote's frames are released by its goodbye, milliseconds after the swap, with no
 *   timer involved. It times only the wait for a goodbye. What this seam still has to write,
 *   and the one frame the far end may be part-way through, are given longer ([awaitDrainBound]). It also disposes of the link where a binding is slow to report the remote's close (#4363).
 *   Production default [DEFAULT_DRAIN_BOUND]; tests inject a small value and drive it with `advanceTimeBy`.
 *   Injected via [scope]'s (test) dispatcher, so it advances under virtual time.
 * @param orderingHoldCapacity how many winner-link frames the per-peer ordering hold will buffer for a
 *   peer with a drain in progress before it releases early, WARNs, and accepts the reorder (#2425).
 *   Bounded, never unbounded; backpressuring instead would put the demux loop back in the deadlock the
 *   hold exists to avoid. Production default [DEFAULT_ORDERING_HOLD_CAPACITY] — the same shape as
 *   [DELIVERY_STAGING_CAPACITY], since it absorbs the same kind of transient.
 * @param nowMillis monotonic-milliseconds provider, injected because time is a dependency. Read by
 *   the `nw.seam.publish-swap` diagnostic, to measure how long a peer was published on a link before the
 *   seam moved it (#2420), and by the stall clock, for how long a path was up before it went out (#4368); production default [seamMonotonicMillis], tests pass a controlled counter.
 * @param maxFrameBytes the largest FRAME this seam's framing will carry, enforced by both edges of the
 *   wire — [encodeFrame] on send and each connection's [NwFramer] on receive. One number, threaded to
 *   both, so the ceiling this seam *publishes* is by construction the ceiling it *enforces* (#2069);
 *   previously each edge reached for [DEFAULT_MAX_FRAME_SIZE] independently and the seam published
 *   nothing. Since #2425 the published [maxPayloadBytes] is this less [NwWire.TYPE_BYTES], because the
 *   frame's leading type byte is spent out of the caller's budget rather than added to the wire.
 *   Production default [DEFAULT_MAX_FRAME_SIZE] (16 MiB); tests inject a small value so an over-budget
 *   payload costs bytes rather than megabytes.
 * @param maxQueuedBytes how much may wait on one link before a sender waits for room (#4368). A frame larger than
 *   this goes onto an empty queue only, alone. Production default [DEFAULT_MAX_QUEUED_BYTES].
 * @param stallBound how long a link may take nothing it is offered before it is let go, and how long its peer is
 *   first refused for (#4368). Time with the path out does not count. Production default [DEFAULT_STALL_BOUND]. Runs on [scope]'s dispatcher, so it
 *   advances under virtual time.
 * @param replacementBound how long a link the dedup has replaced may hold back the one that replaced it, in all,
 *   while it finishes the frame it is on (#4368). Production default [DEFAULT_REPLACEMENT_BOUND]. On [scope]'s
 *   dispatcher too.
 */
internal class NwSeam(
    override val selfId: PeerId,
    private val api: NwApi,
    private val scope: CoroutineScope,
    private val random: Random = Random.Default,
    private val policy: DeliveryPolicy = DeliveryPolicy.Reliable,
    private val wovenPathGrace: Duration = DEFAULT_WOVEN_PATH_GRACE,
    private val inboundSilenceProbe: Duration = DEFAULT_INBOUND_SILENCE_PROBE,
    private val drainBound: Duration = DEFAULT_DRAIN_BOUND,
    private val orderingHoldCapacity: Int = DEFAULT_ORDERING_HOLD_CAPACITY,
    private val nowMillis: () -> Long = seamMonotonicMillis,
    // ROLES ONLY — deliberately NOT a TransportCapability. The loom's `availability()` answers "is this
    // fabric usable on this runtime" (a platform question); routing it in here is what let a seam publish
    // a confident path verdict it had never observed (#1712). Narrowing the type makes that
    // structurally impossible rather than merely discouraged: there is no availability to launder.
    private val staticRoles: Set<TransportRole> = NwLoom.NW_ROLES,
    private val maxFrameBytes: Int = DEFAULT_MAX_FRAME_SIZE,
    private val maxQueuedBytes: Int = DEFAULT_MAX_QUEUED_BYTES,
    private val stallBound: Duration = DEFAULT_STALL_BOUND,
    private val replacementBound: Duration = DEFAULT_REPLACEMENT_BOUND,
) : Seam {

    /**
     * Per-connection mutable state. All fields read/written only under [lock]; [framer] is driven
     * only by the single bytes loop. [nonce] is minted once at creation and never mutated — it is
     * this connection's contribution to the link's [NwLinkRank].
     */
    private class ConnState(val nonce: ByteArray, maxFrameBytes: Int, maxQueuedBytes: Int) {
        val framer: NwFramer = NwFramer(maxFrameBytes)

        /** Whose turn it is to write on this connection. Thread-safe by itself, unlike the rest (#4369). */
        val order: NwLinkOrder = NwLinkOrder()

        /** What waits to be written here, taken in order by the link's one writer, [writeLoop] (#4368). */
        val outbox: NwOutbox = NwOutbox(maxQueuedBytes)

        /** What has arrived, for [awaitDrainBound]. Written by the one reader, [demuxChunk]. */
        val heard: MutableStateFlow<Heard> = MutableStateFlow(Heard(chunks = 0, frames = 0, midFrame = false))

        /** Completed when the link's writer ends: its goodbye is out, or the link is gone. */
        val written: CompletableDeferred<Unit> = CompletableDeferred()

        var resolvedPeerId: PeerId? = null

        /** Running while a link that replaced this one waits for it ([limitHoldBack]). Guarded by [lock]. */
        var holdBackTimer: Job? = null

        /** The hello this seam wrote here. Set once, as it is written, which is before the link can resolve. */
        var ourHello: NwHello? = null

        /** Set once, as the link resolves, before any data is read. */
        var rank: NwLinkRank? = null

        /**
         * The browse-time endpoint this connection was dialled to, from [NwConnectionOpened.endpoint];
         * `null` for an inbound (accepted) connection. Used to learn a peer's [NwEndpoint.id] so
         * [settledEndpoints] can tell `NwLoom` which endpoints still need (re)dialling (#1513).
         */
        var endpoint: NwEndpoint? = null

        /**
         * How many DATA frames have arrived on this connection since it resolved (#2420). Counted under
         * [lock] on the [FrameOutcome.Data] arm, so it is the count of frames actually attributed to a
         * peer — the identity handshake is deliberately not counted, because "the `NwHello` arrived" is
         * already said by `nw.seam.resolved.first` and the question the watchdog answers is whether
         * anything traversed the link AFTERWARDS.
         */
        var inboundFrames: Long = 0

        /** [inboundFrames] as of the previous watchdog sweep; the two differ iff a frame arrived in between. */
        var framesAtLastSweep: Long = 0

        /** Consecutive watchdog sweeps that observed no change in [inboundFrames]. Reset by any arrival. */
        var silentSweeps: Int = 0

        /** Whether the current silence episode has already been reported — one WARN per episode, not per sweep. */
        var silenceReported: Boolean = false

        /**
         * Frames this link's writer has STARTED on (#2420), counted under [lock] as it takes each one. Not
         * delivered, and perhaps not yet taken by the transport either: a write waits while the peer is not
         * reading (#4368). A frame still queued is not counted, and moves with the queue if the link is replaced.
         * It is what turns `nw.seam.publish-swap` from a window into a quantity.
         */
        var outboundFrames: Long = 0
    }

    /** How many chunks and whole frames a link has brought, and whether another frame has begun to arrive. */
    private data class Heard(val chunks: Long, val frames: Long, val midFrame: Boolean)

    /**
     * The live connection carrying a resolved peer, its state, its rank, and WHEN the
     * peer was published on this connection ([nowMillis]) — the start of the publish-then-swap window that
     * `nw.seam.publish-swap` measures.
     */
    private data class Winner(
        val connId: NwConnectionId,
        val cs: ConnState,
        val rank: NwLinkRank,
        val publishedAtMillis: Long,
    )

    private val lock = reentrantLock()

    /**
     * The peers this seam has lost. A link that was already open when a peer was lost, and turns out to be that peer's, is
     * refused ([resolveIdentity]). The live links a peer has lost are for its [OrderingHold] to put in their place.
     * Guarded by [lock].
     */
    private val losses = NwLossRecord(cap = TOMBSTONE_CAP)

    /**
     * How many times this seam has dropped a peer from `peers`, whoever it was (#4372). It goes in every hello, so it only
     * ever goes up while the seam lives. One count and not one for each peer, because a hello is written as its link
     * opens, before the seam can know who will read it. Guarded by [lock].
     */
    private var drops: NwDropCount = NwDropCount.ZERO

    /** Test-only window onto [drops]. */
    internal val dropsSoFar: NwDropCount get() = lock.withLock { drops }

    /** The highest count each peer's hellos have said. Guarded by [lock]. */
    private val countsRead = NwCountsRead(cap = TOMBSTONE_CAP)

    /** Test-only window onto what [losses] holds. */
    internal val lostPeersWithOpenLinks: Int get() = lock.withLock { losses.peersWithOpenLinks }

    /** Resolved remote identity → the live connection carrying it (+ its rank). */
    private val registry = mutableMapOf<PeerId, Winner>()

    /** Every connection this seam has seen → its [ConnState]. */
    private val conns = mutableMapOf<NwConnectionId, ConnState>()

    /**
     * Connections currently under a path-loss grace timer (#1478): connId → the pending tear [Job].
     * Armed by [reconcileStates] when a connection's latest state is [NwConnState.PathLost], cancelled when
     * it reconciles back to [NwConnState.Viable] (recovery) or on any close/eviction of the connection.
     * Guarded by [lock] like [conns]/[registry].
     */
    private val graceJobs = mutableMapOf<NwConnectionId, Job>()

    /** A peer this seam let go because it had stopped reading (#4368). */
    private class Stall(
        /**
         * How long it is refused for. Doubles if it stalls again before [timer] has run out. Zero if its path was out for
         * part of the time, and it had not stalled lately: that may be no fault of its own, but the next one counts.
         */
        val backOff: Duration,
        /** Ends [refusing] after [backOff], and forgets the stall [MAX_STALL_BACK_OFF] after that. */
        val timer: Job,
    ) {
        var refusing: Boolean = backOff > Duration.ZERO
    }

    /** Peers let go for a stall and not yet forgotten. Guarded by [lock]. */
    private val stalls = mutableMapOf<PeerId, Stall>()

    /** Which dedup arm displaced a link — the only thing that differs between the two drains (#2425). */
    private enum class DrainArm(val label: String) {
        /** The peer was PUBLISHED on this link and has been moved off it: the publish-then-swap window. */
        Replace("replace"),

        /** This link resolved second and lost; the peer was never published on it locally. */
        Keep("keep"),
    }

    /** How a drain ended (#2425) — the field that says whether the mechanism worked or was backstopped. */
    private enum class DrainOutcome(val label: String) {
        /** Both ends have said goodbye, and it fell to this one to close the link. */
        Goodbye("goodbye"),

        /**
         * The link closed under the drain — a close event, a `Closed` state, a send failure, a refused frame.
         * Routine at the end that said goodbye second: the far end closes the link on reading that (#4369).
         */
        LinkLoss("error"),

        /**
         * [drainBound] expired first. A zombie link, or one whose close the binding was slow to report: Apple's
         * can take longer than [DEFAULT_DRAIN_BOUND] to notice that the far end closed (#4363). In that second
         * case the far end's goodbye has already released the ordering hold, so only the socket has waited.
         */
        Bound("bound"),
    }

    /**
     * A deduplicated loser being drained rather than cancelled (#2425).
     *
     * Everything the `nw.seam.publish-swap` WARN reports is captured HERE, at the swap, and reported at
     * drain END — because the outcome is the half of that report a field capture could not previously
     * get, and a window measured at the swap is meaningless without knowing whether the drain that
     * followed it actually delivered anything.
     */
    private class Drain(
        val peer: PeerId,
        val arm: DrainArm,
        /** The winner the peer is (or stayed) bound to, for the report's `now-on=`. */
        val winner: NwConnectionId,
        val loserDialled: String,
        val winnerDialled: String,
        /** How long the peer was published on the drained link before it was displaced; 0 on [DrainArm.Keep]. */
        val visibleForMillis: Long,
        /** Frames whose writing began on the drained link before the drain did: the window's writes. */
        val framesWritten: Long,
    ) {
        /** The [drainBound] backstop. Set once, immediately after the drain is registered. */
        var boundJob: Job? = null

        /** DATA frames the remote delivered on this link AFTER the drain began — what the drain saved. */
        var drainedFrames: Long = 0
    }

    /**
     * Connections currently DRAINING (#2425): connId → its [Drain]. Keyed by connId, never by peer —
     * redial churn can leave two drains to one peer in flight at once, and a peer-keyed map would let the
     * second silently discard the first's bookkeeping. Guarded by [lock] like [conns]/[registry].
     *
     * A connId in here is still in [conns] and still resolved; it is never in [registry].
     */
    private val draining = mutableMapOf<NwConnectionId, Drain>()

    /**
     * Bounded FIFO of connIds recently removed from [conns] (#1528). A late/buffered data frame can arrive
     * on a connection AFTER it was evicted (dedup loser, self-connection drop, close, [removeByConn]); without
     * this set [getOrCreateConn] would RESURRECT a fresh [ConnState] (`resolvedPeerId == null`) and
     * misparse that DATA frame as an [NwHello] — throwing out of the decode (killing the receive loop) or
     * registering a phantom peer. Every removal site records the connId here; the bytes loop then DROPS a
     * frame for a connId that is not in [conns] but IS tombstoned. Genuinely-new connIds (never seen, never
     * tombstoned) still create a [ConnState] — preserving the #1509 lost-wakeup reconcile where the bytes loop
     * is the first to observe a new connection. A [LinkedHashMap] gives O(1) membership + insertion order for
     * pruning; capped at [TOMBSTONE_CAP] so a long-lived churny seam can't grow it without bound (in-flight
     * buffered frames arrive within milliseconds of removal, so a modest cap is ample). Guarded by [lock].
     *
     * The value is who the connection had resolved to, [selfId] for a self-connection, or `null` if it never
     * resolved. An opened event can be handled after its connection has come and gone, and its dialled
     * endpoint is still worth learning (#4369).
     */
    private val tombstones = LinkedHashMap<NwConnectionId, PeerId?>()

    /**
     * Record [connId] as recently-removed, pruning the oldest tombstone past [TOMBSTONE_CAP]. A connection
     * can be removed twice, by its close event and its closed state; the first record stands, because only
     * that caller still knew who it had [reached]. Called under [lock].
     */
    private fun tombstoneLocked(connId: NwConnectionId, reached: PeerId?) {
        if (connId in tombstones) return
        tombstones[connId] = reached
        if (tombstones.size > TOMBSTONE_CAP) tombstones.remove(tombstones.keys.first())
    }

    /**
     * Sticky map of resolved remote [PeerId] → the [NwEndpoint.id] a connection to it was dialled on
     * (learned from any connection to that peer that carried a non-null [NwConnectionOpened.endpoint],
     * winner or dedup-loser). Guarded by [lock]. Feeds [settledEndpoints] (#1513).
     */
    private val peerEndpoint = mutableMapOf<PeerId, String>()

    /** Endpoint ids that resolved to [selfId] (a self-dial the guard drops) — never redial these. Under [lock]. */
    private val selfEndpointIds = mutableSetOf<String>()

    /**
     * Peers whose [registry] entry has already been reported as an orphan by [auditRegistryLocked], so one
     * bookkeeping bug costs one ERROR rather than one per mutation and one per watchdog sweep. Pruned to
     * [registry]'s keys on every audit, so it is bounded by the roster and an entry cannot outlive its peer.
     * Guarded by [lock].
     */
    private val reportedOrphans = mutableSetOf<PeerId>()

    private val _settledEndpoints = MutableStateFlow<Set<String>>(emptySet())

    /**
     * The set of discovered-endpoint ids that need no (further) dial: the endpoint of every currently
     * connected peer, plus every endpoint that resolved to [selfId]. `NwLoom`'s redial loop dials the
     * *complement* — a discovered endpoint absent from this set — with backoff (#1513). Recomputed under
     * [lock] on every membership/identity change ([refreshSettledLocked]).
     */
    internal val settledEndpoints: StateFlow<Set<String>> = _settledEndpoints.asStateFlow()

    /**
     * The roster and the lifecycle, as ONE value (#4395): see [NwMembership] for why two flows could be
     * read in a combination this seam never held, in all three directions a transition runs. [peers] and
     * [state] are projections of it, so each write moves both at once. One read of [membership] is always
     * a pair this seam held; a read of [peers] and then of [state] is two reads, and a write can land
     * between them.
     *
     * Written ONLY under [lock]: the live transitions through [publishLiveLocked], and the terminal one
     * by [latchTorn]. The live writer refuses every publish once [closed] is set, so the collapse
     * [latchTorn] publishes is **final**, not merely last-so-far (#2648).
     *
     * The guard is what makes the collapse safe to move ahead of the `Torn` write rather than merely
     * earlier. [close] used to collapse in a SECOND lock acquisition after [latchTorn] had already
     * published `Torn`, so a receive-loop coroutine blocked on [lock] could resolve an identity in
     * between and re-add a remote to a seam that was already `Torn` — healed only because the collapse
     * came afterwards. Since #4395 the collapse and `Torn` are one value, and the guard is what keeps a
     * late [addRemotePeer] from publishing a [NwMembership.Live] over it.
     *
     * The guard reads [closed] rather than a second marker, and rather than the published state, because
     * [closed] is CAS-set at the very top of [latchTorn], strictly BEFORE the lock that latches is even
     * taken, so it is *conservative*: it refuses a publish in the window before the latch too, and every
     * publish it refuses there is one the imminent latch would have replaced anyway. Reusing it keeps
     * "teardown has begun" a single fact; this file already reads it for exactly that in five loops.
     *
     * Not a `SeamStateGate`, and not a bare `MutableStateFlow<SeamState>` either. The gate latches a
     * lifecycle alone and cannot carry the roster beside it; this flow's terminal latch is the same
     * argument the bare state flow it replaced was exempted on: every writer, terminal and live alike,
     * takes this seam's own [lock], and the check and the write are one critical section.
     */
    private val _membership = MutableStateFlow<NwMembership>(NwMembership.Live(setOf(selfId)))

    /** The roster and lifecycle as one snapshot: what a reader that needs the PAIR reads (#4395). */
    internal val membership: StateFlow<NwMembership> = _membership.asStateFlow()

    override val peers: StateFlow<Set<PeerId>> = Projection(_membership) { it.peers }

    // Weaving until the first remote peer resolves, then Woven; re-forms Woven→Weaving on last-remote
    // loss (recoverable, #1513); latches Torn ONLY through close(), never on peer loss. Derived from
    // [_membership], so it moves in the same write as the roster it follows from.
    override val state: StateFlow<SeamState> = Projection(_membership) { it.state }

    // Live capability (#1541/#1554): ROLES seeded from [staticRoles] and thereafter driven by the injected
    // path monitor ([NwApi.pathState]). The monitor moves [TransportCapability.availability] as the real-world
    // path goes up/down or the Local-Network permission is denied, AND folds the live interface type into the
    // ROLES — a peer-to-peer AWDL path adds [TransportRole.WifiDirect], an infrastructure path adds
    // [TransportRole.WifiLan], atop the fabric's base Discovery+Data ([NwLoom.NW_ROLES]). A MutableStateFlow so
    // the write from the single [pathStateLoop] collector is thread-safe (CAS) under any dispatcher.
    //
    // AVAILABILITY starts at [unobservedCapability]'s Unknown and is ONLY ever set from an observed path
    // (#1712): nothing here can report a verdict the monitor has not supplied. [staticRoles] carries no
    // availability to fall back on, by construction.
    private val _capability = MutableStateFlow(unobservedCapability)
    override val capability: StateFlow<TransportCapability> = _capability.asStateFlow()

    private val spool = Spool<Swatch>(policy)
    override val incoming: Flow<Swatch> = spool.incoming

    /**
     * Bounded per-seam staging channel decoupling the single demux/receive loop from delivery
     * backpressure (#1415). [bytesReceivedLoop] classifies a frame and hands the resulting DATA [Swatch]
     * here; the single [deliveryDrainLoop] pulls from it and calls the (SUSPEND-under-[DeliveryPolicy.Reliable])
     * [Spool.deliver]. Without this stage the demux loop suspends INSIDE [Spool.deliver] whenever ONE peer's
     * consumer is slow and its [spool] is full — wedging reads for EVERY connection, including the identity
     * handshakes of newly-arriving peers (per-link-loop fabrics like `MeshSeam` don't suffer this because each
     * link has its own loop). With the stage, a slow consumer backs up its own delivery while the shared loop
     * keeps flowing, so a later connection's handshake still resolves.
     *
     * It is **bounded** ([DELIVERY_STAGING_CAPACITY]) — no unbounded growth, which would be the contract
     * violation this design must not introduce — so a consumer that stays slow *forever* still eventually
     * backpressures the demux loop, but only after this headroom fills, and only DATA frames queue (identity
     * frames resolve inline, never through the spool). Overflow is always SUSPEND (never lossy) regardless of
     * [policy]: the [spool] alone applies the delivery policy; this stage only moves WHERE the backpressure is
     * felt (the drain, not the shared loop). The single dedicated reader is the sanctioned FIFO pattern, not a
     * single-thread-confinement crutch: sequence order is preserved because [bytesReceivedLoop] stamps each
     * [Swatch]'s sequence in arrival order and enqueues it in that order.
     */
    private val deliveryStage: Channel<Swatch> = Channel(capacity = DELIVERY_STAGING_CAPACITY)

    /**
     * Serialises **every** write to [deliveryStage] with the ordering-hold decision that precedes it
     * (#2425), so a flush and a fresh arrival can never interleave into the stage out of order.
     *
     * A coroutine [Mutex], not the seam-wide [lock]: the guarded region contains [Channel.send], which
     * suspends when the (bounded) stage is full. That is the exact opposite of [lock]'s no-suspend rule,
     * and the reason the two are separate primitives rather than one. **[lock] is never held while this
     * is acquired, and this is never held while [lock] is acquired** — the two are strictly disjoint, so
     * there is no ordering to invert.
     *
     * It cannot deadlock the demux loop against itself: [stageInboundData] is called only from
     * [bytesReceivedLoop], and the only other holders ([armOrderingHold], [releaseOrderingHold]) wait on
     * nothing but [deliveryDrainLoop]'s consumption — which the demux loop is not needed for.
     */
    private val stageMutex = Mutex()

    /**
     * Peers whose winner-link frames are being held pending a draining link's tail (#2425). **Guarded by
     * [stageMutex] only** — never by [lock] — so the hold decision and the [deliveryStage] write it guards
     * are one atomic step.
     *
     * A peer's presence as a key IS the armed flag; there may be no frames yet. Bounded by
     * [orderingHoldCapacity], after which the hold releases early (see [stageInboundData]).
     */
    private val orderingHolds = mutableMapOf<PeerId, OrderingHold>()

    /**
     * The frames held for one peer, in arrival order, and the replaced links they may have to wait for.
     *
     * The links whose tail is awaited are named, not counted, because a drain reports its tail more than once: when
     * the goodbye comes and again when the drain ends. Redial churn can leave two drains to one peer running, and a
     * late second report from the older must not release what the newer is still holding (#4369).
     */
    private class OrderingHold {
        /** Links the peer has done with, in the order it wrote on them. The live link comes after them all. */
        private val replaced = mutableListOf<ReplacedLink>()
        private val awaiting = mutableSetOf<NwConnectionId>()
        private val frames = mutableListOf<HeldFrame>()

        val isOver: Boolean get() = awaiting.isEmpty()
        val size: Int get() = frames.size

        /**
         * [link] has been replaced, and its tail is still to come if [awaitTail]. [lost] names the live links
         * that have gone since the last call, oldest first.
         *
         * Its rank says where it belongs. A peer moves only to a link with a greater one, so it wrote on this link
         * before any with a greater rank. A link that was live until now so comes last, and its frames, which were
         * waiting for every link already here, go on waiting.
         *
         * A lost link, and all before it, are older than any link still to come, because one opened before the peer
         * was dropped is refused ([NwLossRecord.wasOpen]). So it goes in too, even if it brought nothing.
         */
        fun replace(link: NwConnectionId, rank: NwLinkRank, lost: List<NwConnectionId>, awaitTail: Boolean) {
            lost.forEach { replaced += ReplacedLink(it, rank = null) }
            val place = replaced.indexOfLast { it.rank == null || it.rank < rank } + 1
            replaced.add(place, ReplacedLink(link, rank))
            if (awaitTail) awaiting += link
        }

        fun tailIsIn(link: NwConnectionId) {
            awaiting -= link
        }

        /** Whether a link the peer wrote on before [link] has its tail still to come. */
        fun mustWait(link: NwConnectionId): Boolean = replaced.take(placeOf(link)).any { it.connId in awaiting }

        fun hold(link: NwConnectionId, bytes: ByteArray) {
            frames += HeldFrame(link, bytes)
        }

        /** Take out every frame that need wait no longer, in the order the peer wrote them. */
        fun takeReady(): List<ByteArray> {
            val (held, ready) = frames.partition { mustWait(it.connId) }
            frames.clear()
            frames += held
            return inWritingOrder(ready)
        }

        fun takeAll(): List<ByteArray> = inWritingOrder(frames.toList()).also { frames.clear() }

        private fun inWritingOrder(some: List<HeldFrame>) = some.sortedBy { placeOf(it.connId) }.map { it.bytes }

        private fun placeOf(link: NwConnectionId): Int =
            replaced.indexOfFirst { it.connId == link }.let { if (it < 0) replaced.size else it }
    }

    /** A link in an [OrderingHold]. [rank] is `null` for one that was lost, which no later link goes ahead of. */
    private class ReplacedLink(val connId: NwConnectionId, val rank: NwLinkRank?)

    /** A frame waiting in an [OrderingHold], and the link it came on. */
    private class HeldFrame(val connId: NwConnectionId, val bytes: ByteArray)

    // Single latch flag, read/written across every path (receive/close/send).
    private val closed = atomic(false)

    private val _tornDown = CompletableDeferred<Unit>()

    /**
     * Completes when this seam is done with its [NwApi]: [close] has made its last call on the binding and
     * every collector has unwound, so [NwApi.bytesReceived] is free to collect and no late `stopListening`
     * can land on whoever uses the binding next.
     *
     * Stronger than `state` reading `Torn`, which is published first, while all of that is still to come.
     * It is what makes a seam on one binding safely followed by another (#3031). Never completes on a seam
     * nobody closes.
     */
    internal val tornDown: Deferred<Unit> get() = _tornDown

    /**
     * The parent of every start [startRole] has in progress, and what makes one after [close] impossible (#4374).
     * [latchTorn] cancels it with [scope]. [releaseTransport] then waits for it before it stops the roles, and a
     * child of a cancelled job never runs. Only starts go in here, because [close] can itself run on [scope].
     */
    private val roleStarts = SupervisorJob(scope.coroutineContext.job)

    // Stamped onto every delivered Swatch; incremented from the single bytes loop but atomic for safety.
    private val seq = atomic(0L)

    private val closedMessage get() = "NwSeam for ${selfId.value} is closed"

    // The seam's seven coroutines are started by the `init` block at the BOTTOM of this class, not from
    // property initialisers here. See that block for why — it is a correctness constraint (#2462), not
    // a style choice.

    // ── loop 1: connectionOpened ────────────────────────────────────────────────

    private suspend fun connectionOpenedLoop() {
        api.connectionOpened.collect { event ->
            if (closed.value) {
                log.debug { "nw.seam.opened.ignored connId=${event.connectionId.value} self=${selfId.value} (seam closed)" }
                return@collect
            }
            val connId = event.connectionId
            // Get-or-create the ConnState (minting its nonce once) and learn the dialled endpoint, in one
            // critical section; the identity frame goes out OUTSIDE the lock.
            val (cs, created) = openConn(connId, event.endpoint) ?: run {
                log.debug { "nw.seam.opened.after-close connId=${connId.value} self=${selfId.value} dialled=${event.endpoint?.id} (removed conn)" }
                return@collect
            }
            // #1509/#1522 lost-wakeup guard: a [NwConnState] observed for this connId BEFORE it entered
            // `conns` was skipped (PathLost arm-skipped, Closed filtered), and connectionStates is
            // latest-value STATE that will not re-emit an unchanged value. Now that `conns` has caught up,
            // re-reconcile the LATEST map so a pending path loss is armed (else the #1478 zombie returns: no
            // `connectionClosed` ever fires for a path-lost connection) AND a conn that closed before we
            // tracked it is torn on registration. reconcileStates re-reads the freshest state under the lock
            // (#1566) — we no longer capture `connectionStates.value` here on the caller's thread, where it
            // could go stale before the locked reconcile ran.
            if (created) reconcileStates()
            log.debug { "nw.seam.opened connId=${connId.value} self=${selfId.value} → NwHello, unless it has been sent" }
            // Not if the bytes loop has it, and no wait for that: this loop has other links to open.
            cs.order.offerHello { writeHello(connId, cs) }
        }
    }

    /**
     * Start [connId]'s writer, whose first write is our hello, and return once the transport has taken that or
     * the link has gone. [NwLinkOrder] picks the one caller.
     *
     * `UNDISPATCHED`, so that the hello is offered to the transport before anything else can happen to the link.
     */
    private suspend fun writeHello(connId: NwConnectionId, cs: ConnState) {
        val settled = CompletableDeferred<Unit>()
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                writeLoop(connId, cs, settled)
            } finally {
                cs.written.complete(Unit)
            }
        }
        settled.await()
    }

    // ── each link's writer (#4368) ──────────────────────────────────────────────

    /**
     * Write everything this seam ever writes on [connId]: the hello, then what [ConnState.outbox] holds, in
     * order, then the goodbye if the link is retired. It is the only caller of [NwApi.send] on the link, and it
     * ends with the link.
     */
    private suspend fun writeLoop(connId: NwConnectionId, cs: ConnState, helloSettled: CompletableDeferred<Unit>) {
        try {
            // A refusal means the link is dead, and its teardown signals remove it, so it costs nothing here. If
            // none come, the first frame is refused too, and that does.
            handOver(connId, cs, encodeFrame(NwWire.encodeHello(ourHello(cs)), maxFrameBytes), evictIfRefused = false)
        } finally {
            helloSettled.complete(Unit)
        }
        while (true) {
            when (val work = lock.withLock { takeWorkLocked(cs) }) {
                null -> cs.outbox.awaitWork()
                NwOutbox.Work.End -> return
                is NwOutbox.Work.Barrier -> work.reached.complete(true)
                is NwOutbox.Work.Frame -> cs.order.send(onGoodbyeDue = { goodbyeIsDue(cs) }) { writeFrame(connId, cs, work.bytes) }
                is NwOutbox.Work.Echo -> handOver(connId, cs, encodeFrame(NwWire.encodeEcho(work.drops), maxFrameBytes))
                NwOutbox.Work.Goodbye -> {
                    writeGoodbye(connId, cs)
                    return
                }
            }
        }
    }

    /**
     * Our hello on a link, with the count as it is now and not as it was when the link opened: a peer may have been
     * dropped in between. The link's rank is made from this same hello, so both ends rank it by the same two.
     */
    private fun ourHello(cs: ConnState): NwHello =
        lock.withLock { NwHello(selfId, cs.nonce, drops).also { cs.ourHello = it } }

    /** Taking a frame and counting it on the link are one step, so the link cannot be retired between them. */
    private fun takeWorkLocked(cs: ConnState): NwOutbox.Work? = cs.outbox.next().also {
        if (it is NwOutbox.Work.Frame) {
            cs.order.beginSend()
            cs.outboundFrames += 1
        }
    }

    private fun goodbyeIsDue(cs: ConnState): Unit = lockedThenWake { cs.outbox.oweGoodbye(it) }

    private suspend fun writeFrame(connId: NwConnectionId, cs: ConnState, frame: ByteArray) {
        for (from in frame.indices step MAX_WRITE_BYTES) {
            val to = minOf(from + MAX_WRITE_BYTES, frame.size)
            when (lockedThenWake { cs.outbox.startPiece(last = to == frame.size, it) }) {
                NwOutbox.Piece.Go -> Unit
                NwOutbox.Piece.LinkGone -> return
                NwOutbox.Piece.CutOff -> return letGoOverdue(connId, cs)
            }
            val piece = if (from == 0 && to == frame.size) frame else frame.copyOfRange(from, to)
            if (!handOver(connId, cs, piece)) return
        }
        lockedThenWake { cs.outbox.finished(it) }
    }

    /** Write our goodbye, and close the link if the far end's crossed it. */
    private suspend fun writeGoodbye(connId: NwConnectionId, cs: ConnState) {
        if (!handOver(connId, cs, encodeFrame(NwWire.encodeGoodbye(), maxFrameBytes))) {
            log.info {
                "nw.seam.drain.goodbye-refused connId=${connId.value} self=${selfId.value} peer=${cs.resolvedPeerId?.value} " +
                    "→ the link has been let go, and its drain with it (#2425)"
            }
            return
        }
        lockedThenWake { cs.outbox.finished(it) }
        if (cs.order.goodbyeWritten()) endDrain(connId, DrainOutcome.Goodbye)
    }

    /**
     * Hand [bytes] to the transport and wait until it has taken them. `false` if it refused them, or took nothing
     * for [stallBound] ([unlessStalled]). Either way the link has then been let go, unless [evictIfRefused] says otherwise.
     *
     * `ensureActive`, not a rethrow by type: a cancellation the binding minted is one refused write, and
     * rethrowing it would end this writer and leave the link up with nobody to write on it.
     */
    private suspend fun handOver(connId: NwConnectionId, cs: ConnState, bytes: ByteArray, evictIfRefused: Boolean = true): Boolean {
        var unbroken = false
        val taken = try {
            unlessStalled(connId, onStall = { unbroken = it }) {
                api.send(connId, bytes)
                true
            }
        } catch (refusal: Exception) {
            currentCoroutineContext().ensureActive()
            log.info { "nw.seam.send-failed connId=${connId.value} self=${selfId.value} peer=${cs.resolvedPeerId?.value} evict=$evictIfRefused: ${refusal.message}" }
            if (evictIfRefused) hangUpAndEvict(connId)
            return false
        }
        if (taken == null) letGoStalled(connId, cs, unbroken)
        return taken != null
    }

    /**
     * What [progress] returns, or `null` if [connId] has stalled first: it has had a working path for [stallBound] in
     * all, and nothing came of it.
     *
     * While the path is lost the clock stands still, and goes on from there when it is back. A link on a lost path has
     * its own timer, [wovenPathGrace], which may be longer. But that one starts again at each recovery, so if this one
     * did too, a path that goes in and out would keep a dead link for ever.
     *
     * [onStall] hears whether the path was up for all of that time, without a break. If not, the peer may be reading
     * well enough: an outage is often noticed late, and a transport takes a while to get going again after one.
     */
    private suspend fun <T : Any> unlessStalled(
        connId: NwConnectionId,
        onStall: (unbroken: Boolean) -> Unit = {},
        progress: suspend () -> T,
    ): T? = coroutineScope {
        val stalled = CompletableDeferred<Unit>()
        val moving = async(start = CoroutineStart.UNDISPATCHED) { progress() }
        if (moving.isCompleted) return@coroutineScope moving.await()
        val watch = launch {
            var left = stallBound
            api.connectionStates.map { it[connId] == NwConnState.PathLost }.distinctUntilChanged().collectLatest { lost ->
                if (lost) return@collectLatest
                val unbroken = left == stallBound
                val since = nowMillis()
                try {
                    delay(left)
                } finally {
                    left = (left - (nowMillis() - since).milliseconds).coerceAtLeast(Duration.ZERO)
                }
                onStall(unbroken)
                stalled.complete(Unit)
                moving.cancel()
            }
        }
        try {
            moving.await()
        } catch (ended: CancellationException) {
            if (!stalled.isCompleted) throw ended
            currentCoroutineContext().ensureActive()
            null
        } finally {
            watch.cancel()
        }
    }

    /**
     * [connId]'s far end has taken nothing for [stallBound], so let the link go. If it is the peer's live link,
     * the peer is refused for a while too, or it would be back within a redial, to stall again. The exception is a
     * first stall whose path was not [unbroken].
     *
     * The refusal is in place before the disconnect, because the close that causes can evict the peer first. The
     * disconnect comes before the eviction because the link is still up in the binding: cancelling the write alone
     * leaves its bytes in Network.framework, and the socket open.
     */
    private suspend fun letGoStalled(connId: NwConnectionId, cs: ConnState, unbroken: Boolean) {
        val refusedFor = lockedThenWake { wakes ->
            cs.resolvedPeerId?.takeIf { registry[it]?.connId == connId }?.let { recordStallLocked(it, unbroken, wakes) }
        }
        val queued = lock.withLock { cs.outbox.queuedBytes }
        log.warn {
            "nw.seam.stalled connId=${connId.value} self=${selfId.value} peer=${cs.resolvedPeerId?.value} " +
                "dialled=${cs.endpoint?.id ?: INBOUND_LINK} queued=${queued}B " +
                "state=${state.value} peers=${peers.value.map { it.value }} " +
                "→ it took nothing for $stallBound with a working path: disconnect + evict, and refuse the peer for " +
                "${when (refusedFor) {
                    null -> "no time (not its live link)"
                    Duration.ZERO -> "no time (its path was out for part of that, and this is the first)"
                    else -> refusedFor
                }} (#4368)"
        }
        hangUpAndEvict(connId)
    }

    /**
     * End the wait of the link that replaced [connId] once it has lasted [replacementBound] (#4368). [cs] is cut off
     * part-way through its frame, and the link that waited sends that frame again, whole.
     *
     * The last piece of the frame is the one that cannot be sent again, so none is begun in the last [stallBound] of
     * the wait: it could still be going when the time is up. The link is cut off there and then instead.
     */
    private suspend fun limitHoldBack(connId: NwConnectionId, cs: ConnState) {
        val lastPieceBy = (replacementBound - stallBound).coerceAtLeast(Duration.ZERO)
        delay(lastPieceBy)
        lock.withLock { cs.outbox.barLastPiece() }
        delay(replacementBound - lastPieceBy)
        val cutOff = lockedThenWake { wakes ->
            // Forgetting the link cancels this timer, which is this coroutine, and the eviction is still to come.
            cs.holdBackTimer = null
            cs.outbox.cutOff(wakes)
        }
        if (cutOff) letGoOverdue(connId, cs)
    }

    /**
     * Disconnect a replaced link whose queue has just been cut off. Its peer has not stalled, and is on another link,
     * so it is not refused.
     */
    private suspend fun letGoOverdue(connId: NwConnectionId, cs: ConnState) {
        log.warn {
            "nw.seam.drain.overdue connId=${connId.value} self=${selfId.value} peer=${cs.resolvedPeerId?.value} " +
                "state=${state.value} peers=${peers.value.map { it.value }} " +
                "→ it was replaced, and its unfinished frame would have held back the new link for more than " +
                "$replacementBound: disconnect, and send that frame again on the new link (#4368)"
        }
        hangUpAndEvict(connId)
    }

    /**
     * [disconnectAndEvictConn] for a writer. A cancellation the binding mints must not end the writer here, since
     * the eviction still has to follow and nothing else would do it.
     */
    private suspend fun hangUpAndEvict(connId: NwConnectionId) {
        try {
            api.disconnect(connId)
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            log.debug { "nw.seam.writer.disconnect-failed connId=${connId.value}: ${failure.message}" }
        }
        removeByConn(connId)
    }

    /** Refuse every link to [peer] for a back-off, and return how long that is ([Stall.backOff]). **Called under [lock].** */
    private fun recordStallLocked(peer: PeerId, unbroken: Boolean, wakes: Wakeups): Duration {
        val before = stalls.remove(peer)
        val backOff = when {
            before == null -> if (unbroken) stallBound else Duration.ZERO
            else -> (before.backOff * 2).coerceIn(stallBound, maxOf(MAX_STALL_BACK_OFF, stallBound))
        }
        val timer = scope.launch(start = CoroutineStart.LAZY) {
            delay(backOff)
            lock.withLock {
                stalls[peer]?.refusing = false
                refreshSettledLocked()
            }
            if (backOff > Duration.ZERO) log.info { "nw.seam.stall.over peer=${peer.value} self=${selfId.value} → it may come back" }
            delay(MAX_STALL_BACK_OFF)
            lock.withLock { stalls.remove(peer) }
        }
        stalls[peer] = Stall(backOff, timer)
        wakes += {
            before?.timer?.cancel()
            timer.start()
        }
        return backOff
    }

    /** Run [block] under [lock], then wake whoever it decided to, with [lock] free. */
    private inline fun <T> lockedThenWake(block: (Wakeups) -> T): T {
        val wakes = Wakeups()
        val result = lock.withLock { block(wakes) }
        wakes.run()
        return result
    }

    /**
     * [connId] is dead: take it out of [conns], end its queue, and drop whatever still arrives on it (#1528).
     * A frame that a replaced link takes down with it is reported, unless this seam is closing.
     */
    private fun forgetConnLocked(connId: NwConnectionId, wakes: Wakeups, reached: PeerId? = null): ConnState? {
        val cs = conns.remove(connId)
        losses.settled(connId)
        tombstoneLocked(connId, reached = reached ?: cs?.resolvedPeerId)
        cs?.outbox?.end(wakes)?.takeUnless { closed.value }?.let { dropped ->
            wakes += {
                log.warn {
                    "nw.seam.frame-dropped connId=${connId.value} self=${selfId.value} peer=${cs.resolvedPeerId?.value} " +
                        "frames=1 bytes=${dropped.bytes} may-have-arrived=${dropped.mayHaveArrived} " +
                        "→ this link had been replaced, and went before the frame was known to be out. It is not sent " +
                        "again: ${if (dropped.mayHaveArrived) "all of it may have arrived" else "the link that replaced this one has gone too"} (#4368)"
                }
            }
        }
        cs?.holdBackTimer?.let { timer -> wakes += { timer.cancel() } }
        return cs
    }

    // ── loop 2: bytesReceived — demux + inline handshake ────────────────────────

    /**
     * Launched through [pumpIn], `UNDISPATCHED` so it holds the byte stream before this constructor returns.
     *
     * A pump because a throw out of a bare `launch { collect }` reaches the seam scope's handler, of which
     * there is usually none, and Kotlin/Native then aborts the process. That is what a second collector on
     * `RealNwApi` did (#3031): [NwLoom] no longer builds one, but two looms over one [NwApi] still can.
     */
    private fun bytesReceivedLoop(): Job = api.bytesReceived.pumpIn(
        scope = scope,
        onFailure = ::onBytesPumpFailure,
        name = "nw-seam-bytes[${selfId.value}]",
        start = CoroutineStart.UNDISPATCHED,
    ) { event -> receiveChunk(event) }

    /**
     * What a failure of [bytesReceivedLoop] costs: the seam, either way.
     *
     * The stream's own failure costs it its hearing for good. An item's failure means [receiveChunk] could not
     * even evict the link it failed on, so that link may be live with its framer out of step, and carrying on
     * would read the next chunk's bytes as a length prefix. A seam that is deaf or misparsing and not `Torn` is
     * the one state nothing above it can see, so it tears, carrying the cause ([tearCarrying]).
     *
     * The tear sits in a `finally` because [pumpIn] reads a throw from here as `CONTINUE`: a logger that throws
     * must not be what keeps a broken pump running.
     */
    private fun onBytesPumpFailure(failure: PumpFailure, cause: Throwable): PumpVerdict {
        try {
            when (failure) {
                PumpFailure.ITEM ->
                    log.error(cause) { "nw.seam.bytes.item-failed self=${selfId.value} peers=${peers.value.map { it.value }} → tearing" }
                PumpFailure.UPSTREAM ->
                    log.error(cause) { "nw.seam.bytes.stream-failed self=${selfId.value} peers=${peers.value.map { it.value }} → tearing" }
            }
        } finally {
            tearCarrying(cause)
        }
        return PumpVerdict.STOP
    }

    /** Closes this seam from one of its own pumps, whose [cause] leaves it unable to hear or to deliver. */
    private fun tearCarrying(cause: Throwable) {
        // `close` cancels `scope`, which is what this coroutine runs on, and has work to do after that.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            withContext(NonCancellable) {
                try {
                    close(CloseReason.Error(cause))
                } catch (closeFailure: Throwable) {
                    log.debug { "nw.seam.tear-failed self=${selfId.value}: $closeFailure" }
                }
            }
        }
    }

    /**
     * One chunk off the shared byte stream, and the rule that a chunk that fails costs its link.
     *
     * The stream is ordered and framed, so there is no skipping a chunk: one that never reached the framer
     * leaves the next one's bytes to be read as a length prefix, and a throw between two frames of a chunk
     * leaves a hole nobody downstream can see. So anything thrown past `connId` evicts through the #1528
     * backstop and the redial heals it. `ensureActive`, not a rethrow by type: a binding is consumer-authored,
     * and a cancellation it minted is this chunk's failure rather than this seam being closed.
     *
     * An [Error] is not caught: [pumpIn] lets one end the process, and evicting a link would only delay that.
     * What the eviction itself throws goes on to [onBytesPumpFailure].
     */
    private suspend fun receiveChunk(event: NwBytesReceived) {
        if (closed.value) return
        val connId = event.connectionId
        try {
            demuxChunk(connId, event.bytes)
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            log.error(failure) { "nw.seam.bytes.chunk-failed connId=${connId.value} self=${selfId.value} → the link goes, its redial heals it" }
            evictCorruptConn(connId, "chunk failed: $failure")
        }
    }

    private suspend fun demuxChunk(connId: NwConnectionId, bytes: ByteArray) {
        // Snapshot (get-or-create, minting its nonce once) the ConnState under the lock; decode OUTSIDE it.
        // A frame for a TOMBSTONED (recently-removed) connId is DROPPED — not resurrected (#1528).
        val (cs, created) = getOrCreateConn(connId) ?: run {
            log.debug { "nw.seam.bytes.dropped-tombstoned connId=${connId.value} self=${selfId.value} (removed conn)" }
            return
        }
        // Same #1509/#1522 lost-wakeup guard as connectionOpenedLoop: if bytes are the first thing that
        // puts this connId into `conns`, re-reconcile the latest connectionStates so a pending path loss
        // is not stranded and a conn that closed before we tracked it is torn on registration. The read
        // happens under the lock inside reconcileStates (#1566), not on this caller's thread.
        if (created) reconcileStates()
        // The framer is single-reader (only this loop touches it), so decoding outside the lock is safe.
        // #1528 finding 1: NwFramer.decode throws FrameTooLargeException on a bad 4-byte length prefix
        // (negative or > maxFrameSize). Guard it so a corrupt/hostile chunk on ANY live conn routes through
        // the SAME corrupt-inbound backstop instead of escaping the collector and killing the receive loop.
        // A real structured-concurrency cancel is always re-thrown, never swallowed.
        val frames = try {
            cs.framer.decode(bytes)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            evictCorruptConn(connId, "framer decode failed: ${e.message}")
            return
        }
        cs.heard.value = cs.heard.value.let { Heard(it.chunks + 1, it.frames + frames.size, cs.framer.isMidFrame) }
        for (frame in frames) {
            processFrame(connId, cs, frame)
        }
    }

    // ── delivery drain: single reader decoupling receive from spool backpressure (#1415) ─────────

    /**
     * The single dedicated reader draining [deliveryStage] into the [spool]. Moving the (SUSPEND-under-
     * [DeliveryPolicy.Reliable]) [Spool.deliver] here is what keeps a slow local consumer from wedging the
     * shared [bytesReceivedLoop] (#1415): a full spool suspends THIS loop, not the demux loop, so other
     * connections' reads — including newly-arriving peers' identity handshakes — keep flowing. FIFO is
     * preserved: [bytesReceivedLoop] stamps each [Swatch]'s sequence in arrival order and enqueues it in that
     * order, and this reader delivers in the same order. Cancelled with [scope] at teardown like every other
     * loop; a [Spool.deliver] suspended on a full-and-closing spool unwinds on cancellation (or the spool's
     * own [Spool.deliver] drop when [Spool.close] races it).
     */
    private fun deliveryDrainLoop(): Job = deliveryStage.receiveAsFlow().pumpIn(
        scope = scope,
        onFailure = ::onDeliveryFailure,
        name = "nw-seam-delivery[${selfId.value}]",
        start = CoroutineStart.UNDISPATCHED,
    ) { swatch -> spool.deliver(swatch) }

    /**
     * What a refused delivery costs: the seam (#2817). Under `Overflow.FAIL` a full [spool] refuses the frame, and
     * going on past it would leave a hole in [incoming] that nothing reports. So the seam tears with the refusal as
     * its cause, as a seam over one link does. What the [spool] already held can still be read.
     */
    private fun onDeliveryFailure(failure: PumpFailure, cause: Throwable): PumpVerdict {
        try {
            log.error(cause) { "nw.seam.delivery-failed half=$failure self=${selfId.value} peers=${peers.value.map { it.value }} → tearing" }
        } finally {
            tearCarrying(cause)
        }
        return PumpVerdict.STOP
    }

    /**
     * Get-or-create the [ConnState] for [connId] under [lock], returning it plus whether it was **newly
     * inserted** into [conns]. The creation flag drives the #1509 lost-wakeup guard: whenever a connId
     * first enters [conns], its owning loop re-reconciles the latest viability state so a `viable=false`
     * that arrived (and was arm-skipped) before the connection was tracked is not silently lost.
     *
     * Returns `null` when [connId] is not in [conns] but IS [tombstones]-marked (recently removed). Creating
     * a fresh [ConnState] for it would RESURRECT the evicted connection, and [bytesReceivedLoop] would misparse
     * its late/buffered DATA as a fresh [NwHello] (a phantom peer, or a decode throw that kills the loop)
     * (#1528). A genuinely-new connId — never seen AND never tombstoned — still creates one, preserving the
     * #1509 lost-wakeup reconcile where the bytes loop is the first to observe a new connection. Connection
     * ids are never reused, so an opened event for a tombstoned one is late, not a reopening (#4369).
     */
    private fun getOrCreateConn(connId: NwConnectionId): Pair<ConnState, Boolean>? = lock.withLock {
        val existing = conns[connId]
        when {
            existing != null -> existing to false
            connId in tombstones -> null // evicted conn — do not resurrect
            else -> ConnState(random.nextBytes(NONCE_BYTES), maxFrameBytes, maxQueuedBytes).also { conns[connId] = it } to true
        }
    }

    /**
     * [getOrCreateConn] for [connectionOpenedLoop], which also learns the [dialled] endpoint (`null` for an
     * inbound connection) in the same critical section (#1513).
     *
     * The bytes loop may have been here first, and then [resolveIdentity] had no endpoint to learn. So if
     * the connection has already resolved, or has resolved and gone, the endpoint is learned here (#4369).
     * Otherwise [settledEndpoints] would miss it, and the loom would go on dialling a peer it already has.
     */
    private fun openConn(connId: NwConnectionId, dialled: NwEndpoint?): Pair<ConnState, Boolean>? = lock.withLock {
        val opened = getOrCreateConn(connId)
        if (dialled != null) {
            opened?.first?.endpoint = dialled
            val reached = if (opened != null) opened.first.resolvedPeerId else tombstones[connId]
            if (reached != null) learnEndpointLocked(connId, reached, dialled)
        }
        opened
    }

    /** What identity resolution asks the caller to do OUTSIDE [lock] (#2425). */
    private sealed interface ResolveAction {
        /**
         * Disconnect [connId] outright, with no drain: the self-connection guard's link. There is no peer
         * whose frames could be in flight on it and nothing that could ever attribute them, so draining it
         * would only keep a socket alive that nobody can read.
         */
        data class Disconnect(val connId: NwConnectionId) : ResolveAction

        /**
         * [connId] lost the dedup and is now DRAINING toward [peer] (#2425): send its `GOODBYE`, arm its bound.
         * [lost] is for [OrderingHold.replace].
         */
        data class Drain(
            val connId: NwConnectionId,
            val peer: PeerId,
            val link: ConnState,
            val lost: List<NwConnectionId>,
        ) : ResolveAction
    }

    /** Outcome of classifying one frame under [lock]; the suspend action runs OUTSIDE the lock. */
    private sealed interface FrameOutcome {
        /**
         * A [NwFrameType.Data] frame on an already-resolved connection, attributed to [sender].
         *
         * The ordering hold may keep it back, for the tail of a link the sender used earlier (#2425).
         */
        data class Data(val sender: PeerId) : FrameOutcome

        /** Just-resolved identity: [action] (if any) is what the caller must do outside [lock]. */
        data class Resolved(val action: ResolveAction?) : FrameOutcome

        /**
         * A [NwFrameType.Goodbye] arrived — the remote has finished writing on this link (#2425).
         *
         * [draining] is true when this connection is one we are draining, which is the case the frame
         * exists for: it is FIFO behind every byte the remote wrote into the publish-then-swap window, so
         * its arrival is the in-band proof that the tail is complete. On any other link it is reported and
         * remembered, for the drain that is about to begin — see the arm in [processFrame].
         */
        data class Goodbye(val peer: PeerId?, val draining: Boolean) : FrameOutcome

        /**
         * A [NwFrameType.Echo]. If [forgotten], this seam's count was lower and has moved past it, to [now] (#4372).
         *
         * It never costs the link anything. One from a far end that has not said who it is comes from no build of ours,
         * and is passed over. A second one, or one on a link that is draining, says nothing that is not true of the first.
         */
        data class Echo(val peer: PeerId?, val said: NwDropCount, val forgotten: Boolean, val now: NwDropCount) : FrameOutcome

        /**
         * A [NwFrameType.Hello] on a connection that has ALREADY resolved (#2425 slice 1).
         *
         * Positionally this was indistinguishable from data, so a duplicate preamble was handed to the
         * CONSUMER as an application frame. It is a protocol violation by the remote and the connection
         * is refused. ([RealNwApi] has its own guard against re-arming a receive loop and double-sending
         * a hello, so this reports the remote's behaviour, not ours.)
         */
        data class HelloOnResolved(val resolved: PeerId, val claimed: PeerId) : FrameOutcome

        /**
         * A [NwFrameType.Data] before any hello (#2425 slice 1).
         *
         * Positionally this occupied the hello slot, so it was fed to `NwHello.decode` — which either
         * threw or, worse, parsed and registered a phantom peer. There is no identity to attribute it to,
         * so the connection is refused rather than the frame silently dropped: a peer that talks before
         * it identifies itself will keep doing so.
         */
        data class DataBeforeHello(val payloadBytes: Int) : FrameOutcome

        /**
         * The connection is no longer the live one when classified (#1528 finding 2): [getOrCreateConn]
         * and [processFrame] are two lock acquisitions, so a removal path can tombstone/replace the connId
         * between them. Resolving identity on a dead conn would register `registry[peer] = Winner(deadConnId)`
         * — an unevictable zombie. Detected under the lock (`conns[connId] !== cs` or the connId is tombstoned)
         * and the frame is simply DROPPED.
         */
        object Dropped : FrameOutcome
    }

    /**
     * Handle ONE decoded frame, classified by its **type byte** rather than by its position (#2425).
     *
     * The body's leading [NwFrameType] is decoded FIRST, outside the lock — it depends on nothing this
     * seam owns, and doing it here rather than under the lock also takes `NwHello.decode` off the shared
     * demux loop's critical section. A body this build cannot classify (unknown type, unknown wire
     * version, truncated) is refused by name through [evictCorruptConn]; the specific reason is the
     * point, because on a version break a generic "malformed frame" is the wrong diagnosis and the one
     * a reader would act on.
     *
     * The `resolvedPeerId` check and the [resolveIdentity] mutation then happen in the SAME critical
     * section, so [connectionClosedLoop] cannot interleave between them and re-register a peer on an
     * already-closed connection (the identity-resolution race). The suspend actions ([Spool.deliver],
     * [NwApi.disconnect]) run OUTSIDE the lock.
     */
    private suspend fun processFrame(connId: NwConnectionId, cs: ConnState, frame: ByteArray) {
        // #1528 part B: a body this build cannot read must NOT throw out of the collector and kill the
        // receive loop. Narrowly wrap ONLY the decode; a real structured-concurrency cancel is always
        // re-thrown, never swallowed.
        val wire = try {
            NwWire.decode(frame)
        } catch (e: CancellationException) {
            throw e
        } catch (e: NwWireFormatException) {
            // One line per refusal reason, each with its tag written as a LITERAL so the field-trail
            // guard can see the level it is emitted at. A `"$tag …"` interpolation reads identically to
            // a human and is invisible to that guard — which is how these lines would quietly drift to
            // DEBUG and vanish from a release capture (#2420).
            when (e) {
                is NwUnsupportedWireVersionException -> log.warn {
                    "nw.seam.wire.version-mismatch connId=${connId.value} self=${selfId.value} " +
                        "remote-version=${e.remoteVersion} local-version=${e.localVersion} " +
                        "→ disconnect + evict (loop preserved); the remote is on the other side of the " +
                        "#2425 wire flag day and the two cannot form a session"
                }
                // The offending byte is NOT repeated as a field: `e.code` is a signed `Byte`, so it would
                // render 0xFF as `-1` right beside the message's own `0xff`, and a reader would have to
                // work out which of the two to believe.
                is NwUnknownFrameTypeException -> log.warn {
                    "nw.seam.wire.unknown-type connId=${connId.value} self=${selfId.value} : ${e.message} " +
                        "→ disconnect + evict (loop preserved)"
                }
                is NwTruncatedFrameException -> log.warn {
                    "nw.seam.wire.truncated connId=${connId.value} self=${selfId.value} " +
                        "frame-bytes=${frame.size} : ${e.message} → disconnect + evict (loop preserved)"
                }
            }
            disconnectAndEvictConn(connId)
            return
        } catch (e: Exception) {
            evictCorruptConn(connId, "body decode failed: ${e.message}")
            return
        }
        // Resolving publishes the link, and the app may write to it at once, so our own hello goes out first
        // (#4369). At most this waits for one write; the lock below then re-checks that the link is still here.
        if (wire is NwWireFrame.Hello) cs.order.helloFirst { writeHello(connId, cs) }
        val outcome = lockedThenWake { wakes ->
            val resolved = cs.resolvedPeerId
            // #1528 finding 2: getOrCreateConn and this classify are two lock acquisitions, so a
            // removal path can tombstone/replace [connId] between them. Resolving identity on a dead conn
            // would register registry[peer] = Winner(deadConnId) — an unevictable zombie. If this cs is no
            // longer the live one (replaced) or its connId was tombstoned, DROP the frame.
            if (conns[connId] !== cs || connId in tombstones) {
                FrameOutcome.Dropped
            } else {
                when (wire) {
                    is NwWireFrame.Hello -> if (resolved != null) {
                        FrameOutcome.HelloOnResolved(resolved = resolved, claimed = wire.hello.peerId)
                    } else {
                        // #2420: [resolveIdentity] is the ONLY thing on this path that writes `registry`
                        // or `conns`, so the audit belongs HERE and not after the `when`. Hoisted from
                        // there because the outer position also ran it on `Data` — i.e. on every data
                        // frame on every connection, inside the shared demux loop's critical section, on
                        // an arm that mutates two counters and is structurally unable to break the
                        // invariant. This is a byte-moving library; that loop is the one thing #1415 says
                        // must not be made expensive. Nothing is lost: a binding that goes stale anywhere
                        // else is still caught at `closed`/`removeByConn`, or by the watchdog within one
                        // probe.
                        FrameOutcome.Resolved(resolveIdentity(connId, cs, wire.hello, wakes))
                            .also { auditRegistryLocked("classify") }
                    }

                    NwWireFrame.Data -> if (resolved == null) {
                        FrameOutcome.DataBeforeHello(payloadBytes = frame.size - NwWire.TYPE_BYTES)
                    } else {
                        // #2420: the wedge watchdog's input. Counted HERE — under the same lock that
                        // classifies the frame — so it is exactly "frames attributed to a peer", and so it
                        // can never race the sweep that reads it.
                        cs.inboundFrames += 1
                        // An arrival ends a reported silence episode, so the link becomes reportable again
                        // and the (parked) watchdog has to be told. Only on the transition — a chatty link
                        // must not wake it on every frame.
                        if (cs.silenceReported) {
                            cs.silenceReported = false
                            wakeWatchdogLocked()
                        }
                        // #2425: count what the drain actually SAVED, so the report is a quantity rather
                        // than a claim that a mechanism ran.
                        draining[connId]?.let { it.drainedFrames += 1 }
                        FrameOutcome.Data(resolved)
                    }

                    NwWireFrame.Goodbye -> FrameOutcome.Goodbye(resolved, draining = connId in draining)

                    is NwWireFrame.Echo -> {
                        val forgotten = resolved != null && wire.drops > drops
                        if (forgotten) drops = wire.drops.next()
                        FrameOutcome.Echo(resolved, said = wire.drops, forgotten, now = drops)
                    }
                }
            }
        }
        when (outcome) {
            // Data frame — hand OFF to the bounded staging channel (#1415), never call the SUSPEND-under-
            // Reliable Spool.deliver inline here: that would wedge this shared demux loop (and every other
            // connection's handshake) whenever THIS sender's consumer is slow. The single deliveryDrainLoop
            // owns Spool.deliver. Sequence is stamped in arrival order here, so FIFO is preserved across the
            // stage. Runs OUTSIDE the lock; deliveryStage.send only suspends when the (bounded) stage is full.
            //
            // `dropFirst` strips the type byte as a ZERO-COPY view (the pattern `Swatch` documents for
            // framing layers) — the alternative, materialising the body in NwWire.decode, would copy every
            // received payload a second time on this loop.
            is FrameOutcome.Data -> stageInboundData(outcome.sender, frame, connId)
            // Whatever the resolution decided, acted on OUTSIDE the lock.
            is FrameOutcome.Resolved -> when (val action = outcome.action) {
                null -> Unit
                // A self-connection: disconnect it outright. Its ConnState was just removed from `conns`
                // in resolveIdentity; cancel any grace timer armed for it too, for symmetry with
                // connectionClosedLoop/removeByConn. Normally the loser's own connectionClosed would
                // cancel it; doing it here means a dropped close can't leave a stray timer that later
                // fires a no-op disconnect/eviction against a connId the seam no longer tracks.
                is ResolveAction.Disconnect -> {
                    val graceJob = lock.withLock { graceJobs.remove(action.connId) }
                    graceJob?.cancel()
                    runCatchingCancellable { api.disconnect(action.connId) }
                        .onFailure { log.debug { "nw.dedup disconnect failed connId=${action.connId.value}" } }
                }
                // The dedup loser: drained, not cancelled (#2425).
                is ResolveAction.Drain -> startDrain(action)
            }
            // The remote has finished writing on this link (#2425).
            is FrameOutcome.Goodbye -> if (cs.order.theirGoodbye()) {
                endDrain(connId, DrainOutcome.Goodbye)
            } else if (outcome.draining) {
                // Our own goodbye is still to come, behind a send in flight, and the far end closes the link
                // when it reads that (#4369). Its tail is in now, though, so its frames on the live link go free.
                val released = outcome.peer?.let { releaseOrderingHold(it, drained = connId) }
                log.debug {
                    "nw.seam.drain.send-in-flight connId=${connId.value} self=${selfId.value} hold-released=$released " +
                        "→ the far end closes the link once our last send is through"
                }
            } else {
                // A goodbye on a link we are NOT draining. Both ends dedup onto the same link, so this is
                // the remote having deduped before us: our own second hello has not arrived yet, so from
                // here this link is still the live one. No action beyond remembering it — rebinding on the remote's
                // say-so would mean acting on a decision we cannot yet verify, and the remote keeps READING
                // this link for its whole drain, so writes we make in the interval still land. Our own
                // dedup runs when the second hello arrives, milliseconds later, and reaches the same
                // verdict by construction. INFO because it is bounded (at most one per connection) and it
                // is the one line that would explain a formation where the two ends' dedups disagreed.
                log.info {
                    "nw.seam.drain.goodbye-unmatched connId=${connId.value} self=${selfId.value} " +
                        "peer=${outcome.peer?.value} state=${state.value} " +
                        "→ the remote is draining this link and this seam has not deduped it yet (#2425)"
                }
            }
            // The next hello says the higher count. The link this came on keeps the rank its two hellos gave it: the far
            // end ranks it by those too, and correcting one end alone would have the two choose differently.
            is FrameOutcome.Echo -> if (outcome.forgotten) {
                log.info {
                    "nw.seam.count.forgotten connId=${connId.value} self=${selfId.value} peer=${outcome.peer?.value} said=${outcome.said} " +
                        "now=${outcome.now} → this seam has started again since it last said its count (#4372)"
                }
            } else {
                log.debug { "nw.seam.count.known connId=${connId.value} self=${selfId.value} peer=${outcome.peer?.value} said=${outcome.said} now=${outcome.now}" }
            }
            // A frame whose TYPE contradicts the connection's state. Both arms log a LITERAL tag for the
            // same reason the decode-failure arms above do.
            is FrameOutcome.HelloOnResolved -> {
                log.warn {
                    "nw.seam.wire.hello-on-resolved connId=${connId.value} self=${selfId.value} " +
                        "resolved=${outcome.resolved.value} claimed=${outcome.claimed.value} " +
                        "→ disconnect + evict (loop preserved); a settled link must never carry a second " +
                        "identity preamble, and positional classification used to hand these bytes to the " +
                        "consumer as an application frame (#2425)"
                }
                disconnectAndEvictConn(connId)
            }
            is FrameOutcome.DataBeforeHello -> {
                log.warn {
                    "nw.seam.wire.data-before-hello connId=${connId.value} self=${selfId.value} " +
                        "payload-bytes=${outcome.payloadBytes} → disconnect + evict (loop preserved); " +
                        "there is no identity to attribute it to (#2425)"
                }
                disconnectAndEvictConn(connId)
            }
            // Stale/dead conn at classify time (#1528 finding 2) — nothing to do; the frame is dropped.
            is FrameOutcome.Dropped ->
                log.debug { "nw.seam.classify.dropped-stale connId=${connId.value} self=${selfId.value} (conn removed/tombstoned before classify)" }
        }
    }

    /**
     * Backstop for an inbound on [connId] this seam cannot parse at all (#1528): [NwFramer.decode] threw
     * on a bad length prefix (in [bytesReceivedLoop]), or a body decode failed for a reason
     * [NwWireFormatException] does not name.
     *
     * Reports the condition, then hands off to [disconnectAndEvictConn]. The typed-wire refusals in
     * [processFrame] log their own line and call that directly, so each refusal reason reaches a field
     * capture under its own greppable tag — see the comment there for why the tag must be a literal.
     */
    private suspend fun evictCorruptConn(connId: NwConnectionId, reason: String) {
        log.warn { "nw.seam.corrupt-inbound connId=${connId.value} self=${selfId.value}: $reason → disconnect + evict (loop preserved)" }
        disconnectAndEvictConn(connId)
    }

    /**
     * The MECHANISM behind every refusal, separated from the reporting so each caller owns its own log
     * line: best-effort disconnect the connection OUTSIDE the lock, then drive the local eviction via
     * [removeByConn] — which removes it from [conns], records a [tombstoneLocked], and evicts its peer if
     * it was the live link (so a refused frame on a *resolved* conn doesn't strand a zombie in
     * [registry]). A single refused frame can therefore never kill the receive loop. Suspends only
     * OUTSIDE the lock, preserving the no-suspend-under-lock rule.
     */
    private suspend fun disconnectAndEvictConn(connId: NwConnectionId) {
        runCatchingCancellable { api.disconnect(connId) }
            .onFailure { log.debug { "nw.seam.refused.disconnect-failed connId=${connId.value}: ${it.message}" } }
        removeByConn(connId)
    }

    /**
     * Resolve [connId]'s identity to the peer [theirs] names, under [lock]. Returns the [ResolveAction] the caller must
     * perform outside the lock, or `null`. Adds the peer + flips Weaving→Woven when this is the first
     * connection to that peer; on a duplicate, keeps the link with the greater [NwLinkRank] — the peer set is
     * unchanged either way.
     * Direction-free: both ends see the same two hellos and pick the same survivor with no coordination.
     *
     * Since #2425 **both** duplicate arms return [ResolveAction.Drain] rather than dropping the loser:
     * the losing link stays in [conns], stays resolved, and is disposed of only at drain-end. Only the
     * self-connection guard still returns [ResolveAction.Disconnect].
     */
    private fun resolveIdentity(
        connId: NwConnectionId,
        cs: ConnState,
        theirs: NwHello,
        wakes: Wakeups,
    ): ResolveAction? {
        val remoteId = theirs.peerId
        // Self-connection guard (#1466). A peer's own advertisement appears in its own browse results
        // (real mDNS returns it, #1485), so `NwLoom` can dial it — a connection whose remote resolves to
        // `selfId`. Historically the election mesh made this routine, because every peer advertised the
        // SAME `Rendezvous.New` service name; ADR-005 (#2416) gives each peer its own instance name, so
        // the pre-dial filter now catches self even before TXT resolves and this guard is the backstop
        // rather than the workhorse. It still fires where the loom's `selfId` and the advertiser's TXT id
        // diverge (an older JVM bridge build, whose dylib published its own UUID). It must NEVER be registered:
        // registering self puts `selfId` in `registry`, and when that connection later fails,
        // `connectionClosedLoop` evicts its peer — self — dropping this peer from its own roster
        // (`peers → {theOtherPeer}`, `state` stays `Woven`, no `Torn`), which silently wedges every
        // consumer keying on `peers`/`host`/`Torn`. Leave `resolvedPeerId` null, drop the ConnState, and
        // return the connId so the caller disconnects the self-link (its later close is then a no-op).
        if (remoteId == selfId) {
            val dialled = cs.endpoint
            val settledAsSelf = dialled != null && learnEndpointLocked(connId, remoteId, dialled)
            forgetConnLocked(connId, wakes, reached = selfId)
            log.info {
                "nw.seam.self-connection connId=${connId.value} self=${selfId.value} " +
                    "dialled=${dialled?.id} resolved=${dialled?.identityResolved} settled-as-self=$settledAsSelf " +
                    "→ dropped (dialed own endpoint)"
            }
            return ResolveAction.Disconnect(connId)
        }
        // A peer that has started again has forgotten its count, and is told on every link but the two refused below.
        // Those are disconnected with nothing more written. We have just dropped such a peer, so it has no older link
        // here to lose to, and it hears the count on the next link (#4372).
        val forgotten = countsRead.read(remoteId, theirs.drops)
        // A peer let go for a stall is back before its back-off is over (#4368). It is not published, and its
        // endpoint counts as settled until then, so that our own redial waits too.
        if (stalls[remoteId]?.refusing == true) {
            cs.endpoint?.let { learnEndpointLocked(connId, remoteId, it) }
            forgetConnLocked(connId, wakes, reached = remoteId)
            log.info { "nw.seam.stall.refused connId=${connId.value} self=${selfId.value} peer=${remoteId.value} → dropped: its back-off is not over" }
            return ResolveAction.Disconnect(connId)
        }
        // This link was opened before we last dropped the peer (#4368). The far end may have retired it before that, and
        // still be waiting for its tail with frames of ours in hand, which are older than any we would now put on it.
        // So the peer is met on a new link. Nothing settles its endpoint here, and the disconnect tells the far end if
        // it lives on this link, so whichever of us can dial goes on dialling.
        if (losses.wasOpen(remoteId, connId)) {
            cs.endpoint?.let { learnEndpointLocked(connId, remoteId, it) }
            forgetConnLocked(connId, wakes, reached = remoteId)
            log.info { "nw.seam.stale.refused connId=${connId.value} self=${selfId.value} peer=${remoteId.value} → dropped: opened before the peer was last evicted" }
            return ResolveAction.Disconnect(connId)
        }
        cs.resolvedPeerId = remoteId
        losses.settled(connId)
        // Learn this peer's endpoint from ANY connection that carried one (winner OR dedup-loser), so the
        // peer's endpoint is known even when the surviving link is inbound (endpoint == null) — #1513.
        cs.endpoint?.let { learnEndpointLocked(connId, remoteId, it) }
        forgotten?.let { cs.outbox.echo(it, wakes) }
        val rank = NwLinkRank.of(checkNotNull(cs.ourHello) { "a link resolves only after our hello on it" }, theirs)
        val existing = registry[remoteId]
        cs.rank = rank
        if (existing == null) {
            registry[remoteId] = Winner(connId, cs, rank, nowMillis())
            addRemotePeer(remoteId) // refreshes settledEndpoints
            // INFO, and carrying the DIALLED endpoint next to the peer that answered. Every other verdict
            // on this path is already INFO (self-connection, closed, torn), so leaving the SUCCESS verdict
            // at debug meant a device capture recorded only bad news: "reached the wrong peer" and "reached
            // nobody" looked identical. `dialled=<inbound>` marks a link the far end opened — for those the
            // question does not arise, since we chose no target.
            log.info {
                "nw.seam.resolved.first connId=${connId.value} remote=${remoteId.value} self=${selfId.value} " +
                    "dialled=${cs.endpoint?.id ?: "<inbound>"} resolved=${cs.endpoint?.identityResolved} $rank"
            }
            return null
        }
        if (existing.connId == connId) {
            return null // idempotent; same connection re-resolving
        }
        // Duplicate link to remoteId. Keep the GREATER rank; DRAIN the loser (#2425).
        //
        // BOTH verdicts are INFO, and the level is the whole point (#2420). This pair records WHICH of the
        // two links to a peer each end kept, and the direction it kept it in — the only way to compare two
        // devices' accounts of one pair after the fact. At DEBUG they reach NEITHER log channel on a release
        // iPhone build: a field capture of a wedged session held 664 INFO / 7 WARN / 1 ERROR and **zero**
        // DEBUG records in a store that had not wrapped, so DEBUG was never captured rather than evicted —
        // which is why the #2425 investigation could not read them and had to be settled from the two phones'
        // Apple unified logs instead. (Those logs since established that the two ends' dedup AGREED and that
        // the surviving link carried traffic both ways throughout, so this pair is the RECORD of the decision,
        // not evidence of a disagreement.)
        return if (rank > existing.rank) {
            // THE PUBLISH-THEN-SWAP WINDOW (#2425). This arm is the one that MOVES a peer that the consumer
            // can already see: `resolved.first` published it on `existing.connId`, `peers` went `Woven`, and
            // the consumer was free to write to it — and now that link is being displaced. Measured on
            // hardware: ~10 ms wide, and 182 bytes were written into it, to a socket the far end had already
            // closed. Since #2425 the displaced link is DRAINED rather than cancelled, so those writes are
            // carried instead of destroyed; read its outbound count here, at the swap, because that count is
            // what makes the report a quantity rather than a hypothesis.
            val displaced = existing.cs
            // ONE reading of the clock, used for both the window that is closing and the one that is
            // opening — so the two cannot disagree by however long this critical section takes.
            val swappedAtMillis = nowMillis()
            val visibleForMillis = swappedAtMillis - existing.publishedAtMillis
            registry[remoteId] = Winner(connId, cs, rank, swappedAtMillis) // new winner; peer stays present
            if (displaced.outbox.moveTo(cs.outbox, wakes)) {
                val timer = scope.launch(start = CoroutineStart.LAZY) { limitHoldBack(existing.connId, displaced) }
                displaced.holdBackTimer = timer
                wakes += { timer.start() }
            }
            // The FOURTH wake site, and the one it is easiest to miss: this rebinds an EXISTING peer onto
            // a fresh ConnState whose `silenceReported` is false, so `watchdogPendingLocked` flips false →
            // true without going through [addRemotePeer] (the peer was already present) or the
            // [FrameOutcome.Data] arm (the frame that drove this resolve took the `resolved == null`
            // branch). Without it, a peer that had already been reported silent and parked the watchdog
            // gets a brand-new link that is NEVER watched — which is precisely the post-swap wedge this
            // whole class exists to make legible.
            wakeWatchdogLocked()
            // NOT removed from `conns` and NOT tombstoned (#2425): the displaced link keeps its ConnState so
            // its inbound frames stay attributed to this peer, and both obligations move to drain-end.
            draining[existing.connId] = Drain(
                peer = remoteId,
                arm = DrainArm.Replace,
                winner = connId,
                loserDialled = displaced.endpoint?.id ?: INBOUND_LINK,
                winnerDialled = cs.endpoint?.id ?: INBOUND_LINK,
                visibleForMillis = visibleForMillis,
                framesWritten = displaced.outboundFrames,
            )
            log.info {
                "nw.seam.dedup.replace remote=${remoteId.value} self=${selfId.value} " +
                    "winner=${connId.value}($rank, dialled=${cs.endpoint?.id ?: INBOUND_LINK}) " +
                    "loser=${existing.connId.value}(${existing.rank}) → drain loser"
            }
            ResolveAction.Drain(existing.connId, remoteId, displaced, losses.takeLostLinks(remoteId))
        } else {
            // The KEEP arm drains too (#2425). It looks like the harmless half — the peer was never
            // published on this link locally, so there is no local window — but both ends dedup onto the
            // SAME physical link, so this loser is the REMOTE's replace-arm loser, with its window frames in
            // flight toward us. Cancelling it here destroys exactly the bytes the remote's drain is trying
            // to hand over.
            draining[connId] = Drain(
                peer = remoteId,
                arm = DrainArm.Keep,
                winner = existing.connId,
                loserDialled = cs.endpoint?.id ?: INBOUND_LINK,
                winnerDialled = existing.cs.endpoint?.id ?: INBOUND_LINK,
                // The peer was never published here, so there is no local window to measure and nothing was
                // ever routed to this link. Zeroes are the honest reading, not placeholders.
                visibleForMillis = 0,
                framesWritten = 0,
            )
            log.info {
                "nw.seam.dedup.keep remote=${remoteId.value} self=${selfId.value} " +
                    "winner=${existing.connId.value}(${existing.rank}, " +
                    "dialled=${existing.cs.endpoint?.id ?: INBOUND_LINK}) " +
                    "loser=${connId.value}($rank) → drain loser"
            }
            ResolveAction.Drain(connId, remoteId, cs, losses.takeLostLinks(remoteId))
        }
    }

    /**
     * Record that the dial of [dialled] on [connId] reached [remoteId], which may be [selfId]. Returns whether
     * the endpoint may be settled for whoever it reached. Called under [lock], from [resolveIdentity], or from
     * [openConn] when the opened event that carries the endpoint is handled after the connection resolved.
     */
    private fun learnEndpointLocked(connId: NwConnectionId, remoteId: PeerId, dialled: NwEndpoint): Boolean {
        if (remoteId == selfId) {
            // Remember this endpoint resolved to self so NwLoom stops redialing it (#1513); the self-dial
            // via Rendezvous.New is otherwise indistinguishable from a real peer at the loom's name check.
            //
            // But settle it ONLY when the dialled id can actually BE ours (#2416). Identity and dial target
            // are keyed on different things: the id comes from the TXT record, while the dial goes to a
            // Bonjour NAME that mDNS re-resolves at connect time — so whenever two advertisers hold one
            // name, a dial armed FOR a real peer can land here, until conflict resolution renames one of
            // them. ADR-005 stops THIS peer from ever being one of those two advertisers, but not a pair of
            // older-build peers on a shared session name, so the guard stays. `identityResolved` is exactly
            // the provenance flag that tells the two apart (`RealNwApi.onBrowseResult`: it is `true` iff the
            // id came from a TXT record):
            //   - NOT resolved  → the id is the fallback serviceName, which may well be ours. Settling is
            //     the #1709/#1513 behaviour and is safe: the key is a name, not a peer identity, and a
            //     later resolved sighting arms a fresh redialer.
            //   - resolved      → the id is a real PeerId. Ours only if it equals `selfId`; anything else is
            //     ANOTHER peer's stable id, reached by a misresolved dial.
            // Recording another peer's id here is not untidy, it is fatal: `selfEndpointIds` feeds
            // `settledEndpoints`, `NwLoom.redialLoop` parks on a settled endpoint until it un-settles, and
            // this set is cleared only on full teardown — never per entry. So one mDNS race would blacklist
            // a reachable peer for the seam's entire lifetime. Observed on hardware 2026-08-15: two phones
            // 30 cm apart at -27 dBm, mutually discovered, that could never form a session.
            val dialledIsOurs = !dialled.identityResolved || dialled.id == selfId.value
            if (dialledIsOurs) {
                selfEndpointIds += dialled.id
                refreshSettledLocked()
            }
            return dialledIsOurs
        }
        peerEndpoint[remoteId] = dialled.id
        // The SUCCESS-path twin of the self case above: we dialled a name that mDNS
        // re-resolved, and the peer that answered is not the one whose id we dialled. #2417 made the
        // self case say so; this makes the general case say so too, which is ADR-005's `peerEndpoint[B]
        // = C` sibling — B's endpoint is recorded under C, so C is reported settled while un-connected
        // and its redialer parks. Deliberately a WARNING and NOT a guard: ADR-005 rejects guarding here
        // (the endpoint-id and PeerId spaces did not coincide on an older JVM bridge build, so a guard
        // would refuse a legitimate endpoint), and removes the ambiguity at the source instead. Bounded —
        // at most one line per connection resolution.
        //
        // KNOWN FALSE POSITIVE, stated in the message rather than suppressed: a peer on an older JVM
        // bridge build advertises a TXT id from its dylib's own UUID space while it answers as its
        // loom's id, so every healthy connection to one trips this. Since #3954 `RealNwApi` publishes
        // the name the loom advertises, which is the loom's id, so a current bridge peer no longer does.
        // There is no sound way to tell the old case apart from here, and a heuristic that guessed could
        // hide a REAL mismatch on the Apple path, where this line is the incident. So the caveat is
        // carried in the text.
        if (dialled.identityResolved && dialled.id != remoteId.value) {
            log.warn {
                "nw.seam.dialled-mismatch connId=${connId.value} self=${selfId.value} " +
                    "dialled=${dialled.id} answered=${remoteId.value} → recorded peerEndpoint" +
                    "[${remoteId.value}]=${dialled.id}; the dial resolved to a different device " +
                    "(#2416) — EXPECTED when the dialled peer runs an older JVM bridge build"
            }
        }
        refreshSettledLocked()
        return true
    }

    // ── the graceful displacement drain (#2425) ─────────────────────────────────

    /**
     * Begin draining the link a dedup just displaced. Runs OUTSIDE [lock].
     *
     * Three things happen, in this order, and the order is load-bearing:
     *  1. **arm the ordering hold** for the peer, so the very next winner-link frame this demux loop
     *     classifies is already buffered rather than delivered ahead of the drained link's tail;
     *  2. **arm [drainBound]**, the zombie-link backstop — attached to the [Drain] under [lock] so a drain
     *     that already ended (a close that raced this) cannot leave a stray timer behind;
     *  3. **retire the link**, so exactly one [NwFrameType.Goodbye] is written, the last thing this seam ever
     *     puts on it: by the link's writer, once it has finished the frame it is on, if any (#4369). It
     *     is FIFO behind every window frame, which is what makes it a sound end-of-tail marker one layer
     *     above a transport that (#2467) will not give us a FIN at all.
     *
     * This runs on the demux loop, so it never waits for that write: the link's writer says the goodbye.
     */
    private suspend fun startDrain(action: ResolveAction.Drain) {
        val (connId, peer, link) = action
        armOrderingHold(action)
        val bound = scope.launch(start = CoroutineStart.LAZY) {
            awaitDrainBound(connId, link)
            endDrain(connId, DrainOutcome.Bound)
        }
        val drain = lock.withLock { draining[connId]?.also { it.boundJob = bound } }
        if (drain == null) {
            // The drain ended between resolveIdentity releasing the lock and this line — a close event or a
            // Closed state on the loser. Nothing to arm; the timer would fire against a tombstoned connId.
            //
            // The hold armed above is the part that must not be left behind: the drain-end that won this race
            // may have settled the hold BEFORE we armed it, so nothing is left that would ever release ours
            // and every frame from that peer would buffer until the cap. Undo it.
            bound.cancel()
            val orphaned = releaseOrderingHold(peer, drained = connId)
            log.debug {
                "nw.seam.drain.start-raced connId=${connId.value} self=${selfId.value} peer=${peer.value} " +
                    "(drain already ended; hold-released=$orphaned)"
            }
            return
        }
        bound.start()
        if (link.order.retire()) goodbyeIsDue(link)
    }

    /**
     * Return once [link], which has been retired, need be kept no longer for a goodbye that has not come.
     *
     * Our own writer goes first: until it ends, the link is the stall timer's and [limitHoldBack]'s. Then the far
     * end has [drainBound]. A far end that has retired the link as well may then be part-way through the one frame it
     * was on, and it gets the time to finish that, for as long as the link does not stall, and [drainBound] again
     * for the goodbye behind it. It writes nothing else on a link it has retired. So whole frames say only that it has
     * *not* retired this one, and they do not extend anything: it has lost the link we kept, and until this one is
     * closed it thinks all is well, and does not dial.
     */
    private suspend fun awaitDrainBound(connId: NwConnectionId, link: ConnState) {
        link.written.await()
        delay(drainBound)
        val atTheBound = link.heard.value
        if (!atTheBound.midFrame) return
        var latest = atTheBound
        while (latest.frames == atTheBound.frames) {
            latest = unlessStalled(connId) { link.heard.first { it != latest } } ?: return
        }
        delay(drainBound)
    }

    /**
     * What a just-ended drain still owes, computed under [lock] and settled outside it — the same
     * compute-under-the-lock / act-outside-it shape every other path in this class uses.
     */
    private class EndedDrain(
        val connId: NwConnectionId,
        val drain: Drain,
        val outcome: DrainOutcome,
    )

    /**
     * Remove any drain on [connId] under [lock], returning what the caller must settle outside it, or
     * `null` when [connId] was not draining. **Called under [lock].**
     */
    private fun takeDrainLocked(connId: NwConnectionId, outcome: DrainOutcome): EndedDrain? =
        draining.remove(connId)?.let { EndedDrain(connId, it, outcome) }

    /**
     * End the drain of [connId] and dispose of the link: remove it from [conns], tombstone it (the #1528
     * obligation, relocated here from the dedup arms), disconnect it, and release the peer's ordering hold.
     *
     * Reached from the terminators that own the link's disposal: the goodbyes, when [NwLinkOrder] leaves the
     * close to this end, a goodbye of ours that was refused, and [drainBound]. A drain whose link closed under
     * it does NOT come through here: [removeByConn] and [connectionClosedLoop] already remove and tombstone
     * the connection on every arm, so they take the drain in their own critical section and call
     * [settleDrain] directly.
     *
     * ## The residual this cannot close, recorded rather than hidden
     * Closing can still destroy bytes of OUR OWN that the transport has taken but not yet put on the wire:
     * `nw_connection_cancel` may discard them, and a send that returned says only that they were taken. A goodbye that answers ours proves that ours was read, and everything ahead
     * of it. But one that was written before the remote read ours looks the same from here, and then what we
     * wrote last may still be on its way. So the exposure is goodbyes that cross, and it narrows as the
     * remote's takes longer to come. The end that had already read the remote's goodbye before writing its own
     * is not exposed: it leaves the close to the remote (#4369).
     */
    private suspend fun endDrain(connId: NwConnectionId, outcome: DrainOutcome) {
        var graceJob: Job? = null
        val ended = lockedThenWake { wakes ->
            val taken = takeDrainLocked(connId, outcome) ?: return@lockedThenWake null
            graceJob = graceJobs.remove(connId) // any pending path-loss timer on the drained link is moot
            forgetConnLocked(connId, wakes, reached = taken.drain.peer)
            auditRegistryLocked("drain-end")
            taken
        } ?: return
        graceJob?.cancel()
        runCatchingCancellable { api.disconnect(connId) }
            .onFailure { log.debug { "nw.seam.drain.disconnect-failed connId=${connId.value}: ${it.message}" } }
        settleDrain(ended)
    }

    /**
     * Settle an [EndedDrain] outside [lock]: cancel its backstop, release the peer's ordering hold, report.
     *
     * The bound job is cancelled only when it is not the job currently running — the same deadline-race
     * guard [onGraceExpired] uses. Cancelling ourselves here would abort the rest of this function, which
     * is precisely the reporting and the hold release the [DrainOutcome.Bound] path exists to perform.
     */
    private suspend fun settleDrain(ended: EndedDrain) {
        val thisJob = currentCoroutineContext()[Job]
        ended.drain.boundJob?.takeIf { it !== thisJob }?.cancel()
        val released = releaseOrderingHold(ended.drain.peer, drained = ended.connId)
        val drain = ended.drain
        // The uniform mechanism receipt, on BOTH arms and at INFO: `drained=` is what proves the drain
        // carried something rather than merely ran, and `via=` says which of the three terminators fired.
        // A field capture with no line here at all is a drain that never ended — the one shape this
        // mechanism can fail in.
        log.info {
            "nw.seam.drain-end connId=${ended.connId.value} self=${selfId.value} peer=${drain.peer.value} " +
                "arm=${drain.arm.label} via=${ended.outcome.label} drained=${drain.drainedFrames} " +
                "hold-released=${released ?: "no(another link to this peer still has its tail to come)"} " +
                "live-link=${drain.winner.value}(dialled=${drain.winnerDialled}) " +
                "state=${state.value} peers=${peers.value.map { it.value }}"
        }
        if (drain.arm != DrainArm.Replace) return
        // WARN, and separate from the verdict above, because it reports a CONDITION rather than a decision:
        // the decision is routine and correct, the window it opens is the hazard. Emitted at DRAIN-END
        // rather than at the swap so it carries the outcome: a window measured without knowing whether the
        // drain that followed it delivered anything is the half of the report a field capture already had.
        // Always emitted on this arm — a zero count records a benign window and its width, which is what
        // makes a non-zero one legible as the anomaly it is. Bounded: one per peer per re-resolution.
        log.warn {
            "nw.seam.publish-swap self=${selfId.value} peer=${drain.peer.value} " +
                "published-on=${ended.connId.value}(dialled=${drain.loserDialled}) " +
                "now-on=${drain.winner.value}(dialled=${drain.winnerDialled}) " +
                "visible-for=${drain.visibleForMillis}ms frames-written-to-published-link=${drain.framesWritten} " +
                "drained=${drain.drainedFrames} via=${ended.outcome.label} " +
                "state=${state.value} peers=${peers.value.map { it.value }} " +
                "→ the peer was moved off a link it was reachable on; that link was DRAINED rather than cancelled, " +
                when (ended.outcome) {
                    DrainOutcome.Goodbye -> "so what was written into the window was carried across (#2425)"
                    else -> "but the drain did not end with the goodbyes, so the last of what was written may be missing (#2425)"
                }
        }
    }

    // ── the receiver ordering hold (#2425) ──────────────────────────────────────

    /**
     * Arm the peer's ordering hold: from now until the tail of the drained link is in, frames arriving on the peer's
     * LIVE link are buffered instead of delivered. A second concurrent drain to one peer joins the first
     * hold and its contents rather than starting a fresh, empty one.
     *
     * If the remote retired the link first, its goodbye has been read already and there is no tail to wait for
     * (#4369). A hold that is armed still has to know the link, whose own frames may be in it.
     */
    private suspend fun armOrderingHold(action: ResolveAction.Drain) {
        val (connId, peer, link, lost) = action
        val awaitTail = !link.order.theirTailIsIn
        val rank = checkNotNull(link.rank) { "only a link that has resolved is drained" }
        stageMutex.withMutex {
            val hold = if (awaitTail) orderingHolds.getOrPut(peer) { OrderingHold() } else orderingHolds[peer]
            hold?.replace(connId, rank, lost, awaitTail)
        }
    }

    /**
     * No more is to come from [peer] on [drained], so flush into [deliveryStage] every held frame that waited for
     * that link alone. If no other link's tail is awaited, that is all of them, and this releases the peer's
     * ordering hold and returns how many there were (0 if no hold was armed). `null` if it still waits for another.
     *
     * The flush happens under [stageMutex], so a frame arriving on the demux loop mid-flush queues behind
     * the buffer rather than overtaking it. That is the entire reason the mutex exists.
     */
    private suspend fun releaseOrderingHold(peer: PeerId, drained: NwConnectionId): Int? = stageMutex.withMutex {
        val hold = orderingHolds[peer] ?: return@withMutex 0
        hold.tailIsIn(drained)
        val released = hold.isOver
        if (released) orderingHolds.remove(peer)
        val ready = hold.takeReady()
        for (frame in ready) sendStagedLocked(peer, frame)
        ready.size.takeIf { released }
    }

    /**
     * The ONE path from [bytesReceivedLoop] to [deliveryStage], and the place the ordering hold is applied.
     *
     * ## Buffer-and-continue, never suspend — the deadlock this shape exists to make impossible
     * Both links' bytes arrive through the single [bytesReceivedLoop]. A hold that SUSPENDED that loop on a
     * winner frame could never process the `GOODBYE` that would release it, and the seam would wedge
     * permanently. So when the hold is armed and has room this appends and returns; it never waits on
     * anything the demux loop is itself responsible for producing.
     *
     * A frame from a DRAINING link is held only for a link that was replaced before it: it is the tail that the
     * live link's frames are waiting for.
     *
     * ## Overflow releases EARLY rather than backpressuring
     * A bounded buffer must do something at the bound, and backpressure is the one option that is not
     * available: suspending here would reintroduce the deadlock by another route. So the hold is released
     * early, the reorder is accepted, and it is reported at WARN — a loud, bounded admission that
     * [Seam.incoming]'s send-order promise was traded for liveness on this peer, in preference to a silent
     * wedge.
     *
     * ## Sequence is stamped HERE, at release time
     * [Swatch.sequence] is assigned inside [stageMutex] immediately before the stage write, so stamped
     * order is delivery order for held and unheld frames alike. Stamping at classify time (as this used to)
     * would have numbered a held frame ahead of the winner frames delivered while it waited.
     */
    private suspend fun stageInboundData(sender: PeerId, frame: ByteArray, link: NwConnectionId) {
        var overflowed = 0
        stageMutex.withMutex {
            val hold = orderingHolds[sender]?.takeIf { it.mustWait(link) }
            if (hold != null) {
                if (hold.size < orderingHoldCapacity) {
                    hold.hold(link, frame)
                    return@withMutex
                }
                overflowed = hold.size
                orderingHolds.remove(sender)
                for (buffered in hold.takeAll()) sendStagedLocked(sender, buffered)
            }
            sendStagedLocked(sender, frame)
        }
        if (overflowed > 0) {
            log.warn {
                "nw.seam.drain.hold-overflow self=${selfId.value} peer=${sender.value} " +
                    "buffered=$overflowed capacity=$orderingHoldCapacity " +
                    "→ the drained link's tail has not arrived within one hold's worth of live-link frames; " +
                    "releasing early and DELIVERING OUT OF SEND ORDER for this peer rather than " +
                    "backpressuring the shared receive loop, which would wedge it (#2425)"
            }
        }
    }

    /**
     * Stamp [frame] and hand it to [deliveryStage]. **Called only under [stageMutex]**, which is what makes
     * the stamp order and the stage order the same order.
     *
     * `dropFirst` strips the type byte as a ZERO-COPY view (the pattern [Swatch] documents for framing
     * layers) — the alternative, materialising the body in [NwWire.decode], would copy every received
     * payload a second time on this loop.
     */
    private suspend fun sendStagedLocked(sender: PeerId, frame: ByteArray) {
        deliveryStage.send(
            Swatch(payload = frame, sender = sender, sequence = seq.incrementAndGet())
                .dropFirst(NwWire.TYPE_BYTES),
        )
    }

    /**
     * The single live writer of [_membership]. **Called under [lock]**, which is what lets it be a plain
     * read-then-write: [lock] already serialises every writer, so a `_membership.update { }` CAS would
     * add nothing here — and could not carry the guard anyway (`BridgePeerLink.publishRoster`).
     *
     * Takes the new roster and publishes it as a [NwMembership.Live], whose state follows from it, so the
     * roster and `Woven`/`Weaving` change in one write (#4395).
     *
     * Two guards, each enough alone once the seam is torn, and each with a window the other does not cover:
     *  - **[closed]** refuses from the moment teardown begins, before [latchTorn] has published `Torn`, so a
     *    publish landing in that gap is refused rather than replaced. See [_membership] for why the collapse
     *    must be final and why this keys on [closed].
     *  - **The [NwMembership.Torn] arm** refuses because the value is terminal, whatever the flag says. A
     *    `Torn` membership reads `peers == { selfId }`, so without it a lost [closed] check would let a late
     *    [addRemotePeer] write `Live({ selfId, remote })` over `Torn` and un-tear the seam.
     * `NwSeamLiveAfterTornTest` drives the add path into a torn seam and reds only with both removed.
     *
     * Deliberately guards the SUBTRACTIVE writer ([evictPeerLocked]) too. That one cannot resurrect a peer
     * and so is safe by arithmetic rather than by rule, which is exactly the kind of accident this is meant
     * to stop resting on: "nothing is published after the collapse" is a property of the flow, not of which
     * operations happen to be subtractive.
     */
    private fun publishLiveLocked(transform: (Set<PeerId>) -> Set<PeerId>) {
        if (closed.value) return
        when (val current = _membership.value) {
            is NwMembership.Torn -> return
            is NwMembership.Live -> _membership.value = NwMembership.Live(transform(current.peers))
        }
    }

    /**
     * TEST-ONLY rig for [publishLiveLocked]'s guards (#4395): run [addRemotePeer] for [remoteId] under [lock],
     * as a receive loop resolving a `Hello` does. On a live seam that is an ordinary add; on a torn one it is
     * the late add both guards exist to refuse, which no test dispatcher can otherwise schedule after the
     * latch (`NwSeamConcurrencyTest` reaches it on real threads, behind `-Pconcurrency.stress.tests=true`).
     *
     * `internal`, and named so that its only plausible caller is a test. Nothing in production calls it.
     */
    internal fun addRemotePeerForGuardRig(remoteId: PeerId): Unit = lock.withLock { addRemotePeer(remoteId) }

    /** Add [remoteId] to the peer set, which flips Weaving→Woven in the same write. Called under [lock]. */
    private fun addRemotePeer(remoteId: PeerId) {
        val wove = _membership.value.state is SeamState.Weaving
        publishLiveLocked { it + remoteId }
        refreshSettledLocked()
        wakeWatchdogLocked() // a newly-settled link has never been reported — see [inboundSilenceLoop]
        log.debug { "nw.seam.peer-added remote=${remoteId.value} self=${selfId.value} peers=${peers.value.map { it.value }} state=${state.value}${if (wove && state.value is SeamState.Woven) " (Weaving→Woven)" else ""}" }
    }

    /**
     * Recompute [settledEndpoints] from the current membership: the endpoint of every live registered
     * peer (via the sticky [peerEndpoint] map) plus every self-resolved endpoint. Called under [lock]
     * on every identity/membership change. Idempotent — writing an unchanged set to the [StateFlow]
     * emits nothing.
     *
     * Every CHANGE to the set is logged at INFO with per-entry provenance, because this set is what
     * parks `NwLoom.redialLoop`: an entry here silences that endpoint's dials until it leaves again, so
     * a wrong entry is a peer starved for the seam's lifetime (#2416/#2417). "Which endpoints are
     * settled, and why each one settled" was unanswerable from a hardware capture — the set was written
     * silently and only its *consequence* (a device that never forms a session) was observable.
     * Comparing against the current value first keeps the line to real transitions; the write itself was
     * already a no-op when unchanged, so nothing about the published flow changes.
     */
    private fun refreshSettledLocked() {
        val next = buildSet {
            addAll(selfEndpointIds)
            for (peer in registry.keys + refusedLocked()) peerEndpoint[peer]?.let { add(it) }
        }
        val previous = _settledEndpoints.value
        if (next == previous) return
        _settledEndpoints.value = next
        log.info {
            "nw.seam.settled self=${selfId.value} " +
                "added=${(next - previous).map { "$it(${settledProvenanceLocked(it)})" }} " +
                "removed=${previous - next} " +
                "now=${next.map { "$it(${settledProvenanceLocked(it)})" }}"
        }
    }

    /** Peers being kept out after a stall. **Called under [lock].** */
    private fun refusedLocked(): Set<PeerId> = stalls.filterValues { it.refusing }.keys

    /**
     * Why [endpointId] is in [settledEndpoints] — `self` (a dial that resolved to this peer, so it is our
     * own advertisement) or `peer=<id>` (the endpoint a connected peer was reached on). The distinction is
     * the whole diagnosis of a stuck formation: `self` on an endpoint that is really another device is the
     * #2416 failure, while `peer=` on a peer that is not in [peers] is ADR-005's sibling. Called under
     * [lock]; read-only.
     */
    private fun settledProvenanceLocked(endpointId: String): String = when {
        endpointId in selfEndpointIds -> "self"
        else -> registry.keys.firstOrNull { peerEndpoint[it] == endpointId }?.let { "peer=${it.value}" }
            ?: refusedLocked().firstOrNull { peerEndpoint[it] == endpointId }?.let { "stalled=${it.value}" } ?: "?"
    }

    /**
     * Evict [peer] from the roster and, if it was the LAST remote after having woven, re-form
     * [SeamState.Woven] → [SeamState.Weaving] (peers → `{selfId}`) rather than latching [SeamState.Torn]
     * — peer loss is recoverable (#1513); `NwLoom` redials the endpoint. Called under [lock] from both
     * [connectionClosedLoop] (a clean remote close) and [removeByConn] (send-failure / #1478 grace
     * eviction), so the terminal-vs-recoverable decision is identical on every peer-loss path. [incoming]
     * stays open; the seam only completes it on a true [close]/weave-timeout tear.
     *
     * The one place that raises [drops]. A link that is retired, or refused, does not: settling a double dial would then
     * raise it too, and each later dial would outrank a healthy link (#4372).
     */
    private fun evictPeerLocked(peer: PeerId) {
        drops = drops.next()
        losses.lost(peer, live = registry.remove(peer)?.connId, unsettled = unsettledLinksLocked())
        // The re-form is the same write: a roster with no remote left IS a Weaving one (#4395).
        publishLiveLocked { it - peer }
        refreshSettledLocked()
    }

    /**
     * The open links that have not said whose they are. They take in the links that only the binding knows of so far:
     * their opened event and their bytes come on flows of their own, so the seam may read of a loss first (#4492).
     */
    private fun unsettledLinksLocked(): Set<NwConnectionId> {
        val heardOf = conns.filterValues { it.resolvedPeerId == null }.keys
        val unheardOf = api.connectionStates.value.filter { (id, state) -> state !is NwConnState.Closed && id !in conns && id !in tombstones }.keys
        return heardOf + unheardOf
    }

    /** Log line for a completed [evictPeerLocked]; reads post-eviction [peers]/[state] under [lock]. */
    private fun evictVerdict(peer: PeerId): String =
        "evicted peer=${peer.value} → peers=${peers.value.map { it.value }} state=${state.value} (reform, not tear)"

    // ── loop 3: connectionClosed ────────────────────────────────────────────────

    private suspend fun connectionClosedLoop() {
        api.connectionClosed.collect { event ->
            if (closed.value) {
                log.debug { "nw.seam.closed.ignored connId=${event.connectionId.value} self=${selfId.value} (seam already torn)" }
                return@collect
            }
            // Classify the close under the lock; log the verdict after releasing it. A peer loss NEVER
            // tears (#1513): [evictPeerLocked] re-forms Woven→Weaving when the last remote drops.
            var verdict = "no-op"
            var graceJob: Job? = null
            var endedDrain: EndedDrain? = null
            lockedThenWake { wakes ->
                // `run` so every early exit still falls through to the #2420 audit below: this block
                // removes from `conns` on EVERY arm, including the two that deliberately do not evict, so
                // it is the site where a registry entry could be orphaned.
                run {
                    graceJob = graceJobs.remove(event.connectionId) // any pending path-loss timer is moot now
                    // #2425: a drain whose link died under it. Taken here rather than left to expire on its
                    // own bound — this block removes and tombstones the connection on every arm, so a drain
                    // left behind would hold the peer's ordering hold open for the whole bound with nothing
                    // left that could ever release it.
                    endedDrain = takeDrainLocked(event.connectionId, DrainOutcome.LinkLoss)
                    val cs = forgetConnLocked(event.connectionId, wakes)
                    if (cs == null) { verdict = "unknown-conn"; return@run }
                    val peer = cs.resolvedPeerId
                    if (peer == null) { verdict = "unresolved-conn (no peer to evict)"; return@run }
                    // Conn-identity guard: only evict the peer if the LIVE connection is this one — a
                    // stale/deduped-loser close must not evict the surviving connection to the same peer.
                    if (registry[peer]?.connId != event.connectionId) {
                        verdict = "stale/loser-close for peer=${peer.value} (live conn=${registry[peer]?.connId?.value}) — NOT evicting"
                        return@run
                    }
                    evictPeerLocked(peer)
                    verdict = evictVerdict(peer)
                }
                auditRegistryLocked("closed")
            }
            graceJob?.cancel()
            log.info { "nw.seam.closed connId=${event.connectionId.value} self=${selfId.value}: $verdict" }
            endedDrain?.let { settleDrain(it) }
        }
    }

    // ── loop 4: connectionStates — the #1478 grace timer + #1522 teardown, unified (#1539) ──

    /**
     * The ONE drop-tolerant per-connection [NwConnState] STATE signal ([NwApi.connectionStates]), unifying
     * the former separate viability (#1509) and closed-markers (#1522) collectors (#1539). Each emission is a
     * snapshot of every tracked connection's latest state, so we [reconcileStates] rather than react to
     * individual transitions. Because the LATEST value per connection is never lost (only intermediate
     * transitions may coalesce) and [NwConnState.Closed] is monotone+dominant, a dropped recovery can never
     * strand an armed timer (spurious tear), a dropped loss can never leave a zombie peer, and a close can
     * never be conflated away.
     */
    private suspend fun connectionStatesLoop() {
        api.connectionStates.collect {
            if (closed.value) return@collect
            // The emission still DRIVES the reconcile (every state change fires it); reconcileStates re-reads
            // the freshest `api.connectionStates.value` under the lock (#1566), so the emitted value is not used.
            reconcileStates()
        }
    }

    // ── loop 5: pathState — the #1541 reactive-capability driver ─────────────────

    /**
     * Fold the transport's live [NwApi.pathState] (an `NWPathMonitor` on `RealNwApi`) into [capability].
     * A `null` path state means "unknown" — the binding has not wired a real monitor (the JVM bridge, or the
     * default fake) — so we publish [unobservedCapability]: the fabric's ROLES with an honest
     * [FabricAvailability.Unknown], never a guessed verdict (#1712). A non-null state supplies the availability
     * via [NwPathState.toAvailability] AND drives the ROLES (#1554): the base fabric roles
     * ([staticRoles] = [NwLoom.NW_ROLES] = Discovery+Data) plus the live medium role — [TransportRole.WifiDirect]
     * for a peer-to-peer AWDL path, [TransportRole.WifiLan] for an infrastructure path ([NwPathState.interfaceRoles],
     * driven by the [classifyWifiInterface] BSD-name heuristic). A non-Wi-Fi path (cellular/wired/down) adds no
     * medium role, so the roles revert to the base set. The write goes to the seam-owned [_capability]
     * MutableStateFlow, so this single collector is the sole writer — no lock needed. Terminates with [scope]
     * on close (this loop holds no per-connection state).
     */
    private suspend fun pathStateLoop() {
        api.pathState.collect { path ->
            _capability.value =
                if (path == null) {
                    unobservedCapability
                } else {
                    nwCapability(
                        roles = staticRoles + path.interfaceRoles(),
                        availability = path.toAvailability(),
                        watchesPath = Claim.Yes,
                    )
                }
        }
    }

    /**
     * The capability of a seam with **no live path reading**: the fabric's static roles, but an honest
     * [FabricAvailability.Unknown] availability.
     *
     * A `null` [NwApi.pathState] means the binding wired no `NWPathMonitor` (the JVM dylib bridge) or the
     * monitor has not yet reported ground truth. Either way this seam does not know whether its path is up
     * and must say so. It cannot fall back on `NwLoom.availability()` even by accident: [staticRoles] carries
     * roles only, because that value answers a *platform-support* question and reusing it as a live verdict
     * was the #1712 defect. Note the file already answers the equivalent question this way one level down:
     * [NwPathState.toAvailability] maps [NwPathStatus.Invalid] ("monitor has not reported ground truth") to
     * `Unknown`, and a `null` path state is strictly less informative than `Invalid`.
     */
    private val unobservedCapability: TransportCapability
        get() = nwCapability(
            roles = staticRoles,
            availability = FabricAvailability.Unknown("no path monitor has reported on this binding"),
            watchesPath = Claim.No("no path monitor has reported on this binding"),
        )

    /**
     * Reconcile the transport's per-connection latest [NwConnState] map — the drop-tolerant #1539
     * unification of the former `reconcileViability` (#1509) and `reconcileClosed` (#1522). On every emission
     * we re-derive the outcome from the LATEST value per connection, so a coalesced/lost intermediate
     * transition can never strand a timer, miss a loss, or lose a close. For each reported connection we
     * dispatch on its single current state:
     *  - **[NwConnState.Closed]** on a still-tracked connection → tear IMMEDIATELY via [removeByConn] (reused
     *    verbatim, so closure teardown is identical to the send-failure / grace-expiry paths: tombstone,
     *    grace-timer cancel, the conn-identity guard that spares a dedup-loser's survivor, and the last-remote
     *    re-form to [SeamState.Weaving] per #1513). Closure is TERMINAL — no grace timer, matching
     *    [connectionClosedLoop]. The `it in conns` pre-filter keeps steady-state re-reconciles silent and makes
     *    double-fire with loop 3 safe: whichever runs first removes the conn, the other filters it out.
     *  - **[NwConnState.Viable]** (path up / recovered) → cancel any armed grace timer (a no-op if none).
     *  - **[NwConnState.PathLost]** on a still-tracked connection → arm a grace timer if not already armed.
     *
     * Because [NwConnState.Closed] is monotone+dominant at the producer, a connection reported `Closed` can
     * never subsequently reappear as `Viable`/`PathLost`, so a torn peer never resurrects. Idempotent: an
     * already-armed loss, an already-clear recovery, or an already-removed close is a steady-state no-op.
     * Arm/cancel/remove decisions are taken under [lock] (so the [graceJobs] mutation is atomic); the [Job]
     * `start`/`cancel` side effects and [removeByConn] run OUTSIDE the lock (the latter re-acquires it),
     * preserving the seam-wide "no non-trivial call under the lock" rule. Safe to call concurrently from the
     * states collector AND the [conns]-insertion sites (#1509/#1522 lost-wakeup guard): the check-then-arm is
     * one lock acquisition, and `start()` on a lazily-armed job a concurrent reconcile already cancelled is a
     * harmless no-op.
     *
     * ## Reads the freshest state UNDER the lock (#1566)
     * The [NwConnState] map is re-read from [NwApi.connectionStates] `value` INSIDE [lock], **not** taken as a
     * caller-supplied parameter. The lost-wakeup catch-up sites ([connectionOpenedLoop]/[bytesReceivedLoop])
     * used to capture `api.connectionStates.value` on the caller's thread and pass it in; that snapshot could
     * go stale before this locked section ran (a concurrent states emission the collector already reconciled),
     * and because a [StateFlow] never re-emits an unchanged value the stale outcome was FINAL — a stale
     * [NwConnState.PathLost] armed a grace timer that tore a healthy conn, and a stale [NwConnState.Viable]
     * cancelled a legitimately-armed timer, stranding a permanent zombie peer. Re-reading `value` under the
     * same lock that makes the arm/cancel/remove decision means whichever reconcile runs LAST operates on a
     * map at least as fresh as any earlier one, closing the hole in both directions. The read is a
     * non-suspending [StateFlow] field access — it introduces no lock ordering, and no suspend under the lock.
     *
     * Acts ONLY on a state's PRESENCE — a connId absent from the reconciled map is NEVER inferred to be closed.
     *
     * ## Accepted trade-off: a flap does not restart the grace clock
     * A `PathLost → Viable → PathLost` flap does NOT restart the grace clock whenever the fresh read already
     * shows the second loss: the reconcile driven by the `Viable` emission reads `value`, sees `PathLost`, and
     * takes the `connId in graceJobs` no-op branch — so the recovery never cancels the timer and the second loss
     * INHERITS the first timer's remaining time rather than arming a fresh full-length one. This holds
     * unconditionally, not just for a burst that `StateFlow` conflated: since #1566 the reconcile acts on the
     * freshest `value` rather than the emitted map, so the window is "the reconcile lagged the state change at
     * all", not "the emissions were conflated away". (Before #1566 a *delivered* `Viable` emission did cancel
     * the timer, and the following `PathLost` armed a full-length one.)
     *
     * This is the deliberate **level-triggered anti-flap** semantic: the timer tracks "how long has this path
     * been down", not "how long since the most recent down-edge", so a rapidly flapping path cannot indefinitely
     * postpone its own eviction by briefly recovering. It can only ever UNDER-grant grace to a path whose LATEST
     * state is down; it can never strand a timer on, or tear, a path whose latest state is `Viable` (a recovery
     * that is still the latest value when the reconcile runs always cancels).
     *
     * We chose NOT to restore full-grace-on-recovery: doing so would require tracking the last-acted-on state
     * per connection and re-arming on an observed `Viable → PathLost` EDGE — reintroducing edge-triggered state
     * into a deliberately level-triggered reconcile, for a strictly weaker liveness guarantee. Noted here so it
     * isn't rediscovered as a "bug".
     */
    private suspend fun reconcileStates() {
        val toCancel = mutableListOf<Pair<NwConnectionId, Job>>()
        val armed = mutableListOf<Pair<NwConnectionId, Job>>()
        val armSkipped = mutableListOf<NwConnectionId>()
        val toRemove = mutableListOf<NwConnectionId>()
        lock.withLock {
            // #1566: read the FRESHEST state under the lock, never a caller-captured snapshot that may have
            // gone stale before we acquired it. A non-suspending StateFlow field access.
            val states = api.connectionStates.value
            for ((connId, st) in states) {
                when (st) {
                    is NwConnState.Closed -> if (connId in conns) toRemove += connId // terminal — tear immediately
                    NwConnState.Viable -> graceJobs.remove(connId)?.let { toCancel += connId to it }
                    NwConnState.PathLost -> when {
                        connId !in conns -> armSkipped += connId // conn closed/evicted or not yet tracked
                        connId in graceJobs -> Unit // already armed — reconcile steady state, no-op
                        else -> {
                            val job = scope.launch(start = CoroutineStart.LAZY) {
                                delay(wovenPathGrace)
                                onGraceExpired(connId)
                            }
                            graceJobs[connId] = job
                            armed += connId to job
                        }
                    }
                }
            }
        }
        for ((connId, job) in toCancel) {
            job.cancel()
            log.info { "nw.seam.viability.recovered connId=${connId.value} self=${selfId.value} → grace cancelled" }
        }
        for ((connId, job) in armed) {
            log.info { "nw.seam.viability.lost connId=${connId.value} self=${selfId.value} → grace armed ($wovenPathGrace)" }
            job.start()
        }
        for (connId in armSkipped) {
            log.debug { "nw.seam.viability.arm-skipped connId=${connId.value} self=${selfId.value} reason=not-in-conns" }
        }
        for (connId in toRemove) {
            log.info { "nw.seam.closed-state connId=${connId.value} self=${selfId.value} → removeByConn (drop-tolerant teardown)" }
            removeByConn(connId)
        }
    }

    /**
     * The grace timer for [connId] expired without recovery: the peer is unreachable. Best-effort
     * [NwApi.disconnect] the dead connection and drive the local eviction via [removeByConn] — reusing
     * the send-failure eviction path. Since #1513 a last-remote loss re-forms to [SeamState.Weaving]
     * (recoverable), NOT [SeamState.Torn]: `NwLoom` redials the endpoint, so a path that comes back is
     * rejoined. Driving the eviction locally is deliberate: the transport emits no close for a `waiting`
     * connection, so we cannot wait for a looped-back [NwApi.connectionClosed].
     *
     * ## Deadline-race identity guard
     * [delay] cannot be cancelled once it has resumed, and the only later suspension ([NwApi.disconnect])
     * carries no cancellation point — so a `viable=true`/close/re-arm that lands in the same virtual
     * instant as the expiry cannot stop this job from running. We therefore remove-and-proceed ONLY if
     * we still own the timer (`graceJobs[connId] === this job`): a losing recovery already replaced/
     * removed our entry, so we abort — tearing nothing and, crucially, NOT evicting a `connId` whose
     * entry now belongs to a *second* path-loss's freshly-armed timer (which would silently give that
     * loss ~0s grace). A genuinely-late recovery still tears via its own owning job.
     */
    private suspend fun onGraceExpired(connId: NwConnectionId) {
        val thisJob = currentCoroutineContext()[Job]
        val owned = lock.withLock {
            if (graceJobs[connId] !== thisJob) return@withLock false
            graceJobs.remove(connId)
            true
        }
        if (!owned) {
            log.debug { "nw.seam.grace.expired.stale connId=${connId.value} self=${selfId.value} → superseded by recovery/close/re-arm; no tear" }
            return
        }
        log.info { "nw.seam.grace.expired connId=${connId.value} self=${selfId.value} → disconnect + evict (reform to Weaving)" }
        runCatchingCancellable { api.disconnect(connId) }
            .onFailure { log.debug { "nw.seam.grace.disconnect-failed connId=${connId.value}: ${it.message}" } }
        removeByConn(connId)
    }

    // ── the wedge watchdog: diagnostics for a silent formation (#2420/#2425) ──

    /**
     * Assert this seam's own bookkeeping invariant under [lock]: **every [registry] entry names a connId
     * that is still in [conns]**, and log an ERROR naming the offending identities when one does not.
     *
     * ## Why ERROR, and why it is worth asserting at all
     * A violation is impossible per `NwSeam`'s own model. Every removal path — [connectionClosedLoop],
     * [removeByConn], the dedup arms of [resolveIdentity], [close] — either evicts the peer alongside the
     * connection or first proves (via the conn-identity guard) that the connection was not the live one.
     * So this cannot be a *condition*; if it fires, host-side bookkeeping is wrong, and the seam is
     * routing a peer over a connection it no longer tracks. That is exactly the report a reader of a field
     * capture needs, and it is why it is **ERROR** where its sibling [sweepInboundSilence] is WARN: one
     * names a contract violation, the other a condition. Do not flatten them.
     *
     * ## WHERE it is evaluated, and why that position is the load-bearing part
     * A stale binding is not created at insert time — it is created when a connection LEAVES [conns] and
     * the [registry] entry naming it is not repointed or evicted. So auditing only where [registry] is
     * WRITTEN would structurally miss it. This runs in **every critical section that removes from [conns]**,
     * which is the complete set of moments the invariant can break:
     *
     *  - `site=classify` — [processFrame]'s locked section, the one path that writes [registry]. It covers
     *    [resolveIdentity]'s dedup arms, which remove the losing connection in the same breath as they
     *    rebind (or fail to rebind) the peer. A replace that dropped the incumbent from [conns] without
     *    moving the peer onto the winner is reported here, in the same critical section that did it.
     *  - `site=closed` / `site=removeByConn` — [connectionClosedLoop] and [removeByConn], on **every** arm
     *    including `unknown-conn` and the two conn-identity arms that deliberately do not evict. Those arms
     *    are exactly where a binding that went stale EARLIER is first observable, so they fall through to
     *    the audit rather than returning past it.
     *  - `site=watchdog` — [sweepInboundSilence], periodically. The seam's failure mode is silence: a peer
     *    can be left bound to a dead connection and then nothing further happens at all, so a purely
     *    event-driven audit would never run again. This is the arm that reports a wedge nobody poked.
     *
     * The `site=` field is itself diagnostic: it says whether the dedup broke the binding (`classify`), a
     * later close revealed an already-broken one (`closed`), or nothing but the clock found it (`watchdog`).
     *
     * ## It did NOT happen in #2425 — this is a backstop, not that bug's explanation
     * Stated because the opposite was believed for a day and is the kind of claim that outlives its
     * evidence. A stale binding was the leading reading of the 2026-08-17 wedge — the host's peer settled
     * on `nw-2`, `nw-2` left [conns], and its close 1 ms later read `unknown-conn` — and a byte-level
     * correlation of both devices then **refuted** it: 742 bytes crossed the surviving link in each
     * direction during the eight seconds, application-layer pongs included, so the binding was correct and
     * live throughout. The real defect there was the publish-then-swap window (see [resolveIdentity]'s
     * replace arm and `nw.seam.publish-swap`), not this.
     *
     * So the value of this check is that it is CHEAP and DECIDABLE, and that its absence is now evidence:
     * a future capture showing `nw.seam.inbound-silent` with no `nw.seam.registry.orphan` beside it has
     * ruled out local bookkeeping in one line, which is exactly the step that cost a session to establish
     * by hand. Do not read a firing here as "the #2425 bug"; read it as its own, unrelated defect.
     *
     * Identities, not sizes: the offending peer and the connId the registry NAMES, the live [conns] key
     * set (so the surviving link is named directly), the whole `peer→conn` registry, whether the connId
     * was tombstoned (which says the removal ran and the eviction did not), plus `state`/`peers`. A count
     * would say that something is wrong; these say what, and which link to look at next.
     *
     * Bounded by [reportedOrphans]: one ERROR per peer per episode, however many audits run.
     * Logging under [lock] is the established pattern in this file ([refreshSettledLocked],
     * [addRemotePeer]) — `log.error` neither suspends nor calls back into the seam.
     */
    private fun auditRegistryLocked(site: String) {
        reportedOrphans.retainAll(registry.keys)
        for ((peer, winner) in registry) {
            // Two ways one binding can be unusable, reported through one bound (#2420/#2425): the connId is
            // not tracked at all, or it IS tracked but is DRAINING — a link this seam has already told the
            // remote it has finished writing on. The second is what makes "a draining conn is never
            // selected for sends" an enforced property rather than an argument about [registry] and
            // [draining] being disjoint by construction: [broadcast]/[sendTo] route through exactly this
            // map, so an entry naming a draining link would send into a goodbye'd socket.
            val binding = when {
                winner.connId !in conns -> "not-tracked"
                winner.connId in draining -> "draining"
                else -> null
            }
            if (binding == null) {
                reportedOrphans.remove(peer)
                continue
            }
            if (!reportedOrphans.add(peer)) continue
            log.error {
                "nw.seam.registry.orphan self=${selfId.value} peer=${peer.value} connId=${winner.connId.value} " +
                    "site=$site binding=$binding ${winner.rank} " +
                    "tombstoned=${winner.connId in tombstones} " +
                    "state=${state.value} peers=${peers.value.map { it.value }} " +
                    "registry=${registry.map { (p, w) -> "${p.value}→${w.connId.value}" }} " +
                    "conns=${conns.keys.map { it.value }} draining=${draining.keys.map { it.value }} " +
                    "→ CONTRACT VIOLATION: this seam still routes ${peer.value} over a connection it no " +
                    "longer tracks, so every send to it is written to a link nothing owns (#2420)"
            }
        }
    }

    /**
     * Bumped whenever something happens that could make [watchdogPendingLocked] true — a peer registering,
     * an inbound frame re-arming a reported link. Purely a wake signal; the value carries no meaning. A
     * [MutableStateFlow] because its write must be safe from any thread and must not suspend under [lock].
     */
    private val watchdogWake = MutableStateFlow(0L)

    /** Signal the watchdog that state changed. Called under [lock]; a non-suspending atomic write. */
    private fun wakeWatchdogLocked() {
        watchdogWake.value = watchdogWake.value + 1
    }

    /**
     * Is there anything left for the watchdog to report? True iff some [registry] entry either has a live
     * [ConnState] whose silence has not yet been reported, or has NO `ConnState` and has not yet been
     * reported as an orphan. False means every live link has already had its say, and the loop may sleep
     * with **no timer armed** — which is the whole reason this predicate exists (see [inboundSilenceLoop]).
     * Called under [lock].
     */
    private fun watchdogPendingLocked(): Boolean = registry.any { (peer, winner) ->
        val cs = conns[winner.connId]
        // A binding that names a DRAINING link is reportable on the same terms as one that names an
        // untracked link (#2425): both are unusable, [auditRegistryLocked] owns both, and both must stay
        // reachable after the link has already had its silence reported — otherwise the watchdog parks on
        // a peer whose binding went bad afterwards and the ERROR is silently never emitted.
        if (cs == null || winner.connId in draining) peer !in reportedOrphans else !cs.silenceReported
    }

    /**
     * The wedge watchdog (#2420). Sweeps every [inboundSilenceProbe] **while there is something left to
     * report**, then parks on [watchdogWake] with no pending timer until state changes again.
     *
     * ## Why it parks rather than re-arming forever — this shape is load-bearing, not an optimisation
     * A perpetually re-arming timer is incompatible with `runTest`: after the body returns, `runTest`
     * advances virtual time until idle, and a timer that always re-arms is never idle — the test does not
     * fail, it **HANGS**, burning CPU in virtual time. `SeamConformanceSuite` documents exactly this hazard
     * for `NwLoom`'s redial loop and defends against it by closing both seams; but any consumer test that
     * leaves a woven seam open on the test's own job would hang on this timer, and three `:kuilt-nw` test
     * tasks did precisely that when this loop was first written as an unconditional `while (true) { delay }`.
     *
     * Parking fixes it structurally rather than by convention: when every settled link has been reported
     * there is no scheduled work, so `advanceUntilIdle` completes. It also makes the diagnostic quieter,
     * for free — an idle-but-healthy session emits its one line per link and then goes silent, instead of
     * waking every probe forever to decide it has nothing to say.
     *
     * The wake sites are the only FOUR places [watchdogPendingLocked] can go from false to true:
     * [addRemotePeer] (a peer arriving on a link that has never been reported), the [FrameOutcome.Data] arm
     * (an arrival re-arming an already-reported link), [resolveIdentity]'s dedup-REPLACE arm (an existing
     * peer rebound onto a fresh, never-reported link — the one that goes through neither of the first two,
     * because the peer is not new and the driving frame took the identity branch), and the two audit rigs
     * ([dropConnWithoutEvictingForAuditRig], [markWinnerDrainingForAuditRig]).
     *
     * A missed wake parks the watchdog early and the diagnostic is then silently absent — the worst failure
     * this class can have, since it looks exactly like a healthy session. That is why the predicate is
     * derived from the very fields the sweep mutates rather than from a separate flag that could drift, and
     * why each site has a test that reds when its wake is removed.
     *
     * [Duration.ZERO] (or negative) disables it entirely: the loop returns and the seam carries no timer at
     * all, which is what a test wanting no watchdog output passes.
     */
    private suspend fun inboundSilenceLoop() {
        if (inboundSilenceProbe <= Duration.ZERO) return
        while (true) {
            // Parks here — and a park schedules nothing, so a terminal `advanceUntilIdle` can complete.
            watchdogWake.first { lock.withLock { watchdogPendingLocked() } }
            delay(inboundSilenceProbe)
            if (closed.value) return
            for (line in sweepInboundSilence()) log.warn { line }
        }
    }

    /**
     * One watchdog sweep: build (under [lock]) the WARN lines for every settled peer whose live link has
     * carried no inbound frame across a full [inboundSilenceProbe], and return them for the caller to log
     * outside the lock.
     *
     * ## The line is a CONDITION, not a bug — hence WARN, not ERROR
     * `nw.seam.resolved.first` then nothing is the whole observable signature of #2425: a resolved, live
     * roster over which no 2PC frame traverses for 8 s. But a quiet link is not by itself a defect — an
     * application with nothing to say produces the same silence — so this reports a condition and the
     * reader decides. What makes it worth a WARN anyway is that on this fabric it is the ONLY thing that
     * distinguishes a wedged device from an idle one: a parked seam emits nothing for its whole lifetime,
     * so a wedge and a healthy quiet session have byte-identical logs.
     *
     * ## Two silent sweeps, not one
     * A connection settles part-way through a sweep interval, so the first sweep after it settles covers
     * a window that starts before the link existed and would report a silence shorter than the probe.
     * Requiring [SILENT_SWEEPS_TO_WARN] consecutive silent sweeps makes the reported silence at least one
     * full probe interval and at most two — a bound the message states, so a reader never has to infer it.
     *
     * ## Edge-triggered, so it cannot spam
     * One WARN per silence episode per link. An arriving frame clears [ConnState.silenceReported], so a
     * link that goes quiet again is reported again; a link that stays quiet is not. An idle-but-healthy
     * session therefore costs one line per link, once — the accepted price of the wedge being legible.
     *
     * ## What it deliberately does NOT do
     * No tear, no redial, no remediation of any kind (#2420). The consuming app's own bounds are
     * authoritative today and nothing here may race them; this is observability.
     *
     * `dialled=` records which end opened the link this seam settled on. Put the two devices' lines side
     * by side and you can see directly whether they kept the SAME link — a fact that had to be recovered
     * from both phones' Apple unified logs during #2425, because kuilt's own account of it was at DEBUG
     * and therefore absent from the capture. (It turned out they did agree; the field is here so the next
     * reader can establish that in one line rather than by correlating two system logs.)
     */
    private fun sweepInboundSilence(): List<String> {
        val lines = mutableListOf<String>()
        lock.withLock {
            // Iterating [registry] is what confines this to WINNERS: a draining loser (#2425) is in [conns]
            // but never in [registry], so it is structurally out of scope here — which is right, because a
            // link this seam has already said goodbye on is EXPECTED to go quiet, and reporting it would
            // manufacture a wedge warning out of the fix for one.
            for ((peer, winner) in registry) {
                // A registry entry with no ConnState is an ORPHAN, not a silent link — auditRegistryLocked
                // below owns that report, and reporting it here too would say "quiet" about a connection
                // this seam cannot even read.
                val cs = conns[winner.connId] ?: continue
                if (cs.inboundFrames != cs.framesAtLastSweep) {
                    cs.framesAtLastSweep = cs.inboundFrames
                    cs.silentSweeps = 0
                    cs.silenceReported = false
                    continue
                }
                cs.silentSweeps += 1
                if (cs.silentSweeps < SILENT_SWEEPS_TO_WARN || cs.silenceReported) continue
                cs.silenceReported = true
                lines += "nw.seam.inbound-silent self=${selfId.value} peer=${peer.value} " +
                    "connId=${winner.connId.value} dialled=${cs.endpoint?.id ?: "<inbound>"} " +
                    "resolved=${cs.endpoint?.identityResolved} frames-in=${cs.inboundFrames} " +
                    "silent-for>=$inboundSilenceProbe state=${state.value} " +
                    "peers=${peers.value.map { it.value }} " +
                    "registry=${registry.map { (p, w) -> "${p.value}→${w.connId.value}" }} " +
                    "→ the link is settled and reported live, and nothing has traversed it (#2425)"
            }
            auditRegistryLocked("watchdog")
        }
        return lines
    }

    /**
     * TEST-ONLY rig for [auditRegistryLocked]'s positive control (#2420): drop [peer]'s live connection from
     * [conns] WITHOUT touching [registry] — precisely the bookkeeping bug the audit exists to name. Returns
     * the connId it forgot, so the caller can assert the report names that link and not some other one, or
     * `null` if [peer] is not registered (which a test should treat as its rig having failed to fire).
     *
     * It exists because no [NwApi] input can produce that state (see [auditRegistryLocked]: every removal
     * path either evicts the peer or proves the connection was not the live one), and a check that is never
     * made to fire is green by absence — it passes identically whether or not it works. Rigging the failure
     * is the only way the ERROR arm is ever observed, so the rig is the difference between a tested guard
     * and a decorative one.
     *
     * `internal`, and named so that its only plausible caller is a test. Nothing in production calls it, and
     * nothing should: it deliberately leaves this seam in the state the audit reports as a contract violation.
     */
    internal fun dropConnWithoutEvictingForAuditRig(peer: PeerId): NwConnectionId? = lock.withLock {
        val connId = registry[peer]?.connId ?: return@withLock null
        conns.remove(connId)
        // The rig creates an orphan without going through a mutation site, so it owes the watchdog the same
        // wake a real state change would give it — otherwise the loop stays parked and the rig proves nothing.
        wakeWatchdogLocked()
        connId
    }

    /**
     * TEST-ONLY rig for [auditRegistryLocked]'s SECOND arm (#2425): mark [peer]'s LIVE connection as
     * draining while leaving [registry] pointing at it — a peer routed over a link this seam has already
     * told the remote it has finished writing on. Returns the connId it poisoned, or `null` if [peer] is
     * not registered (which a test should treat as its rig having failed to fire).
     *
     * The arm's whole job is to make "a draining conn is never selected for a send" ENFORCED rather than
     * argued, and no [NwApi] input can produce the state it reports: [resolveIdentity] puts a connId into
     * [draining] only in the same critical section that points [registry] at the *other* link, so the two
     * maps are disjoint by construction. Which is exactly why the arm needs a rig — a check that is never
     * made to fire passes identically whether or not it works.
     *
     * `internal`, and named so its only plausible caller is a test. Nothing in production calls it.
     */
    internal fun markWinnerDrainingForAuditRig(peer: PeerId): NwConnectionId? = lock.withLock {
        val winner = registry[peer] ?: return@withLock null
        draining[winner.connId] = Drain(
            peer = peer,
            arm = DrainArm.Replace,
            winner = winner.connId,
            loserDialled = INBOUND_LINK,
            winnerDialled = INBOUND_LINK,
            visibleForMillis = 0,
            framesWritten = 0,
        )
        // Like its sibling rig, this poisons the binding without going through a mutation site, so it owes
        // the watchdog the wake a real state change would have given it — otherwise the loop stays parked
        // and the rig proves nothing.
        wakeWatchdogLocked()
        winner.connId
    }

    /**
     * This seam's contribution to `NwLoom.dumpFormationState()` (#2420) — read-only, under [lock], one pass.
     *
     * Everything here is state a stuck formation is diagnosed FROM and which no event line carries once it
     * has scrolled out of a bounded on-device store: which endpoints are settled **and why each one**
     * ([settledProvenanceLocked] — a `self` entry on an endpoint that is really another device is the #2416
     * failure), and every connection with the endpoint it was dialled on, the identity it resolved to (or
     * `UNRESOLVED`, the shape of a link that opened and never handshook), and its frame counters in both
     * directions.
     *
     * `role` is derived from the two maps rather than stored, so it cannot drift from them; the audit
     * ([auditRegistryLocked]) is what turns a *wrong* role into an ERROR, and this only reports it.
     * [NwApi.connectionStates] is a `StateFlow` read — non-suspending, so taking it under [lock] keeps the
     * seam's own view and the transport's verdict from being sampled at two different instants.
     */
    internal fun formationSnapshot(): NwSeamSnapshot = lock.withLock {
        val transport = api.connectionStates.value
        val live = registry.values.associateBy { it.connId }
        NwSeamSnapshot(
            state = state.value.toString(),
            peers = peers.value.map { it.value },
            settled = _settledEndpoints.value.sorted().map { "$it(${settledProvenanceLocked(it)})" },
            links = conns.entries.sortedBy { it.key.value }.map { (connId, cs) ->
                NwLinkState(
                    connId = connId.value,
                    dialled = cs.endpoint?.id ?: INBOUND_LINK,
                    resolvedPeer = cs.resolvedPeerId?.value,
                    role = when {
                        connId in draining -> "draining"
                        connId in live -> "live"
                        else -> "unbound"
                    },
                    connState = transport[connId]?.toString() ?: "unknown",
                    framesIn = cs.inboundFrames,
                    framesOut = cs.outboundFrames,
                )
            },
            roles = _capability.value.roles.map { it.toString() },
            availability = _capability.value.availability.toString(),
        )
    }

    // ── send ────────────────────────────────────────────────────────────────────

    /**
     * The largest payload this seam will carry (#2069) — [maxFrameBytes] less the one byte of
     * [NwWire.TYPE_BYTES] the self-describing body spends on its frame type (#2425).
     *
     * The FRAME ceiling is unchanged and stays the one number enforced at both edges of the wire
     * ([encodeFrame] on send, each connection's [NwFramer] on receive), because the type byte rides
     * *inside* the payload those two agree on. What the type byte costs is therefore taken out of the
     * caller's budget rather than added to the wire — which is why it is reported as `reservedBytes`
     * on a refusal ([oversizeOrNull]) and not hidden. Widening the frame ceiling by one instead would
     * have made a maximal `:kuilt-nw` frame one byte larger than a maximal `:kuilt-stream` one.
     *
     * Publishing it is a **promise to carry** a payload of that size, not merely to refuse above it, and
     * that promise was withheld until #2134. Both `NwApi` implementations used to hand received bytes off
     * lossily — a bounded `tryEmit` on Apple, a 64-slot `DROP_OLDEST` channel on the JVM bridge — while the
     * transport delivers at most 64 KiB per receive. A 16 MiB frame is 256+ chunks against a 64-slot
     * buffer, so chunks vanished silently, the frame never completed, and a length-prefixed stream cannot
     * resynchronize after a gap. The receive path now applies real backpressure instead (the re-arm waits
     * on the consumer), so the promise is one the fabric can keep, and the TCK's
     * `payloadOfExactlyTheBudgetIsCarried` — the case that found the defect — is what holds it.
     */
    override val maxPayloadBytes: Int = maxFrameBytes - NwWire.TYPE_BYTES

    /**
     * Refuse [payload] if it cannot be framed, rather than letting [encodeFrame] throw from inside a
     * `runCatchingCancellable` whose `onFailure` means *dead link* (#2069). That is what turned one
     * mis-sized payload into an evicted healthy peer — and, when it was the last remote, a roster
     * collapsed to `{selfId}` by [evictPeerLocked]'s re-form — while the throwable was swallowed and
     * the caller was told the send had been accepted.
     *
     * Returns the refusal for the caller to raise or ignore, per the two methods' differing
     * contracts, so both read the ceiling exactly once and in the same way. The ceiling read is
     * [maxPayloadBytes] — the number this seam PUBLISHES — never [maxFrameBytes]: with a byte of the
     * frame now spent on the type discriminator the two differ, and checking the frame ceiling here
     * would accept exactly the one payload [encodeFrame] then throws on.
     */
    private fun oversizeOrNull(payload: ByteArray): PayloadTooLarge? =
        if (payload.size > maxPayloadBytes) {
            PayloadTooLarge(
                payloadBytes = payload.size,
                budgetBytes = maxPayloadBytes,
                reservedBytes = NwWire.TYPE_BYTES,
            )
        } else {
            null
        }

    override suspend fun broadcast(payload: ByteArray) {
        if (state.value is SeamState.Torn) throw SeamTorn(closedMessage)
        // Best-effort by contract: an over-budget payload is DROPPED, not reported. Every link under
        // this seam shares one ceiling, so — unlike a mesh of independently-framed links — there is no
        // subset that could still carry it, and the drop is whole rather than per link.
        if (oversizeOrNull(payload) != null) {
            log.debug { "nw.seam.broadcast.over-budget self=${selfId.value} payload=${payload.size}B budget=${maxPayloadBytes}B → dropped (best-effort)" }
            return
        }
        val frame = NwOutbox.Work.Frame(encodeFrame(NwWire.encodeData(payload), maxFrameBytes))
        // Every queue is offered the frame before any is waited for, so a peer with no room holds up only the
        // next broadcast, and only for as long as its link is moving or [stallBound] allows.
        awaitRoom(lockedThenWake { wakes -> registry.values.mapNotNull { it.cs.outbox.offer(frame, wakes) } })
    }

    /** Wait until each of [waiters] has its frame queued. `false` if a link went first. A cancelled caller waits no more. */
    private suspend fun awaitRoom(waiters: List<NwOutbox.Waiter>): Boolean = try {
        waiters.map { it.admitted.await() }.all { it }
    } finally {
        lockedThenWake { wakes -> waiters.forEach { NwOutbox.withdraw(it, wakes) } }
    }

    override suspend fun sendTo(peer: PeerId, payload: ByteArray) {
        if (state.value is SeamState.Torn) throw SeamTorn(closedMessage)
        // `registry` keys remotes only, so without this a self-send fell out as PeerNotConnected —
        // false for an id this seam's own `peers` names (#2428).
        require(peer != selfId) { "Cannot send to self — use broadcast if you intend to loop back" }
        // Addressed and reporting, per contract: an over-budget payload is refused before anything is
        // encoded or counted, so the link is never implicated. `PeerNotConnected` takes precedence for a peer
        // that is both absent and over-budget.
        oversizeOrNull(payload)?.let { oversize ->
            throw if (lock.withLock { peer in registry }) oversize else PeerNotConnected(peer)
        }
        val frame = NwOutbox.Work.Frame(encodeFrame(NwWire.encodeData(payload), maxFrameBytes))
        // Choosing the link and queueing on it are ONE step, so the dedup cannot replace the link in between and
        // leave the frame behind on the loser (#2425).
        val waiter = lockedThenWake { wakes ->
            val link = registry[peer] ?: throw PeerNotConnected(peer)
            link.cs.outbox.offer(frame, wakes)
        }
        if (!awaitRoom(listOfNotNull(waiter))) {
            if (closed.value) throw SeamTorn(closedMessage)
            throw PeerNotConnected(peer)
        }
    }

    // It could count in its receive callback. It will once it is on the shared mesh (`docs/architecture/nw-send.md`).
    override fun arrivedFrom(peer: PeerId): Long? = null

    /**
     * Waits until each peer's writer has handed over everything queued for it before this call, and then still
     * answers [FlushOutcome.Unsupported]. The transport has taken the frames, but [NwApi] does not say whether a
     * disconnect throws away what it has taken, so this never claims [FlushOutcome.Drained]. The wait is worth
     * having all the same: a [close] straight after a send loses whatever is still queued here (#4368).
     */
    override suspend fun flush(timeout: Duration): FlushOutcome = flushWithin(timeout) {
        val barriers = lockedThenWake { wakes -> registry.values.map { it.cs.outbox.barrier(wakes) } }
        val passed = barriers.map { it.reached.await() }.all { it }
        when {
            closed.value -> FlushOutcome.Failed(SeamTorn(closedMessage))
            !passed -> FlushOutcome.Failed(IllegalStateException("a link was lost with frames still queued for it"))
            else -> FlushOutcome.Unsupported
        }
    }

    /**
     * Drop a connection after a send failure or a path-loss grace expiry, evicting its peer only if it
     * is still the live link. Shares [connectionClosedLoop]'s rule via [evictPeerLocked]: a last-remote
     * loss re-forms Woven→Weaving (recoverable, #1513) rather than tearing — [incoming] stays open and
     * `NwLoom` redials. The decision is computed under [lock]; any pending grace timer for [connId] is
     * cancelled after releasing it.
     *
     * Suspending since #2425, because a connection being torn here may be one that is DRAINING — a
     * displaced link whose #1478 grace timer expired, whose send failed, or whose frame was refused — and
     * ending that drain releases the peer's ordering hold, which writes to [deliveryStage].
     */
    private suspend fun removeByConn(connId: NwConnectionId) {
        evictConn(connId)?.let { settleDrain(it) }
    }

    /** The part of [removeByConn] that does not suspend. Returns the drain the caller must still settle, if any. */
    private fun evictConn(connId: NwConnectionId): EndedDrain? {
        var verdict = "no-op"
        var graceJob: Job? = null
        var endedDrain: EndedDrain? = null
        lockedThenWake { wakes ->
            // `run` for the same reason as [connectionClosedLoop]'s: every arm removes from `conns`, so
            // every arm must reach the #2420 audit.
            run {
                graceJob = graceJobs.remove(connId)
                // #2425: the drain's link is being torn out from under it — see [connectionClosedLoop] for
                // why this cannot be left to the bound. `onGraceExpired` → here is the path that made this
                // mandatory: a grace timer armed on a now-draining connection must END the drain, not
                // orphan it.
                endedDrain = takeDrainLocked(connId, DrainOutcome.LinkLoss)
                val cs = forgetConnLocked(connId, wakes)
                if (cs == null) { verdict = "unknown-conn"; return@run }
                val peer = cs.resolvedPeerId
                if (peer == null) { verdict = "unresolved-conn"; return@run }
                if (registry[peer]?.connId != connId) {
                    verdict = "stale/loser conn for peer=${peer.value} — NOT evicting"
                    return@run
                }
                evictPeerLocked(peer)
                verdict = evictVerdict(peer)
            }
            auditRegistryLocked("removeByConn")
        }
        graceJob?.cancel()
        log.info { "nw.seam.removeByConn connId=${connId.value} self=${selfId.value}: $verdict" }
        return endedDrain
    }

    // ── close ─────────────────────────────────────────────────────────────────

    /**
     * Run [start], which starts listening or browsing, on the binding. Every start for this session goes through
     * here, so that none can follow [close]'s stops (#4374).
     *
     * Once this seam is closed it does nothing and returns, and a start in progress is cancelled: [state] says why.
     * Throws what [start] throws.
     */
    internal suspend fun startRole(start: suspend NwApi.() -> Unit) {
        val starting = scope.async(roleStarts) { api.start() }
        try {
            starting.await()
        } catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive()
            // This caller was not cancelled. So it was [close] that ended the start, or the binding, which has to say so.
            if (!closed.value) throw cancelled
            log.debug { "nw.seam.start-refused self=${selfId.value}: closed" }
        } finally {
            starting.cancel()
        }
    }

    /**
     * Hangs up and stops both roles before it returns, even if its caller is cancelled (#4378): a listener or
     * browser left running would outlive the session. So a `withTimeout` around this does not cut it short, and
     * it takes as long as the binding's calls do. See *Closing a seam* in [NwLoom].
     */
    override suspend fun close(reason: CloseReason) {
        log.debug { "nw.seam.close.requested self=${selfId.value} reason=$reason state=${state.value}" }
        // Single-shot: if a self-driven Torn (last-peer drop) already fired, this no-ops.
        if (!latchTorn(reason)) return
        try {
            withContext(NonCancellable) { releaseTransport() }
        } finally {
            // `finally`, so that a failure in there cannot leave the next weave waiting for this session.
            scope.coroutineContext.job.invokeOnCompletion { _tornDown.complete(Unit) }
        }
    }

    /**
     * What [close] owes the binding once [latchTorn] has run. Called once, by the closer that won the latch, and
     * shielded from its cancellation. So a `CancellationException` in here is the binding's own, and [lastCall]
     * lets none of them skip the calls that follow.
     */
    private suspend fun releaseTransport() {
        val targets = lockedThenWake { wakes ->
            // Every link, not only the winners in `registry`. A draining loser is a live socket this seam owns,
            // and so is a link whose hello has not arrived, which only `conns` names: the far end has our hello
            // and would list us for as long as it stayed open (#4367). The losers' bound jobs die with [scope] in
            // [latchTorn]; their ordering holds die with the [spool] the same call closes, so nothing is left to
            // release them to.
            val snapshot = registry.values.map { it.connId }.toSet() + draining.keys + conns.keys
            registry.clear()
            losses.clear()
            countsRead.clear()
            draining.clear()
            conns.keys.toList().forEach { forgetConnLocked(it, wakes) } // also lets go every sender waiting for room
            stalls.clear()
            graceJobs.clear() // scope cancellation (in latchTorn) stops the jobs; just drop the refs
            peerEndpoint.clear()
            selfEndpointIds.clear()
            _settledEndpoints.value = emptySet()
            // The roster collapse used to live HERE, one lock acquisition too late (#2648) — it is now
            // published atomically with the `Torn` latch in [latchTorn], which this method has already
            // called. Nothing replaces it: [publishLiveLocked] refuses every write from here on, so the
            // registry/conns clearing below cannot disturb the collapsed roster.
            snapshot
        }
        for (connId in targets) {
            lastCall("disconnect") { disconnect(connId) }
        }
        // Drop whatever the ordering holds were carrying (#2425). [latchTorn] has already closed the spool,
        // so there is nowhere left to deliver it; this just stops a torn seam retaining a hold's worth of
        // payloads for as long as something keeps a reference to it.
        stageMutex.withMutex { orderingHolds.clear() }
        // #1419 (I3): the seam owns the close lifecycle and holds the [api] that `NwLoom.weave` started
        // advertising + browsing on — so tearing the connections is not enough. Stop the advertiser and the
        // browser too, AFTER the connections are down. On a real device an un-stopped `NWListener`/`NWBrowser`
        // keeps the Bonjour advertiser and AWDL up after the seam closes, and its ObjC block handlers capture
        // `RealNwApi` — leaking the listener/browser/queue/`RealNwApi` per weave. `RealNwApi` already implements
        // cancel-first-then-drop for both handles (and both are documented no-ops if not started); it just was
        // never told to. Best-effort: a stop failure must not mask the close.
        //
        // A start in progress ends first (#4374): `RealNwApi` cannot be stopped halfway through one, and would put
        // its new listener in place after the stop.
        roleStarts.join()
        lastCall("stopListening") { stopListening() }
        lastCall("stopBrowsing") { stopBrowsing() }
    }

    private suspend fun lastCall(name: String, call: suspend NwApi.() -> Unit) {
        try {
            api.call()
        } catch (failure: Throwable) {
            log.debug { "nw.seam.close.$name-failed self=${selfId.value}: $failure" }
        }
    }

    /**
     * Terminal teardown, latched exactly once via [closed]. Publishes [SeamState.Torn], completes
     * [incoming] by closing the [spool], and cancels [scope] (stopping all collectors). Returns `false`
     * if teardown already ran. Since #1513 its ONLY caller is [close] — an explicit consumer close, the
     * `NwLoom.weave` timeout (which routes through [close] as [CloseReason.Unreachable]), a failed byte
     * stream, or a refused delivery. Peer loss no longer tears (it re-forms to [SeamState.Weaving] via [evictPeerLocked]).
     *
     * The terminal [NwMembership.Torn] write is taken UNDER [lock] so it serializes against the locked
     * live writer ([publishLiveLocked], which carries [evictPeerLocked]'s `Woven → Weaving` and
     * [addRemotePeer]'s `Weaving → Woven`). Without the lock, a writer could read the live roster, be
     * preempted by this write, then complete its read-then-write and **clobber terminal Torn back to
     * Weaving/Woven** — un-tearing a seam whose [incoming] is already completed and scope cancelled
     * (breaking `stateStaysTornAfterClose`). Under the lock, a writer that runs after this sees [closed] and
     * publishes nothing. The write is non-suspend, so this respects the no-suspend-under-lock rule; the
     * [closed] CAS stays outside the lock as the single-latch gate. [scope] cancellation runs after
     * releasing it.
     */
    private fun latchTorn(reason: CloseReason): Boolean {
        if (!closed.compareAndSet(expect = false, update = true)) {
            log.debug { "nw.seam.latchTorn.noop self=${selfId.value} (already torn) reason=$reason" }
            return false
        }
        log.info { "nw.seam.TORN self=${selfId.value} reason=$reason peers-were=${peers.value.map { it.value }}" }
        lock.withLock {
            // #2648: the collapse is published ATOMICALLY WITH the terminal latch, not after it. A torn
            // fabric can reach nobody, so `Seam.peers` requires the collapsed roster to be observable by
            // anyone the `Torn` write wakes. [close] used to do this in a SECOND lock acquisition after
            // this method returned, so a `state` collector resuming inline inside the write read `Torn`
            // alongside the pre-close roster — every time, not as a race (`NwCloseCollapseOrderTest`
            // measured 200 of 200). Since #4395 the two are one value, [NwMembership.Torn], whose roster
            // is this seam alone by construction: no reader can see `Torn` with the old roster, nor the
            // collapsed roster with `Woven` (`NwPeersStatePairTest`). The [closed] CAS above already
            // refuses every later live publish (see [_membership]), so the collapse is final.
            _membership.value = NwMembership.Torn(selfId, reason)
            spool.close()
        }
        scope.coroutineContext[Job]?.cancel()
        return true
    }

    /**
     * Start the seam's seven coroutines. **This block must stay LAST in the class body**, below every
     * property declaration — that position is load-bearing (#2462), not a style preference.
     *
     * ## Why
     * Kotlin runs property initialisers and `init` blocks **in declaration order**, so a coroutine
     * started from a property initialiser can only safely touch state declared *above* it. #2451 broke
     * that: it added the watchdog as `private val silenceJob = scope.launch { inboundSilenceLoop() }`
     * beside the other loops near the top of the class, and the [watchdogWake] flow the loop reads 840
     * lines below. Anything that ran the body before the constructor finished then dereferenced a `null`
     * backing field — an NPE on the JVM, a SIGSEGV on Kotlin/Native — *inside a `launch`*, so it reached
     * the scope's exception handler rather than the caller: the seam was constructed successfully with
     * its watchdog silently already dead, which is the exact failure mode #2420 exists to remove.
     *
     * ## Why this position rather than moving one declaration
     * Hoisting [watchdogWake] above the launch also fixes the instance, and leaves a **pairwise**
     * constraint standing: every launch must sit below every field it *transitively* reads, re-checked
     * on every future edit, with nothing to catch a violation — which is how the defect arrived in the
     * first place. Starting everything from one terminal `init` collapses that to a single constraint on
     * a single, obviously-terminal block, and makes the property that actually matters
     * — *nothing runs until construction is complete* — hold for a field added **anywhere** in the class.
     * (A `companion object` declares no instance state, so following this block it initialises nothing
     * and does not weaken the position.)
     *
     * `NwSeamConstructionOrderTest` is the executable half: it constructs a seam on an eager dispatcher,
     * where a launched body runs inline at the launch site, and fails on any coroutine that throws during
     * construction. A regression here reddens there deterministically.
     *
     * ## What the individual launches mean
     * The first four are `UNDISPATCHED` so all four collectors subscribe **synchronously at
     * construction** — before any `connectionOpened`/`bytes`/`close`/`state` event can be emitted
     * (subscribe-before-trigger). Moving them from mid-constructor to end-of-constructor does not weaken
     * that: no property initialiser between the two positions touches [api], so no event can be emitted
     * in the interval, and the subscription is still in place before this constructor returns.
     */
    init {
        // A frame ceiling that cannot hold the type byte would publish a zero-or-negative
        // [maxPayloadBytes] — a budget no caller can satisfy, discovered as a refusal on every send
        // rather than as a construction error. Fail fast instead.
        require(maxFrameBytes > NwWire.TYPE_BYTES) {
            "maxFrameBytes=$maxFrameBytes leaves no room for the ${NwWire.TYPE_BYTES}-byte frame type"
        }
        require(maxQueuedBytes > 0) { "maxQueuedBytes must be positive: $maxQueuedBytes" }
        require(stallBound > Duration.ZERO) { "stallBound must be positive: $stallBound" }
        scope.launch(start = CoroutineStart.UNDISPATCHED) { connectionOpenedLoop() }
        bytesReceivedLoop()
        scope.launch(start = CoroutineStart.UNDISPATCHED) { connectionClosedLoop() }
        scope.launch(start = CoroutineStart.UNDISPATCHED) { connectionStatesLoop() }
        // The single dedicated reader draining [deliveryStage] into the [spool] (#1415). Cancelled with
        // [scope] at teardown. It is the ONLY caller of [Spool.deliver], so the (possibly-suspending)
        // delivery backpressure lives here, off the shared demux loop.
        deliveryDrainLoop()
        // #1541: fold the live network-path state into [capability]. Mirrors the other collectors —
        // UNDISPATCHED so it subscribes (and reads the current path value) synchronously at construction,
        // and cancelled with [scope] on [close]/[latchTorn].
        scope.launch(start = CoroutineStart.UNDISPATCHED) { pathStateLoop() }
        // #2420: the wedge watchdog. Deliberately NOT UNDISPATCHED — it subscribes to nothing, so there is
        // no subscribe-before-trigger obligation to honour, and its first act is a park. Cancelled with
        // [scope]. This is the launch #2462 was: on a real (or otherwise eager) dispatcher its body could
        // run before [watchdogWake] existed.
        scope.launch { inboundSilenceLoop() }
    }

    internal companion object {
        /** How a link the far end opened is named in a diagnostic — it carries no dialled endpoint. */
        const val INBOUND_LINK: String = "<inbound>"

        /** Default grace given a path-lost (`ready → waiting`) connection to recover before the seam tears it (#1478). */
        val DEFAULT_WOVEN_PATH_GRACE: Duration = 10.seconds

        /** Default limit on what may wait for one peer (#4368). A starting value to tune, not a derived one. */
        const val DEFAULT_MAX_QUEUED_BYTES: Int = 4 * 1024 * 1024

        /**
         * Default time a link may take none of what it is offered before its peer counts as stalled (#4368). A
         * starting value to tune, not a derived one. No reading speed is known to be enough to be kept (#4546).
         */
        val DEFAULT_STALL_BOUND: Duration = 10.seconds

        /**
         * Default time a replaced link may hold back the link that replaced it, in all (#4368). A starting value to
         * tune, not a derived one.
         */
        val DEFAULT_REPLACEMENT_BOUND: Duration = 30.seconds

        /**
         * The longest a peer that keeps stalling is refused for, and how long it must then go without a stall to
         * start again from [stallBound] (#4368).
         */
        val MAX_STALL_BACK_OFF: Duration = 2.minutes

        /** The most a writer hands the transport at once, so that a large frame shows progress as it goes (#4368). */
        const val MAX_WRITE_BYTES: Int = 64 * 1024

        /**
         * Default zombie-link backstop for the displacement drain (#2425).
         *
         * It is deliberately NOT the mechanism: the healthy path ends in-band on the remote's
         * [NwFrameType.Goodbye], milliseconds after the swap, with no timer consulted at all. This only
         * bounds the pathological case — a link that has stopped delivering in the drained direction and
         * will never produce that goodbye.
         *
         * Two seconds, because the drain holds two things open while it runs: a socket, and the peer's
         * receiver ordering hold. Frame-scale transport hiccups are milliseconds, so this never truncates a
         * real drain; and it is a small fraction of the ~8 s bound a consuming application applies to
         * formation (#2425), so a zombie link cannot consume a meaningful share of that budget.
         */
        val DEFAULT_DRAIN_BOUND: Duration = 2.seconds

        /**
         * Default depth of a peer's receiver ordering hold (#2425) — the same shape as
         * [DELIVERY_STAGING_CAPACITY], because it absorbs the same kind of transient: how far the live link
         * may run ahead of a drained link's tail before the seam gives up on ordering the two.
         *
         * Bounded, never unbounded. Backpressuring at the bound is the one option that is not available —
         * it would suspend the shared demux loop on a release only that loop can perform.
         */
        const val DEFAULT_ORDERING_HOLD_CAPACITY: Int = DeliveryPolicy.DEFAULT_CAPACITY

        /**
         * Default sweep interval for the wedge watchdog (#2420).
         *
         * With [SILENT_SWEEPS_TO_WARN] the reported silence is at least one interval and at most two, so
         * the `nw.seam.inbound-silent` WARN lands between 3 s and 6 s after a link settles quiet. That is
         * chosen to fall STRICTLY INSIDE the ~8 s bound a consuming application applies to formation today
         * (#2425), so the fabric's own account of the link is already in the trail when the consumer's
         * WARN fires, and the two can be read as one story rather than correlated by guesswork. It is a
         * LOGGING cadence and nothing else: the watchdog never tears, redials or otherwise acts, so it
         * cannot race that bound however it is set.
         */
        val DEFAULT_INBOUND_SILENCE_PROBE: Duration = 3.seconds

        /**
         * Consecutive silent watchdog sweeps before `nw.seam.inbound-silent` fires.
         *
         * Two, not one, because a connection settles part-way through a sweep interval: the first sweep
         * after it settles covers a window that began before the link existed, so reporting on it would
         * claim a silence the seam cannot vouch for. Two makes the claim sound — the reported silence is
         * in `[probe, 2 × probe)` — which is why the message says `silent-for>=<probe>` rather than a
         * number it would have to compute from a clock it does not have.
         */
        const val SILENT_SWEEPS_TO_WARN: Int = 2

        /**
         * Depth of the [deliveryStage] staging channel (#1415) — the headroom by which the shared demux loop
         * may run ahead of a slow local consumer before backpressure reaches reads. Bounded (never unbounded,
         * which would be a contract violation); sized to the [spool]'s default capacity so a transient consumer
         * stall of up to a spool's worth of frames is absorbed without touching the shared receive loop.
         */
        const val DELIVERY_STAGING_CAPACITY: Int = DeliveryPolicy.DEFAULT_CAPACITY

        /**
         * Upper bound on the [tombstones] FIFO of recently-removed connIds (#1528). A late/buffered frame
         * races its connection's eviction by at most a handful of milliseconds, so retaining the last
         * [TOMBSTONE_CAP] removed connIds is far more than enough to catch every in-flight straggler while
         * keeping the set from growing without bound on a long-lived, churny seam.
         */
        const val TOMBSTONE_CAP: Int = 1024
    }
}
