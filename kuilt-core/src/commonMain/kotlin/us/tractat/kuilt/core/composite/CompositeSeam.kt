package us.tractat.kuilt.core.composite

import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import us.tractat.kuilt.core.CloseReason
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.FabricAvailability
import us.tractat.kuilt.core.FlushOutcome
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.PayloadTooLarge
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.PeerNotConnected
import us.tractat.kuilt.core.PlyId
import us.tractat.kuilt.core.PumpFailure
import us.tractat.kuilt.core.PumpVerdict
import us.tractat.kuilt.core.Reach
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.SeamStateGate
import us.tractat.kuilt.core.Spool
import us.tractat.kuilt.core.Swatch
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.core.TransportRole
import us.tractat.kuilt.core.fabric.Claim
import us.tractat.kuilt.core.flushAll
import us.tractat.kuilt.core.flushBelow
import us.tractat.kuilt.core.internal.NO_PLY
import us.tractat.kuilt.core.internal.best
import us.tractat.kuilt.core.internal.least
import us.tractat.kuilt.core.pumpIn
import kotlin.coroutines.CoroutineContext
import kotlin.random.Random
import kotlin.time.Duration

/**
 * One ply woven by [CompositeLoom] before `weave()` returns: its [id], the woven [seam], and the
 * static [roles] of the [Loom] that wove it.
 *
 * [roles] travels with the seam rather than being looked up from the desired set later, because the
 * desired set is caller-mutable and `weave` suspends — see [CompositeLoom.weave] and, for why the
 * capability fold must not read anything live, `CompositeSeam.publishCapability`.
 */
internal class InitialPly(
    val id: PlyId,
    val seam: Seam,
    val roles: Set<TransportRole>,
)

/**
 * **Diagnostic only.** One `PlyFrame.Hello` that `CompositeSeam` refused: the link it came on, the composite id it
 * claimed, and why (#1815).
 *
 * A refused hello is dropped, and but for [Reason.FULL] not reported through `onPlyFailure`: a peer's bad input is not
 * this ply's failure. `:kuilt-core` is logger-free, so this record stands in for the debug line. Without it a refusal looks
 * just like a hello that never came.
 *
 * @property plyId the ply the frame came on.
 * @property transportId the fabric's word for who sent it, and so the only thing here worth naming an attacker by.
 * @property claimed the composite id the sender claimed and did not get.
 * @property reason which rule refused it.
 */
internal class RefusedHello(
    val plyId: PlyId,
    val transportId: PeerId,
    val claimed: PeerId,
    val reason: Reason,
) {
    internal enum class Reason {
        /** `PeerId("")`, which would reach `peers` and everyone who takes a peer id for a key. */
        EMPTY,

        /** The composite's own `selfId`. `peers` holds it already, so the link would be in use and nobody would see it. */
        SELF,

        /**
         * Another id than the link's far end gave before, or another run under the same name for the link. Several links to one
         * composite id are what a composite is for, and are not refused.
         */
        REBIND,

        /** As many far ends are known as a composite keeps, and every one of their links is up. */
        FULL,
    }
}

/**
 * **Diagnostic only.** A consistent snapshot of the three things `CompositeSeam.publishPeers` folds,
 * taken under one lock acquisition. Produced by `CompositeSeam.peersStrandOrNull` for the real-threaded
 * concurrency probes' on-timeout report (#1784); no library code consumes it.
 *
 * @property idMap the links in use: `(plyId, transport peer) → composite peer`, for each far end that has said our name back.
 * @property livePlies the plies still attached — `close()` clears these with their links.
 * @property wouldPublish what a recompute would publish *right now*, from the real fold — whose inputs are
 *   each ply's MIRRORED peer set, not a live seam read (#1784). Compare against `Seam.peers`: a peer here
 *   but not there means a recompute is owed; the publish is serialised, so a persistent gap is a lost
 *   trigger or a dead writer, never a lost publish.
 * @property refusedHellos the last [RefusedHello] on each live link. **Not** a fold input. It is here because a refusal is
 *   otherwise indistinguishable from a hello that never came (#1815).
 * @property refusedHelloCount every refusal since this seam was woven.
 * @property links every link and every count, in words. See [PlyLinkTable.describe].
 */
internal class PeersStrand(
    val idMap: Map<Pair<PlyId, PeerId>, PeerId>,
    val livePlies: Set<PlyId>,
    val wouldPublish: Set<PeerId>,
    val refusedHellos: List<RefusedHello>,
    val refusedHelloCount: Long,
    val links: String,
)

/**
 * The composite `Seam` woven by [CompositeLoom]. Presents a single peer set,
 * `incoming` flow, and send surface over a set of constituent plies that may
 * change while the session is live.
 *
 * **Dynamic plies:** [initial] is the set woven by [CompositeLoom] before
 * `weave()` returns. Thereafter the composite collects [desired] and reconciles:
 * a [PlyId] that appears is woven and attached; one that disappears is closed and
 * detached. The static (fixed-list) case is the degenerate one where [desired]
 * never changes after its first value.
 *
 * **Identity:** Each peer mints a composite [selfId] once from [initial] and never
 * recomputes it, so it is stable across attach/detach. The two ends of each link say a [PlyFrame.Hello] to each other
 * before it is used, so each knows who is there and that it listens ([PlyLinkTable]).
 *
 * **Send:** each ply's connection to each peer is a [PlyLink], with a queue and one writer coroutine.
 * [broadcast] queues a [PlyFrame.Data] on every link in use, with each peer's own next number. [sendTo] queues
 * one on every link that reaches its peer. The writers hand the frames over by `Seam.sendTo`, so a stalled ply
 * holds up its own writer and no other.
 *
 * **A call returns once one ply has taken the frame for each recipient** (#4518). The other copies stay
 * queued: nothing can withdraw them after that, and nobody is told if one fails. A call also waits for
 * room when a queue is full ([PlyLink.MAX_QUEUED_BYTES]). [flush] waits for every copy. Cancelling a call
 * withdraws the copies that no ply has taken yet.
 *
 * **Receive:** the [PlyLinkTable] puts each peer's frames in order, keeps one copy of each, and decides when to stop
 * waiting for one. The payloads come out of [incoming] through one coroutine, the [deliverer]. A frame that cannot be
 * processed — a malformed [PlyFrame] from a peer being the reachable case — is **dropped and reported**
 * through [onPlyFailure] (see [attachPly], #1788). An [Error] from processing or reporting
 * escapes and fails the pump, as in [pumpIn].
 *
 * **Thread-safety.** This type is correct under a *multi-threaded* dispatcher — the
 * injected [dispatcher] is only the scope for the internal coroutines (the reconcile,
 * rollup, link-writer, per-ply inbound and peers pumps); it is **not** a mutual-exclusion
 * mechanism. The mutable state shared between caller threads (`broadcast`/`sendTo`) and
 * those pumps — the live-ply map, the [PlyLinkTable], and the frames on their way to the app — is guarded by a single [reentrantLock]. The terminal
 * lifecycle runs through a [SeamStateGate]: the rollup pump publishes the derived aggregate via
 * `update()` and [close] latches `Torn` via `tear()` (single-shot, subsuming the old `closed` atomic),
 * so no in-flight rollup write can clobber the terminal state and teardown ordering is irrelevant to
 * state correctness. Suspending ply calls (`Seam.broadcast`/`sendTo`/`close`) are NEVER invoked while
 * the lock is held. A send takes its number and its place in every queue under one hold of the lock, so
 * overlapping calls go out in one order on every link, and only the writers call the plies.
 *
 * **Each derived flow has exactly one writer.** [state], [capability] and [peers] are all
 * *snapshot-then-publish* over lock-guarded state, and the publish cannot happen under the lock (emitting
 * to a `StateFlow` can resume an unconfined collector inline, running consumer code under a lock this class
 * treats as non-reentrant). Snapshots are totally ordered by the lock; publishes are not — so each strand
 * needs a serialising writer or a stale publish lands last and, with no periodic backstop, wedges the flow
 * permanently. All three now have one: [SeamStateGate] for [state] (#1135), [capabilityWriter] for
 * [capability] (#1712), [peersWriter] for [peers] (#1784). The writer is only half of it: each fold must
 * also read **mirrored** [PlyHandle] fields rather than a live foreign `StateFlow`, or a suppressed
 * `StateFlow` delivery loses the *trigger* and there is no request for a writer to serialise — see
 * [publishCapability] and [publishPeers].
 *
 * **Inbound backpressure.** Application payloads are delivered through a [Spool] whose
 * capacity and overflow behaviour are governed by [policy] (default [DeliveryPolicy.Reliable]).
 * The unbounded `Channel.UNLIMITED` inbox is gone; unbounded inbound queues are structurally
 * unrepresentable per the fabric-backpressure epic. [Spool.deliver] is called OUTSIDE the lock
 * — it may suspend under a SUSPEND-overflow policy, and a [reentrantLock] must never be held
 * across a suspension point. Only the [deliverer] calls it, so one sender's frames come out
 * in order. While the app is slow and the spool is full, every pump that has brought something waits.
 *
 * @param policy Governs the inbound [Spool]'s capacity and overflow behaviour.
 *   Defaults to [DeliveryPolicy.Reliable] (bounded, backpressured, lossless).
 * @param dispatcher The scope for the seam's internal coroutines (scheduling only — see the
 *   thread-safety note above). Production callers pass `Dispatchers.Default`; test callers
 *   pass a dispatcher derived from the test scheduler so the seam's pumps share the same
 *   virtual clock as the test, driving reconciliation eagerly.
 * @param onPlyFailure Raised whenever one ply fails to attach, detach, or process an inbound frame —
 *   see [reconcile], [attachPly] and [PlyReconcileException]. Best-effort and non-suspending; defaults
 *   to a silent absorb. An [Error] from a ply or this callback escapes without being reported.
 * @param random Where this composite's run and its names for its links come from. Read under the lock.
 */
internal class CompositeSeam(
    initial: List<InitialPly>,
    private val rendezvous: Rendezvous,
    private val desired: StateFlow<List<Pair<PlyId, Loom>>>,
    private val dispatcher: CoroutineContext = Dispatchers.Default,
    private val policy: DeliveryPolicy = DeliveryPolicy.Reliable,
    private val onPlyFailure: (PlyReconcileException) -> Unit = {},
    private val random: Random = Random.Default,
) : Seam {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)

    // Single lock guarding `live` and `links`. Every read and mutation
    // of those happens under it; suspending ply calls are always done OUTSIDE it (snapshot
    // under the lock, act after releasing).
    private val lock = reentrantLock()

    // The rendezvous's chosen id, or else minted once from the initial set; never recomputed, so it
    // survives ply churn.
    override val selfId: PeerId = rendezvous.selfId ?: mintCompositeId(initial, random)

    init {
        require(selfId.fitsAHello()) { "a composite's id is at most ${PlyFrame.MAX_ID_BYTES} bytes of UTF-8" }
    }

    private val links = PlyLinkTable(selfId, run = nonZero(random), newName = { nonZero(random) }, lists = ::listsLocked) // Guarded by [lock].

    // Terminal-latching state holder. The rollup pump feeds derived aggregates through update():
    // a fully-degraded composite (empty OR every ply torn) publishes recoverable Weaving and reverts
    // to Woven when a ply re-attaches (#1367). close() latches the unconditionally-terminal Torn via
    // tear() (single-shot) — the only producer of Torn here, so no derived/revivable Torn exists.
    private val stateGate = SeamStateGate(SeamState.Weaving)
    override val state: StateFlow<SeamState> = stateGate.state

    /**
     * Whether [state] may say [SeamState.Woven]. Once set it stays.
     *
     * `Woven` says that a broadcast is carried to the peers of now. A peer that a ply lists already is not one of this
     * seam's [peers] until it has answered a hello, so for that round trip a broadcast would miss everybody there. This is
     * set when the first link comes into use, or when a ply is up and no ply lists anybody ([awaitAlone]). A peer that
     * comes later does not take it back: it is in [peers] one round trip after its ply lists it.
     */
    private val opened = MutableStateFlow(false)

    private val _plies = MutableStateFlow<Map<PlyId, SeamState>>(emptyMap())
    override val plies: StateFlow<Map<PlyId, SeamState>> = _plies.asStateFlow()

    /**
     * The **tightest** budget across the plies a send would actually reach, less this seam's own
     * [PlyFrame.Data] header (#2058).
     *
     * Both halves are load-bearing, and they fail differently. One payload is
     * handed to *every* such ply, on a [broadcast] and on a [sendTo] alike, so a frame that overflows one ply is over budget for this seam; hence the
     * minimum. And the header is paid on every send, so its bytes come out of the caller's
     * allowance rather than being added to the wire.
     *
     * **The target set is `live` *minus torn*** — not
     * `live` alone. A torn ply refuses every frame. A ply is never detached because it tore: only a [desired] change detaches one,
     * so a self-torn ply sits in [live] until the consumer re-reconciles, and counting it would peg
     * the published budget to a transport this seam can no longer put a byte on — permanently, for a
     * ply the consumer never removes. (Contrast [reachablePeersLocked], which deliberately does
     * *not* screen a torn ply: there the mirrored roster of a conforming torn seam is already empty,
     * so the screen would be redundant. Here a torn ply's *ceiling* is as real a number as any, and
     * that is exactly why it has to be excluded.)
     *
     * A ply that names no ceiling is **skipped** rather than collapsing the answer to `null`, the
     * call [us.tractat.kuilt.core.fabric.MeshSeam] already makes across its links: `null` means
     * "unknown", so a bond of one bounded and one unknown ply is still bounded by what it does know.
     * A composite with no reachable ply — or none that names a ceiling — reports `null`, because
     * there is nothing to be bounded by. Floored at zero, so a ply tighter than the header
     * publishes `0` rather than a negative budget.
     *
     * **Recomputed, never captured.** Unlike every other decorator in #2058 this seam's ply set is
     * live, so the number moves as plies attach, tear and detach. Read it per send.
     *
     * The ply handles are snapshotted under [lock] and both their state and their budgets read
     * **outside** it. A ply's seam is foreign code, and this class runs none under the lock
     * but the two getters that [listsLocked] names. Unlike [publishCapability] / [publishPeers] there is no mirrored field
     * to read instead and no writer to serialise: this is a pull, evaluated on demand, with no
     * [StateFlow] whose trigger could be lost. (Which is also why it reads the seam's live `state`
     * rather than [PlyHandle.state] — the mirror exists to give those folds a trigger, and this fold
     * needs none.)
     */
    override val maxPayloadBytes: Int?
        get() {
            val targets = lock.withLock { live.values.toList() }
            val tightest = targets
                .filter { it.seam.state.value !is SeamState.Torn }
                .mapNotNull { it.seam.maxPayloadBytes }
                .minOrNull() ?: return null
            return (tightest - PlyFrame.DATA_HEADER_BYTES).coerceAtLeast(0)
        }

    // Live capability rollup: the union of the constituent Looms' roles (captured per ply at attach) for
    // currently-Woven plies, folded with those plies' announced Seam availabilities. Seeded roleless/Unknown
    // — before the first recomputeCapability() no ply has been consulted, so a confident verdict here would
    // be a fabrication for the whole pre-recompute window (#1712).
    private val _capability = MutableStateFlow(
        leastOf(emptyList(), FabricAvailability.Unknown("composite capability not yet computed"), Claim.No(NO_PLY)),
    )
    override val capability: StateFlow<TransportCapability> = _capability.asStateFlow()

    // Recompute requests, drained by the single [capabilityWriter] coroutine. CONFLATED because every
    // recompute reads current state, so only the latest request matters and a burst may collapse.
    // This is the single-writer serialisation that keeps snapshot→publish atomic — see [publishCapability].
    private val capabilityRecomputes = Channel<Unit>(Channel.CONFLATED)

    private val _peers = MutableStateFlow(setOf(selfId))
    override val peers: StateFlow<Set<PeerId>> = _peers.asStateFlow()

    // Peers recompute requests, drained by the single [peersWriter] coroutine. CONFLATED for the same
    // reason as [capabilityRecomputes]: every recompute reads current state, so only the latest request
    // matters. This is the single-writer serialisation that keeps snapshot→publish atomic — see
    // [publishPeers] (#1784).
    private val peersRecomputes = Channel<Unit>(Channel.CONFLATED)

    /**
     * Frames accepted, and on their way to the app in this order. Guarded by [lock], and appended to in the hold that
     * accepted them, so two pumps cannot swap what they let go of (#4533).
     *
     * One coroutine, the [deliverer], hands them over. A hand-over may suspend, so it cannot be made under [lock], and a
     * ply that is detached must not take with it what it had brought. What lets a frame go is not always another frame,
     * either: it may be a peer that leaves, which the peers pump sees, and that pump must not wait (#1784).
     */
    private val accepted = ArrayDeque<Pair<Swatch, Handover>>()
    private val deliveries = Channel<Unit>(Channel.CONFLATED)

    /** What one event let go of, for the app. An inbound pump waits for it, so a slow app slows every ply down. */
    private class Handover(val plyId: PlyId, var left: Int, val awaited: Boolean) {
        /** Fails if a hand-over did. */
        val done = CompletableDeferred<Unit>()
    }

    private val spool = Spool<Swatch>(policy)
    override val incoming: Flow<Swatch> = spool.incoming

    // PlyId -> live ply, in the order they were attached. Guarded by [lock].
    private val live = LinkedHashMap<PlyId, PlyHandle>()

    /**
     * One live ply, and the complete set of inputs the [capability] rollup and the [peers] fold read —
     * nothing either fold reads lives anywhere else.
     *
     * [state], [capability] and [transportPeers] are **mirrored**: the values this ply's own pumps last
     * *delivered*, never a live re-read of [seam]. All three are guarded by [lock] and written only by this
     * ply's pumps in [attachPly]. [roles] is captured **once at attach** and immutable thereafter — a ply's
     * medium does not change under it, so its Loom's roles are static by contract and there is nothing to
     * re-read.
     *
     * See [publishCapability] for why the capability fold must read only these, and never the seam, the
     * [Loom], or the caller-mutable desired set; [publishPeers] applies the identical argument to the peers
     * fold, which is why [transportPeers] exists at all rather than the fold re-reading `seam.peers.value`.
     */
    private class PlyHandle(
        val seam: Seam,
        val job: Job,
        val roles: Set<TransportRole>,
        var state: SeamState,
        var capability: TransportCapability,
        var transportPeers: Set<PeerId>,
        /** Where this ply's link writers run. */
        val scope: CoroutineScope,
    )

    /** Hands [accepted] to the app, one at a time. Ends with [scope]. */
    private val deliverer: Job

    // The SINGLE capability writer. Every snapshot→publish pair runs here, so no two can interleave and
    // no stale publish can land last (#1712). NOT a `limitedParallelism(1)` confinement crutch — this is
    // the dedicated-writer-draining-a-Channel pattern, and it owns the whole read-modify-write, not just
    // the write. Dies with [scope] on close.
    private val capabilityWriter: Job

    // The SINGLE peers writer — the identical pattern, for the identical reason, on the third strand of the
    // same class (#1784; `state` was fixed by [SeamStateGate] in #1135 and `capability` by
    // [capabilityWriter] in #1712). Unlike [capabilityWriter] it is NOT left to die with [scope]:
    // [collapseAndTear] cancelAndJoins it first, because [_peers] has no gate to make a late publish a no-op
    // (#1816).
    private val peersWriter: Job

    init {
        // Started FIRST, and from `init` rather than a property initializer, so that "before any ply
        // attaches" is enforced by statement order here instead of by this property happening to be
        // declared below every field publishCapability touches — a declaration reorder must not be able
        // to make the writer observe an uninitialised field.
        //
        // UNGUARDED BY DESIGN, AND THAT IS A CONSTRAINT ON THE BODY, NOT AN OVERSIGHT: no consumer-authored
        // call may enter this loop. An escaping throw kills the flow's ONLY writer, and because [scope] is a
        // SupervisorJob nothing else dies and nothing restarts it — [capability] then freezes at its last
        // value for the life of the seam with a lone stderr trace, the silent-death mode `4f93c843` had to
        // guard the reconcile pump against. Safe today precisely because [publishCapability] folds mirrored
        // handle state and makes no foreign call; keep it that way rather than adding a catch.
        capabilityWriter = scope.launch {
            for (request in capabilityRecomputes) publishCapability()
        }

        // Same contract, same ordering argument: started before any ply attaches, so no pump can enqueue a
        // recompute request that has no writer to drain it. The no-consumer-call constraint above applies
        // identically here — [publishPeers] folds mirrored state only.
        peersWriter = scope.launch {
            for (request in peersRecomputes) publishPeers()
        }

        deliverer = scope.launch(CoroutineName("composite-deliverer")) {
            for (request in deliveries) deliverAccepted()
        }

        // Aggregate state is derived from the per-ply map: any ply Woven => Woven, else Weaving
        // (empty or all-torn are both recoverable Weaving, #1367), and Weaving until [opened]. A derived write via update():
        // no-ops once close() has latched the terminal Torn, so a late rollup can never clobber it.
        //
        // NOT a [pumpIn], and for the same reason [capabilityWriter] above is unguarded: both ends are
        // ours. `_plies` and [opened] are this class's own [MutableStateFlow]s, which cannot fail their collectors, and
        // neither `rollup` nor `SeamStateGate.update` makes a foreign call. That is a constraint on this
        // body, not an oversight — adding a guard here would absorb OUR bugs, which is a different and
        // worse trade than absorbing a consumer's.
        combine(_plies, opened) { plies, open -> if (open) rollup(plies.values) else SeamState.Weaving }
            .onEach(stateGate::update)
            .launchIn(scope)

        // Seed the initial plies (already woven by CompositeLoom, which captured each one's Loom roles
        // from the same snapshot it wove the seam from — see [InitialPly]). attachPly's registered/declined
        // verdict is trivially "registered" here: `state` cannot be Torn before the constructor returns.
        initial.forEach { ply -> attachPly(ply.id, ply.seam, ply.roles) }

        // After the initial plies are there, or it could find nobody because it has not looked at all of them.
        scope.launch {
            val alone = launch { awaitAlone() }
            opened.first { it }
            alone.cancel()
        }

        // Reconcile on every desired-set change. The first emission equals the
        // initial set, so it produces no attach/detach.
        //
        // [desired] is handed to [CompositeLoom] by the CONSUMER, so it is a foreign flow like any ply's,
        // and a throw from the flow itself ends this collector — the seam then never attaches or detaches
        // another ply, and on Kotlin/Native the throw aborts the process (#1788). [reconcile]'s own body
        // isolates ordinary failures per ply; [Error] escapes. The upstream guard is the
        // same one either way.
        desired.pumpIn(scope, ::absorbDesiredFailure, "composite-desired") { reconcile(it) }
    }

    /**
     * The [desired] pump's failure sink: absorb, because there is no honest report to make and the
     * resulting state is one the contract already allows.
     *
     * [onPlyFailure] is a **per-ply** signal by construction — [PlyReconcileException] carries a [PlyId] —
     * and a failure of the desired-set flow belongs to no ply. Inventing one would be a false report on a
     * consumer's own logger, which is the mistake [PlyReconcileException.Phase.SALVAGE] exists to avoid,
     * and `:kuilt-core` is logger-free by contract so there is no other channel here.
     *
     * Absorbing is not merely the least-bad option. A dead [desired] pump leaves the composite running its
     * current ply set forever, which is **behaviourally identical** to a `StateFlow` that simply stops
     * emitting — an in-contract state a consumer is entitled to produce deliberately. Contrast a ply's
     * pumps, where a dead pump leaves the composite folding a value it *believes* is live.
     *
     * A seam-level failure channel would let this be reported rather than inferred; that is #2558, and is
     * a bigger decision than this fix.
     */
    @Suppress("UNUSED_PARAMETER")
    private fun absorbDesiredFailure(half: PumpFailure, failure: Throwable): PumpVerdict {
        // Deliberately reports nothing — see the KDoc. Named rather than a `{ _, _ -> }` at the call site so
        // the absorption has somewhere to be argued and cannot be read as an oversight. CONTINUE: one
        // failed reconcile is isolated per ply, so the next desired set is still worth applying.
        return PumpVerdict.CONTINUE
    }

    /**
     * The per-ply pump failure sink: report through [onPlyFailure] with [id], preserving which half died.
     *
     * [PumpFailure.UPSTREAM] maps to [PlyReconcileException.Phase.PUMP_ENDED] rather than folding into one
     * phase, because "that strand of this ply will never update again" and "one delivery was lost" are not
     * degrees of the same event, and only the reporter can still tell them apart.
     */
    private fun plyPumpFailure(id: PlyId): (PumpFailure, Throwable) -> PumpVerdict = { half, failure ->
        val phase = when (half) {
            PumpFailure.ITEM -> PlyReconcileException.Phase.PUMP
            PumpFailure.UPSTREAM -> PlyReconcileException.Phase.PUMP_ENDED
        }
        raisePlyFailure(id, phase, failure)
        // Each item is the ply's latest whole value, not a delta, so the next one repairs what this one
        // failed to mirror.
        PumpVerdict.CONTINUE
    }

    /**
     * Reconcile the live ply set against [desiredSet]: detach what is no longer desired, weave and attach
     * what newly is.
     *
     * ### Ordinary failures must not escape (#1784)
     * It runs on the seam's **single long-lived reconcile collector** (`desired.onEach { reconcile(it) }`
     * in `init`), and every ply call it makes — `Loom.capability()`, `Loom.weave()`, the ply `Seam`'s
     * `close()` — is *consumer-authored*. An escaping exception cancels that collector, and because
     * [scope] is a [SupervisorJob] it takes nothing with it and nothing restarts it: the seam never
     * attaches or detaches a ply again, while `state` stays cheerfully `Woven` and [plies] keeps reporting
     * the stale set. Nothing observable says reconciliation has stopped — the whole trace is a stack trace
     * on stderr, which is exactly how it survived (a *passing* `CompositeSeamCloseTornConcurrencyTest` run
     * emitted ~3,100 of them). A `Loom` is consumer-authored; a library that stops reconciling forever
     * because one consumer's `weave` threw is the defect, not the consumer.
     *
     * So each ply is guarded **independently**: one failure neither stops its siblings in the same pass
     * nor reaches the collector, and it is raised through [onPlyFailure] with the ply's identity and the
     * exception rather than absorbed in silence. An [Error] is rethrown before reporting or checking
     * cancellation, even when cleanup runs after the owner was cancelled, just as in [pumpIn].
     *
     * ### `runCatchingCancellable` is not enough — the callee's OWN cancellation (#1784)
     * The guard here deliberately catches [Throwable] and then re-checks *this* coroutine, rather than
     * using `runCatchingCancellable`. That helper rethrows **every**
     * [kotlin.coroutines.cancellation.CancellationException], including one the callee threw of its own
     * accord rather than one signalling this coroutine's cancellation — and the natural way to write a
     * dialling `Loom` is `withTimeout(dialTimeout) { dial(rendezvous) }`. `withTimeout` throws
     * `TimeoutCancellationException` (a `CancellationException`) **to its caller**, without cancelling
     * that caller's job. Rethrown from here it escapes the collector on a live, non-`Torn` composite, and
     * because the escaping throwable *is* a `CancellationException` the collector is **cancelled, not
     * failed**: [onPlyFailure] is never invoked and there is not even a stack trace on stderr. That is
     * this very defect with its one remaining diagnostic thread cut — a dial timeout being the single
     * likeliest way a ply fails to come up.
     *
     * `currentCoroutineContext().ensureActive()` is the discriminator: it rethrows this job's own
     * cancellation when the coroutine really was cancelled (structured concurrency preserved) and falls
     * through otherwise, so a fabric's dial timeout becomes an ordinary ply failure. `NwLoom` in
     * `:kuilt-nw` defuses its own timeout by converting it to a plain `NwUnreachableException`, but that
     * is one fabric's convention; `Loom.weave` is consumer-authored and this class's whole premise is
     * surviving whatever a consumer's `Loom` does. (The obligation is now stated on `Loom.weave` too —
     * a convention only one fabric knows about is not a convention.)
     *
     * ### A failed ply is retried, not blacklisted
     * A ply that fails to attach is simply left un-live, so the next [desired] emission tries it again. A
     * failure ledger would need an invalidation rule and every plausible rule wedges — a fabric that is
     * merely unavailable *right now* (radio off, permission not yet granted) would be locked out of the
     * composite forever. Retrying cannot spin either: [desired] is a `StateFlow`, so a retry needs a *new*
     * desired value, not merely a failed ply.
     */
    private suspend fun reconcile(desiredSet: List<Pair<PlyId, Loom>>) {
        val desiredIds = desiredSet.map { it.first }.toSet()
        // Detach: live plies no longer desired.
        val liveIds = lock.withLock { live.keys.toList() }
        for (id in liveIds) {
            if (id in desiredIds) continue
            try {
                detachPly(id)
            } catch (error: Error) {
                throw error
            } catch (failure: Throwable) {
                // Genuinely our own cancellation → rethrow; anything else (including a
                // CancellationException the callee minted itself) is this ply's failure. See the KDoc.
                currentCoroutineContext().ensureActive()
                raisePlyFailure(id, PlyReconcileException.Phase.DETACH, failure)
            }
        }
        // Attach: desired plies not yet live — weave their loom now.
        for ((id, loom) in desiredSet) {
            if (lock.withLock { id in live }) continue
            // Read the terminal state AFTER the `live` check, and per ply — the order is the correctness
            // argument, not a style choice. [close] latches `Torn` BEFORE it takes [lock] to drain `live`,
            // so `live`'s lock release happens-before this read: a ply that looks un-live *because of that
            // drain* is guaranteed to observe `Torn` here, and the pass stops. Reading the two the other
            // way round would let a stale not-`Torn` read pair with a post-drain `live` read.
            //
            // This is the cheap outer guard, not the safety net — [attachPly] fuses the same check with the
            // registration, so dropping this one would not corrupt state. It would mean actually dialling a
            // fresh transport (a socket, a radio) for a seam already dead, only to close it again; before
            // BOTH checks existed the pass re-wove the entire desired set onto the corpse (#1784).
            if (state.value is SeamState.Torn) return
            try {
                attachDesiredPly(id, loom)
            } catch (error: Error) {
                throw error
            } catch (failure: Throwable) {
                // Genuinely our own cancellation → rethrow; anything else (including a
                // CancellationException the callee minted itself — a dial `withTimeout` is the common
                // case) is this ply's failure. See the KDoc.
                currentCoroutineContext().ensureActive()
                raisePlyFailure(id, PlyReconcileException.Phase.ATTACH, failure)
                // attachPly registers the handle BEFORE launching its pumps, so a throw partway through
                // can leave a half-built ply in `live`. Purge it — itself best-effort, since the purge
                // closes a consumer seam — so the next emission retries from a clean slate.
                try {
                    detachPly(id)
                } catch (error: Error) {
                    throw error
                } catch (_: Throwable) {
                    // Same discriminator; the purge's own failure is already reported by [detachPly].
                    currentCoroutineContext().ensureActive()
                }
            }
        }
    }

    /**
     * Weave one newly-desired ply and attach it.
     *
     * Roles are read from the [Loom] **before** weaving. The order is load-bearing: both calls are
     * consumer-authored and either may throw, and reading roles first leaves a throwing `capability()` no
     * already-woven transport to orphan. Roles are static by contract, so one read is the whole story and
     * the capability fold never calls back into the [Loom] (#1712).
     *
     * `weave` suspends, so [close] may latch the terminal `Torn` and drain `live` while it runs. The
     * freshly woven seam is then **closed rather than attached**: [close] is single-shot and has already
     * returned, so a ply attached after it is a live transport nothing will ever tear down. That window is
     * not theoretical — [close] cancels the reconcile collector *asynchronously*, and a reconcile pass need
     * hit no further cancellable suspension point, so the pass genuinely runs to completion against a
     * cleared `live` map and re-weaves the entire desired set onto a dead seam (#1784).
     */
    private suspend fun attachDesiredPly(id: PlyId, loom: Loom) {
        // Roles are read from the Loom HERE, once, and captured onto the handle — the fold never calls
        // back into this consumer-authored method. Static by contract, so once is enough (#1712).
        val roles = loom.capability().roles
        val seam = loom.weave(rendezvous.forPly(id))
        if (seam.capability.value.reach == Reach.FLOODED) {
            discardOrphanedPly(id, seam)
            throw relayingPlyRefused(id)
        }
        if (!attachPly(id, seam, roles)) discardOrphanedPly(id, seam)
    }

    /**
     * Tear down a ply that was woven but could not be attached: it relays, or [close] latched `Torn` first.
     *
     * **`NonCancellable` is load-bearing, not belt-and-braces.** The only thing that makes [attachPly]
     * decline is [close] having latched `Torn` — and [close] runs `tear()` → drain `live` →
     * `scope.cancel()` with no suspension point after the drain, so by the time this runs, this coroutine
     * is almost always *already cancelled*. `Seam.close` is a suspending call into a consumer-authored
     * transport and suspends on any real one (a WebSocket close handshake, a `Mutex`, a channel send), so
     * without the shield its first cancellable suspension point would throw and skip the close — leaking
     * precisely the live transport this method exists to reclaim, with [close] single-shot and already
     * returned. The same idiom, for the same reason, is in `NwLoom.weave`.
     */
    private suspend fun discardOrphanedPly(id: PlyId, seam: Seam) {
        withContext(NonCancellable) {
            try {
                seam.close(CloseReason.Normal)
            } catch (error: Error) {
                throw error
            } catch (failure: Throwable) {
                // Inside the shield there is no "our own cancellation" left to preserve — this block's Job
                // is parented to [NonCancellable] — so `ensureActive` cannot fire and every remaining throwable,
                // including a `CancellationException` the consumer's `close` minted itself (a close
                // handshake `withTimeout`), is this ply's failure. `runCatchingCancellable` here would
                // instead rethrow that one case straight past the guard. See [reconcile].
                currentCoroutineContext().ensureActive()
                // SALVAGE, not DETACH: this ply never entered `live` and never appeared in [plies], so
                // DETACH's "its pumps are stopped and it is out of the composite" would be a false report
                // on the consumer's own logger. Which ply, doing what, and why *is* the diagnosis.
                raisePlyFailure(id, PlyReconcileException.Phase.SALVAGE, failure)
            }
        }
    }

    /**
     * Raise one ply's failure to the consumer. Best-effort: a throwing observer is absorbed — **including**
     * one that throws a [kotlin.coroutines.cancellation.CancellationException]. An [Error] escapes
     * unchanged and fails the caller instead, as in [pumpIn].
     *
     * That absorption short of [Error] is why this is `catch (Throwable)` and not `runCatchingCancellable` (#1788).
     * [onPlyFailure] is a **non-suspending** consumer callback, invoked outside any cancellation contract:
     * there is no cancellation of ours for it to be reporting, so a `CancellationException` arriving from it
     * can only be one it minted itself and there is nothing to preserve by rethrowing. Rethrowing is
     * actively harmful — this is called from inside the inbound pump's own guard, so the rethrow escapes
     * that guard, and a `CancellationException` escaping an `onEach` body **cancels the coroutine
     * silently**: the pump dies, the ply stays `Woven`, and nothing is reported. That is the very defect
     * this hook was added to make observable, reached through the hook itself.
     */
    private fun raisePlyFailure(id: PlyId, phase: PlyReconcileException.Phase, cause: Throwable) {
        try {
            onPlyFailure(PlyReconcileException(id, phase, cause))
        } catch (error: Error) {
            throw error
        } catch (_: Throwable) {
            // Absorb ordinary observer failures; an Error deliberately escapes. See the KDoc.
        }
    }

    /**
     * Register [seam] as ply [id] and start its pumps. Returns whether it was registered — `false` means
     * [close] has already latched `Torn`, and the caller owns closing the seam it just wove.
     */
    private fun attachPly(id: PlyId, seam: Seam, roles: Set<TransportRole>): Boolean {
        // Per-ply pumps run under a child Job so detach cancels exactly this ply.
        val job = SupervisorJob(scope.coroutineContext[Job])
        val plyScope = CoroutineScope(scope.coroutineContext + job)

        // Register in `live` BEFORE launching the pumps. The inbound pump can process a hello
        // the instant it starts (a fabric may deliver one as its first/buffered frame, and on a
        // multi-threaded dispatcher the pump runs concurrently with this method) — if `live` were
        // not yet populated, the hello would be dropped, and the peer unreachable until it said another. There is no
        // suspension point between here and the launches, and attach/detach are serialized through
        // the single reconcile collector, so no pump can observe a half-built or stale handle.
        //
        // The terminal check is FUSED with the registration, in the same critical section [close] drains
        // `live` in, so attach and close cannot interleave: `tear()` latches `Torn` before [close] takes
        // this lock, so a registration that wins the lock is inside close()'s snapshot and gets torn down
        // with the rest, while one that loses it observes `Torn` and declines. Checking outside the lock
        // would be check-then-act — the very race [SeamStateGate] exists to remove.
        // Seeded from the ply's current values, read BEFORE taking the lock. These three are
        // consumer-authored property getters, and a pathological one read under the lock would stall every
        // sender. Hoisting is free:
        // all three pumps below deliver their first value unconditionally (a StateFlow collector always
        // emits once — `oldState == null`), so a seed that goes stale between this read and the
        // registration is superseded either way, and the seeded window is a *pending* delivery, never a
        // swallowed one.
        val seedState = seam.state.value
        val seedCapability = seam.capability.value
        val seedTransportPeers = seam.peers.value
        lock.withLock {
            if (state.value is SeamState.Torn) return false
            live[id] = PlyHandle(
                seam = seam,
                job = job,
                // Captured once — static by contract, so no pump mirrors this and nothing re-reads it.
                roles = roles,
                state = seedState,
                capability = seedCapability,
                transportPeers = seedTransportPeers,
                scope = plyScope,
            )
        }

        // Every one of the four pumps below is launched through [pumpIn], never a bare
        // `.onEach { }.launchIn(plyScope)`. Three collect a **consumer-authored** `StateFlow` and the fourth
        // an arbitrary consumer-authored `Flow<Swatch>`; a flow that throws is an *upstream* throw, which
        // ends the flow, so no `onEach`-body guard can see it, and it reaches the global handler and aborts
        // the process on Kotlin/Native by the identical route a malformed frame did (#1788).
        // Five hand-rolled copies of the body guard had already accumulated in this file and not one of
        // them covered that half — which is why the guard is now a property of how a pump is launched
        // rather than a convention each site has to remember (#1803).
        seam.state
            .pumpIn(plyScope, plyPumpFailure(id), "composite-ply-state[${id.value}]") { s ->
                // Mirror what THIS pump observed onto the handle BEFORE requesting the fold, so the fold
                // never reads state no trigger announced — see [publishCapability].
                lock.withLock { live[id]?.state = s }
                _plies.update { it + (id to s) }
                // A ply that comes up may take a hello that it refused, or lost, before (#535). Queued, so nothing here
                // waits for the ply.
                if (s is SeamState.Woven) locked { wakes -> links.links(id).forEach { it.ask(wakes) } }
                // A ply changing Woven state changes which Looms' roles union in — request a recompute.
                recomputeCapability()
            }

        // A ply's own capability is a LIVE value (an nw ply follows its path monitor), so the rollup
        // must SUBSCRIBE, not merely sample at attach/detach/state-change. Without this pump a ply whose
        // device path drops while its state stays Woven — exactly the #1478 grace window — would leave
        // the composite publishing a stale, confident Available (#1712). Same shape as the state pump; the
        // request is serialised onto the single capabilityWriter, so concurrent pumps cannot interleave.
        //
        // This pump's DELIVERED value is the rollup's input (mirrored onto the handle). It is not merely a
        // wakeup for a fresh read of the seam — that distinction is the whole of [publishCapability]'s
        // correctness argument.
        seam.capability
            .pumpIn(plyScope, plyPumpFailure(id), "composite-ply-capability[${id.value}]") { cap ->
                lock.withLock { live[id]?.capability = cap }
                recomputeCapability()
            }

        // The inbound pump — GUARDED, because this is the one pump whose input is bytes from another
        // peer. "What if this throws" is therefore not a question about consumer code but about anything
        // any peer can put on the wire: [PlyFrame.decode] rejects a malformed frame, and one can
        // come from a peer that never said who it is.
        //
        // An escape here was not merely a dead pump (the ply staying `Woven` while the composite kept
        // advertising it as a send target). `plyScope`'s job is a [SupervisorJob], and suppressing PARENT
        // propagation is exactly what routes an unhandled throw to the global handler — so on
        // Kotlin/Native, where kuilt installs no `setUnhandledExceptionHook`, the runtime default
        // **aborted the process**. A single 2-byte frame from any peer crashed a shipped iOS app (#1788).
        //
        // So a malformed frame is a DROPPED frame: reported through [onPlyFailure], never fatal, and the
        // ply keeps delivering the frames after it. Dropping rather than tearing the ply is deliberate —
        // tearing would hand any peer a one-frame way to remove a ply from someone else's composite.
        //
        // Both halves are [pumpIn]'s, and this pump is the reason the helper exists in the shape it does:
        // it was the FIFTH hand-rolled copy of the body guard in this file, and the first to also need the
        // upstream half. `incoming` is the likeliest of a ply's five flows to raise one, being the only one
        // that is not a `StateFlow` but an arbitrary consumer-authored `Flow<Swatch>` (`MuxClientLoom` has
        // the shape in tree: `flow { emitAll(current().incoming) }` over a `?: error(…)`).
        //
        // Both halves report [PlyReconcileException.Phase.INBOUND] rather than the [Phase.PUMP] /
        // [Phase.PUMP_ENDED] pair the mirror pumps use, because a consumer's diagnosis here is "a frame
        // could not be processed" either way — and INBOUND's contract, that the ply keeps delivering, holds
        // for a dropped frame and is simply vacuous once the flow has ended.
        seam.incoming.onCompletion { receiving(id, awaited = false) { if (live[id]?.seam === seam) links.readOut(id) } }.pumpIn(
            plyScope,
            onFailure = { _, failure ->
                raisePlyFailure(id, PlyReconcileException.Phase.INBOUND, failure)
                // A malformed frame is a dropped frame, and the ply keeps delivering — see above.
                PumpVerdict.CONTINUE
            },
            name = "composite-ply-inbound[${id.value}]",
        ) { swatch ->
            onPlyFrame(id, swatch)
        }

        // Mirror this ply's peer set and request a fold — and NOTHING ELSE, least of all anything that
        // suspends. Its DELIVERED value is the peers fold's input (mirrored onto the handle BEFORE the
        // request, exactly as the two pumps above do for the capability rollup). It is not merely a wakeup
        // for a fresh read of `seam.peers` — that distinction is the whole of [publishPeers]'s correctness
        // argument, and getting it wrong leaves the wedge reachable even with the writer in place (#1784).
        //
        // ### Nothing in here may suspend (#1784)
        // `onEach` is sequential, so a send made here would queue the next emission's **mirror write**
        // behind it. The fold reads only the mirror, so `peers` would go on advertising a departed peer for
        // as long as a stalled transport held that send. A new link's hello is therefore only queued: its
        // own writer sends it. Ending the links of departed peers here is also what lets go of a
        // caller who is waiting for one of them.
        seam.peers
            .pumpIn(plyScope, plyPumpFailure(id), "composite-ply-peers[${id.value}]") { newPeers ->
                listPeers(id, newPeers)
                recomputePeers()
            }

        // Request a fold of this ply's roles. Belt-and-braces: the two pumps above each fire on
        // subscription with the ply's current value and request one too, and the requests conflate.
        recomputeCapability()
        return true
    }

    /**
     * Detach ply [id]: stop its pumps, purge the state it contributed, and close its transport.
     *
     * ### Once the handle leaves `live`, the teardown is committed — hence `NonCancellable` (#1784)
     * Ownership passes at the `live.remove` below: after it, [close]'s drain cannot see this handle, so if
     * this method does not close the transport **nobody will**. Yet the very next statement,
     * `handle.job.cancelAndJoin()`, throws whenever this collector has been cancelled — which is exactly
     * the churn-across-[close] interleaving: reconcile wins `live.remove(id)`, [close] then latches `Torn`,
     * drains a snapshot *without* this ply and cancels the scope, and the unshielded join throws, leaking
     * the ply's transport with [close] single-shot and already returned. So the whole teardown runs under
     * [NonCancellable] — the identical argument, for the identical reason, as [discardOrphanedPly]. It is
     * bounded, not open-ended: the only wait is joining pumps that have just been cancelled.
     *
     * ### Ordinary close failures cannot skip the recomputes
     * `Seam.close` is consumer-authored and may throw. Letting it escape would skip [recomputePeers] and
     * [recomputeCapability] *after* its links were already dropped — so [peers] would keep advertising a
     * composite peer reachable only through this now-detached ply (`sendTo` throwing [PeerNotConnected]
     * for a peer `peers` calls reachable) and [capability] would keep this ply's roles in the union. Every
     * trigger that could correct either is gone with this ply's cancelled pumps, so both would stay stale
     * **indefinitely**. Absorbing the close and raising it through [onPlyFailure] keeps the recomputes on
     * the normal continuation path. An [Error] from closing or reporting escapes instead, before
     * either recompute, and fails the reconcile pump.
     */
    private suspend fun detachPly(id: PlyId) {
        // Remove from the live map under the lock, with all that is known of its links, so that a re-attach starts
        // clean; the suspending teardown runs outside it.
        val handle = receiving(id, awaited = false) { wakes ->
            live.remove(id)?.also { links.remove(id, wakes) }
        }.first ?: return
        withContext(NonCancellable) {
            // Stop this ply's pumps FIRST so a resuming pump can't resurrect the
            // _plies entry we are about to purge.
            handle.job.cancelAndJoin()
            // Remove from the per-ply map (now safe) so the aggregate rolls up
            // without this ply — empty => Weaving, never a transient terminal Torn.
            _plies.update { it - id }
            // Guarded so ordinary close failures cannot skip the recomputes — see the KDoc. `catch (Throwable)`
            // rather than `runCatchingCancellable`: inside the shield this block's Job is parented to
            // [NonCancellable], so a `CancellationException` arriving here can only be one the consumer's
            // `close` minted itself, and rethrowing it would skip the very recomputes this guard exists
            // for. `ensureActive` is kept as the discriminator for symmetry with [reconcile]; it cannot
            // fire here.
            try {
                handle.seam.close(CloseReason.Normal)
            } catch (error: Error) {
                throw error
            } catch (failure: Throwable) {
                currentCoroutineContext().ensureActive()
                raisePlyFailure(id, PlyReconcileException.Phase.DETACH, failure)
            }
        }
        recomputePeers()
        // This ply's roles no longer union in — request a recompute.
        recomputeCapability()
    }

    /**
     * Request a [capability] recompute. Non-blocking and safe to call from any pump or thread: the work
     * itself runs on the single [capabilityWriter] coroutine (see [capabilityRecomputes]).
     *
     * Callers may hold no lock — [publishCapability] re-takes the non-reentrant [lock] — but note the
     * request is **asynchronous**, so [capability] converges shortly after this returns rather than
     * during it.
     */
    private fun recomputeCapability() {
        // CONFLATED: a burst of triggers collapses to one recompute, which reads the LATEST state anyway.
        // trySend never blocks and never fails on a conflated channel, so a pump can fire this freely.
        capabilityRecomputes.trySend(Unit)
    }

    /**
     * Recompute the live [capability] over the currently-[SeamState.Woven] plies. Roles are the
     * constituent [Loom]'s, captured onto the [PlyHandle] at attach — a ply's medium does not change under
     * it, so roles are static and one read at attach is the whole story. **Availability comes from the
     * plies' own [Seam.capability]**, not their Looms: the Loom value is the static pre-connect claim, and
     * folding it here would launder an observer-less ply's claim into a confident live verdict (#1712).
     *
     * Because that source is live, [attachPly] **subscribes** to each ply's [Seam.capability] — sampling
     * only at attach/detach/state-change would miss a path drop that leaves the ply [SeamState.Woven].
     *
     * **Runs on the single [capabilityWriter] coroutine only.** Snapshot-then-publish is a read-modify-write
     * and the [_capability] write happens *outside* [lock] (emitting to a StateFlow can resume an unconfined
     * collector inline, and running arbitrary consumer code under [lock] risks a deadlock on a lock this
     * class treats as non-reentrant). Two concurrent recomputes could therefore interleave and let a STALE
     * publish land last. Serialising every snapshot→publish pair onto one coroutine removes the interleaving
     * by construction, which is why this is private and only [capabilityWriter] calls it; everything else
     * goes through [recomputeCapability].
     *
     * ### The fold reads the HANDLES, never anything live (#1712)
     * Every input folded here comes off the [PlyHandle] and nowhere else. [PlyHandle.state] and
     * [PlyHandle.capability] are the values that ply's own pump last **delivered**, mirrored onto the
     * handle under [lock] before the pump requested the recompute; [PlyHandle.roles] was captured at attach
     * and cannot change. The fold must never re-read `seam.state.value` / `seam.capability.value`, and the
     * reason is not tidiness — it is the difference between converging and wedging forever:
     *
     * A `StateFlow` conflates emissions **per collector, against that collector's own last-emitted value**
     * (`StateFlowImpl.collect` re-reads `_state.value` after being dispatched, then emits only
     * `if (oldState == null || oldState != newState)`). So a ply whose availability round-trips `X → Y → X`
     * while its pump is descheduled delivers **nothing** — and issues no request. Serialising the writer
     * cannot help: this is a lost *trigger*, not a lost *update*; the request simply does not exist.
     *
     * Folding live ply values then wedges permanently. Some earlier request — possibly conflated, possibly
     * another ply's — is drained by a fold whose *joint* read of all plies lands between their transitions,
     * publishing a verdict already stale for the silent ply. Nothing re-reads it. Because the fold below is
     * any-`Available`-wins, that frozen verdict is a confident `Available` for a path that has already
     * dropped: an absorbing state, observed on real threads as `CompositeCapabilityConcurrencyTest` wedging
     * with `composite=Available` while both plies report `Unavailable`.
     *
     * Mirroring makes the silence harmless, and does so *structurally* rather than making it rarer:
     *  - a delivery is suppressed **exactly** when the ply's value equals the pump's last-delivered value —
     *    which is precisely when the mirror already holds the right value, so no fold is owed;
     *  - any other change differs from the last-delivered value and therefore **must** be delivered, and
     *    each delivery writes the mirror before calling [recomputeCapability];
     *  - a request always yields a later drain (a conflated channel drops the *oldest*, so after the final
     *    `trySend` the cell is non-empty and the writer's next receive — hence its next lock acquisition —
     *    happens-after that mirror write).
     *
     * So once the plies quiesce, some fold runs strictly after the final mirror write and reads every ply's
     * true value. The composite can lag only by a *pending* delivery, never by a *swallowed* one.
     *
     * The same argument is why [PlyHandle.roles] is captured at attach instead of resolved from the desired
     * set at fold time. That set is a caller-mutable `StateFlow` as well, so a list flapping
     * `[a,b] → [a] → [a,b]` past a descheduled `reconcile` collector nets to no attach and no detach — hence
     * requests no recompute — while a fold that ran mid-flap published roles missing `b`'s with nothing left
     * to correct them. Milder than the availability strand (roles are descriptive, not a reachability claim)
     * but the identical lost-trigger shape, and the claim above only holds if the fold reads *no* live value.
     *
     * A corollary: the fold makes **no foreign call**. `Loom.capability()` is consumer-authored and this
     * class treats [lock] as non-reentrant, so resolving roles here at all meant keeping that call outside
     * the locked section to avoid deadlocking — or merely stalling every sender — behind an arbitrarily slow
     * callee. Capturing at attach removes the call from this path, so there is nothing left to keep out.
     */
    private fun publishCapability() {
        // ONLY the handles are read, and every input comes off them: roles captured at attach, the rest
        // mirrored by the plies' own pumps. Availability and the claims come from the plies' SEAMS, not their Looms — the
        // Loom value is the static pre-connect claim, and folding it would launder an observer-less ply's
        // claim into a confident live verdict. No foreign call and no live StateFlow read happens here, so
        // the whole snapshot is taken under the lock with nothing left to hoist out of it.
        val (woven, asked) = lock.withLock {
            val woven = live.values.filter { it.state is SeamState.Woven }.map { it.capability.copy(roles = it.roles) }
            // Every ply that a [flush] asks, so one that is still `Weaving` counts here.
            woven to live.values.filter { it.state !is SeamState.Torn }.map { it.capability.confirmsFlush }
        }
        val availability = woven.map { it.availability }.best(
            unknown = "no ply available; some unknown",
            // Reached with no ply woven, and with plies woven that all say Unavailable (#1712).
            none = "no woven ply reports an available path",
        )
        _capability.value = leastOf(woven, availability, confirmsFlush = asked.least(NO_PLY))
    }

    // Any-live ⇒ Woven; otherwise Weaving. A fully-degraded composite — empty OR every ply currently
    // torn — is recoverable [SeamState.Weaving], NEVER a derived terminal [SeamState.Torn] (#1367): a
    // later ply re-attach brings the aggregate back to Woven. `Torn` is reserved for the close
    // decision (`tear()`) and self-driven transport death, and is unconditionally terminal.
    private fun rollup(states: Collection<SeamState>): SeamState =
        when {
            states.any { it is SeamState.Woven } -> SeamState.Woven
            else -> SeamState.Weaving
        }

    /**
     * Set [opened] once a ply is up and no ply lists anybody.
     *
     * A ply that comes up may list its peers in the same moment, and its state pump can run before its peers pump. So this
     * reads the rosters themselves, not what the pumps have delivered. A wait for a change could then miss one that is
     * undone before it is delivered ([publishPeers]), so it waits for a roster to *be* empty, which cannot be missed.
     */
    private suspend fun awaitAlone() {
        // Their rosters say nothing any more, so nobody is waited for there.
        val broken = mutableSetOf<PlyHandle>()
        while (true) {
            _plies.first { rollup(it.values) is SeamState.Woven }
            // The rosters are the plies' own code, so they are read with the lock free, as [attachPly] does.
            val plies = lock.withLock { live.values.toList() }
            val occupied = plies.firstOrNull { it !in broken && it.seam.peers.value.listsOthers(it.seam) } ?: break
            val empty = CompletableDeferred<Boolean>()
            val watching = occupied.scope.launch {
                try {
                    occupied.seam.peers.first { !it.listsOthers(occupied.seam) }
                    empty.complete(true)
                } catch (error: Error) {
                    throw error
                } catch (_: Throwable) {
                    // The ply's own peers pump reports it.
                    currentCoroutineContext().ensureActive()
                    empty.complete(false)
                }
            }
            try {
                select {
                    empty.onAwait { if (!it) broken += occupied }
                    occupied.job.onJoin {}
                }
            } finally {
                watching.cancel()
            }
        }
        opened.value = true
    }

    private fun Set<PeerId>.listsOthers(ply: Seam): Boolean = any { it != ply.selfId }

    private suspend fun onPlyFrame(plyId: PlyId, swatch: Swatch) {
        when (val frame = PlyFrame.decode(swatch.toByteArray())) {
            is PlyFrame.Hello -> {
                val sender = swatch.sender ?: return
                val (refusal, handover) = receiving(plyId, awaited = true) { wakes -> links.hear(plyId, sender, frame, wakes) }
                check(refusal != RefusedHello.Reason.FULL) {
                    "this composite knows the far ends of ${PlyLinkTable.MAX_HEARD} links, and all of them are up; " +
                        "refusing the hello from '${sender.value}'"
                }
                // Also when nothing is new: the hello may come after the ply has listed the peer again.
                if (refusal == null) recomputePeers()
                handover?.done?.await()
            }
            is PlyFrame.Numbered -> {
                val (taken, handover) = receiving(plyId, awaited = true) {
                    // A ply that is being detached may still read a frame before this pump is stopped. That is nobody's fault.
                    plyId !in live || swatch.sender?.let { links.take(plyId, it, frame) } == true
                }
                check(taken) { "a frame from '${swatch.sender?.value}', which has not said who it is on this ply" }
                handover?.done?.await()
            }
        }
    }

    /**
     * Do [block] under [lock], and line up for the app what it has let go of, in the same hold. `null` in the [Handover]'s
     * place if that is nothing.
     */
    private inline fun <T> receiving(id: PlyId, awaited: Boolean, block: (Wakeups) -> T): Pair<T, Handover?> = locked { wakes ->
        val result = block(wakes)
        val released = links.takeReleased()
        if (released.isEmpty()) return@locked result to null
        val handover = Handover(id, released.size, awaited)
        released.forEach { accepted += Swatch(payload = it.payload, sender = it.sender) to handover }
        wakes += { deliveries.trySend(Unit) }
        result to handover
    }

    /**
     * No consumer code runs here, as in [capabilityWriter]: the spool only wakes the app. A frame that the spool refuses,
     * as one with `Overflow.FAIL` does, fails the [Handover], and the inbound pump that waits for it reports that. With
     * nobody waiting, it is reported from a coroutine of its own.
     */
    private suspend fun deliverAccepted() {
        while (true) {
            val (swatch, handover) = lock.withLock { accepted.removeFirstOrNull() } ?: return
            try {
                spool.deliver(swatch)
            } catch (failure: Throwable) {
                currentCoroutineContext().ensureActive()
                if (!handover.awaited) scope.launch { raisePlyFailure(handover.plyId, PlyReconcileException.Phase.INBOUND, failure) }
                handover.done.completeExceptionally(failure)
            }
            if (--handover.left == 0) handover.done.complete(Unit)
        }
    }

    /**
     * Request a [peers] recompute. Non-blocking and safe to call from any pump or thread: the work itself
     * runs on the single [peersWriter] coroutine (see [peersRecomputes]).
     *
     * Callers may hold no lock — [publishPeers] re-takes the non-reentrant [lock] — but note the request is
     * **asynchronous**, so [peers] converges shortly after this returns rather than during it.
     */
    private fun recomputePeers() {
        // CONFLATED: a burst of triggers collapses to one recompute, which reads the LATEST state anyway.
        // trySend never blocks and never fails on a conflated channel, so a pump can fire this freely.
        peersRecomputes.trySend(Unit)
    }

    /**
     * Recompute the reachable composite [peers]: self, and the far end of every link in use whose transport id is still a
     * member of that ply's peer set.
     *
     * **Runs on the single [peersWriter] coroutine only** — hence private, with everything else going
     * through [recomputePeers]. Snapshot-then-publish is a read-modify-write and the [_peers] write happens
     * *outside* [lock] (emitting to a `StateFlow` can resume an unconfined collector inline, and running
     * arbitrary consumer code under [lock] risks a deadlock on a lock this class treats as non-reentrant).
     * Snapshots taken under the lock are totally ordered; publishes made outside it are **not**. Before
     * #1784 up to 16 callers per session setup raced here — each of four plies' `seam.peers` pumps firing
     * twice, plus the hello-driven calls from the four inbound pumps — and a caller preempted in the
     * handful of instructions between its lock release and its write published a snapshot taken *before* the
     * joiner existed, landing `{selfId}` **last**. Nothing then recomputes: this fold has no periodic
     * backstop, firing only on a hello, a ply membership change, or a detach, so `peers` wedged at
     * size 1 permanently with every coroutine legitimately suspended and every dispatcher worker parked.
     * Serialising every snapshot→publish pair onto one coroutine removes the interleaving by construction —
     * the last publish reflects the last snapshot. This is the third strand of one class in this file:
     * `state` ([SeamStateGate], #1135), `capability` ([capabilityWriter], #1712), and now `peers`.
     *
     * ### The fold reads the HANDLES, never anything live (#1784)
     * The single writer alone is **not sufficient**, and this is the half that is easy to omit. Until #1784
     * the fold resolved reachability from `seam.peers.value` — a live foreign `StateFlow` — and
     * [publishCapability]'s lost-trigger argument applies verbatim: a `StateFlow` conflates emissions per
     * collector against *that collector's* last-emitted value, so a ply whose peer set round-trips
     * `X → Y → X` while its pump is descheduled delivers **nothing** and requests nothing. Serialising the
     * writer cannot help, because there is no request to serialise — the lost thing is the *trigger*, not
     * the *update*. A surviving trigger (another ply's edge, a hello) then drives a fold whose joint
     * read of every ply lands mid-flap and publishes a reachability verdict already stale for the silent
     * ply, with nothing left to correct it. Both directions wedge and both are absorbing: a stale
     * *inclusion* leaves [peers] advertising a peer only [sendTo] can disprove (throwing [PeerNotConnected]
     * for a peer [peers] calls reachable — the same defect [detachPly] guards against), and a stale
     * *omission* hides a peer that is in fact reachable, which is the `host.peers.first { it.size == 2 }`
     * stall itself.
     *
     * Mirroring [PlyHandle.transportPeers] makes that silence harmless *structurally*, on the identical
     * three-step argument spelled out in [publishCapability]: a delivery is suppressed exactly when the
     * ply's value equals the pump's last-delivered value — precisely when the mirror already holds the right
     * value and no fold is owed; any other change must be delivered, and each delivery writes the mirror
     * before requesting; and a request always yields a later drain, so once the plies quiesce some fold runs
     * strictly after the final mirror write. The composite can lag by a *pending* delivery, never by a
     * *swallowed* one.
     *
     * **What bounds "pending" is a design constraint, not an accident.** A pending delivery is only harmless
     * while the mirror pump can actually run, so that pump is kept free of suspension points: it mirrors,
     * queues our hello, requests, and returns. Anything suspending in it — above all a consumer-authored `Seam.sendTo`,
     * contractually "suspends until accepted by the local transport" — makes the lag last as long as that
     * call, and a transport that black-holes without tearing (#1655) makes it permanent, because the mirror is
     * the fold's *only* input. That is why a link's own writer sends the hello; the pinning test is
     * `CompositePeersWriterTest.aPlyWhoseHelloNeverReturnsStillLetsTheMirrorAdvance`.
     *
     * ### Liveness in [reachablePeersLocked] is `live[plyId] != null` only — it does NOT screen a torn ply
     * A ply that has latched `Torn` but is not yet detached still contributes its mirror to that fold.
     * **That is safe by contract, not by convention (#1816):**
     * [Seam.peers] requires a `Torn` seam's roster to be exactly `{ selfId }`, so a torn ply's mirrored peer
     * set contributes nothing but its own transport id, which no link has as a remote. Every fabric is
     * checked against it by `SeamConformanceSuite.peersCollapseToSelfIdWhenTorn` rather than trusted.
     *
     * [CompositeSeam] was itself the in-tree violator — [close] left [_peers] frozen at the pre-close roster
     * forever, and a composite is type-legal as a *ply* of another composite ([CompositeLoom] is a [Loom]).
     * Fixed in [collapseAndTear], which explains why the naive `_peers.value = setOf(selfId)` races this
     * writer.
     *
     * Adding `handle.state` to [reachablePeersLocked]'s predicate looks like a further hardening and **is
     * not**: the pump that mirrors [PlyHandle.state] requests only a *capability* recompute, never a peers
     * one, so `state` would become an input to that fold with no trigger — a fresh instance of the
     * lost-trigger defect above (a ply reaching `Woven` after its peers were mirrored would stay
     * stale-*exclusive*, permanently). Taking it safely means also requesting a peers recompute from the
     * state pump, which is a behaviour change this fold's tests do not cover. The contract obligation is the
     * durable fix; do not smuggle the predicate change in alongside it.
     *
     * ### Why [PlyLinkTable.send] reads no ply's peers either
     * The links follow the same delivered rosters ([listPeers]). If a ply has just dropped a peer, it refuses the frame,
     * and the other plies may still carry it (#542).
     */
    private fun publishPeers() {
        // The fold itself lives in [reachablePeersLocked] so the diagnostic in [peersStrandOrNull] evaluates
        // the SAME predicate rather than a restatement that could drift (#1804). Snapshot under the lock,
        // publish outside it.
        val reachable = lock.withLock { reachablePeersLocked() }
        _peers.value = reachable
        // In this order, so that whoever is told of Woven finds the peer.
        if (reachable.size > 1) opened.value = true
    }

    /**
     * The composite peers [publishPeers] would publish from the current state. Call under [lock].
     *
     * Extracted so the diagnostic in [peersStrandOrNull] can call the **same** fold rather than restate
     * it. A restatement drifts: the two conditions below — the ply must still be live, *and* the transport
     * peer must still be in that ply's **mirrored** peer set — are each a reason a link in use is
     * *correctly* absent from [peers], and a diagnostic that mirrors only one of them reports a lost publish
     * where there is none.
     *
     * **The input is the mirror, never the live seam (#1784).** Reachability is decided from
     * [PlyHandle.transportPeers] — the value that ply's own peers pump last *delivered* — and deliberately
     * **not** from `live[plyId]?.seam?.peers?.value`. Re-reading the seam here reintroduces the lost-trigger
     * wedge: a ply whose peer set round-trips `X → Y → X` while its pump is descheduled delivers nothing, so
     * no recompute is requested, so a fold driven by some *other* trigger can publish a verdict already stale
     * for the silent ply with nothing left to correct it. [publishPeers] carries the full argument. Anyone
     * "simplifying" this line back to a live read should read that first.
     */
    private fun reachablePeersLocked(): Set<PeerId> = buildSet {
        add(selfId)
        for ((plyId, handle) in live) {
            for (link in links.links(plyId)) {
                val far = link.far ?: continue
                if (link.transportId in handle.transportPeers) add(far.id)
            }
        }
    }

    /**
     * **Diagnostic only.** Everything [reachablePeersLocked] folds, captured under one [lock] acquisition, or
     * `null` if the lock was busy. Read by the real-threaded concurrency probes' on-timeout snapshot; it
     * is `internal`, takes no part in any code path, and nothing in the library calls it.
     *
     * It exists because it is the **only** observable that decides why a composite's [peers] can stall
     * short of the expected set (#1784). The fold has **no periodic backstop** — it fires only on a
     * hello, a ply membership change, or a detach — so very different failures present identically, as
     * total quiescence with every worker parked:
     *  - [PeersStrand.wouldPublish] contains a peer [peers] does not ⇒ a recompute is **owed**. Since the
     *    publish is now serialised on [peersWriter], a *lost publish* is no longer representable (that was
     *    the #1784 defect, fixed): a persistent divergence therefore means the **request** never happened or
     *    can never be served — a lost *trigger* (some fold input advanced without a `trySend`), or
     *    [peersWriter] itself is dead. Read once and it may simply be a request still in flight; read twice,
     *    unchanged, and it is one of those two. **Discount a torn seam before reading it that way:** on a
     *    seam [close] has run, [collapseAndTear] cancels the writer deliberately, so "the writer is dead" is
     *    the normal terminal state there and says nothing — check [state] first (#1816).
     *  - [PeersStrand.wouldPublish] **equals** [peers] while `peers` is short of what the test expects ⇒ the
     *    fold's own **inputs** are wrong, not its publishing — exhaustively, since the fold is total over its
     *    three inputs. Any of: a ply's *mirrored* peer set ([PlyHandle.transportPeers]) never advanced (its
     *    pump not yet dispatched, or blocked); [PeersStrand.idMap] lacks the expected
     *    `(plyId, transportId)` entry; or that ply is absent from [PeersStrand.livePlies]. Compare against
     *    the ply seams' live `peers` to tell the first from the rest.
     *  - [PeersStrand.idMap] lacks the expected entry — **empty** in the limit ⇒ the far end has not said our name back
     *    on that link, so the failure is upstream of the peers strand. Read [PeersStrand.refusedHellos] before blaming the
     *    fabric (#1815): a record there says that the hello came, and which rule refused it.
     *
     * Neither the mesh membership of the underlying plies nor either composite's [peers] can tell those
     * apart — the mesh reads as formed in both.
     *
     * **Why this returns [wouldPublish] and not just [idMap].** An entry in `idMap` absent from `peers`
     * is *correct*, not lost, whenever [reachablePeersLocked]'s predicate rejects it — the ply is no
     * longer live, or the transport peer has left that ply's peer set. Both happen by design in the
     * close-heavy probes, so a diagnostic comparing `idMap` against `peers` directly would announce a lost
     * publish on nearly every post-close render. Handing back the real fold's output makes the comparison
     * correct by construction instead of by restatement.
     *
     * [tryLock] rather than [withLock] deliberately: this is called from a **failure reporting path**
     * while the system under test is wedged. A blocking read that met a permanently-held lock would
     * consume the diagnostic it was written to produce, so a busy lock degrades to `null` — itself a
     * reportable fact — rather than to a second hang.
     */
    internal fun peersStrandOrNull(): PeersStrand? {
        if (!lock.tryLock()) return null
        return try {
            PeersStrand(
                idMap = links.inUse,
                livePlies = live.keys.toSet(),
                wouldPublish = reachablePeersLocked(),
                refusedHellos = links.refused,
                refusedHelloCount = links.refusedCount,
                links = links.describe(),
            )
        } finally {
            lock.unlock()
        }
    }

    /** Run [block] under [lock], and wake what it decided to wake once the lock is free. */
    private inline fun <T> locked(block: (Wakeups) -> T): T {
        val wakes = Wakeups()
        return try {
            lock.withLock { block(wakes) }
        } finally {
            wakes.run()
        }
    }

    /**
     * Give ply [id] a link for each peer in [listed], and end those whose peer has left. Only the ply's peers pump calls
     * this, with what it was given, so links and [PlyHandle.transportPeers] say the same.
     *
     * A send must not do it from a fresher reading. A roster that loses a peer and gets it back between two deliveries is
     * delivered as no change at all, so a link that a send had ended would not be made again.
     */
    private fun listPeers(id: PlyId, listed: Set<PeerId>) = receiving(id, awaited = false) { wakes ->
        val handle = live[id] ?: return@receiving
        handle.transportPeers = listed
        links.update(id, listed - handle.seam.selfId, wakes) { link ->
            wakes += { handle.scope.launch(CoroutineName("composite-link-writer")) { writeTo(id, handle.seam, link) } }
        }
        links.links(id).forEach { it.retry(wakes) }
    }

    /**
     * Whether ply [id] lists [transportId] right now, or has torn. Call under [lock]. [PlyLinkTable] asks this of a link that
     * it has ended, whose last frames may still be unread.
     *
     * A torn ply lists nobody, but what it brought before is in its `incoming` still, and the end of `incoming` says when
     * that has been read ([PlyLinkTable.readOut]).
     *
     * The getters of a ply's `peers` and `state` are the only foreign code that runs under [lock], here and in [flush]. They
     * have to return at once, as a getter of a `StateFlow` does. No suspending call is made there, and nobody is woken
     * ([Wakeups]).
     */
    private fun listsLocked(id: PlyId, transportId: PeerId): Boolean {
        val seam = live[id]?.seam ?: return false
        return seam.state.value is SeamState.Torn || transportId in seam.peers.value
    }

    /**
     * Hand [link]'s frames to its ply, one at a time and in order, until the link ends.
     *
     * Each goes out in a coroutine of its own, so that a caller who is cancelled can withdraw a frame the ply has not
     * taken yet, and the writer goes on with the next.
     *
     * A ply that refuses a frame for a peer it still lists breaks what `Seam.peers` promises, and is reported, once for
     * each run of refusals on the link. A frame too large for the ply is not: a roomier one may carry it, and [sendTo] tells
     * its caller if none does. A ply that has lost its peer, or is torn, is not: another ply may carry the frame,
     * and `peers` says the rest.
     */
    private suspend fun writeTo(id: PlyId, ply: Seam, link: PlyLink) {
        // By kind, the frame's first byte: a ply that takes the mark for a payload it refused has not come round.
        val refusing = mutableSetOf<Byte>()
        try {
            coroutineScope {
                while (true) {
                    val bytes = locked { link.next(it) }
                    if (bytes == null) {
                        if (link.awaitWork()) continue else break
                    }
                    var taken = false
                    var tooLarge: PayloadTooLarge? = null
                    val attempt = launch(start = CoroutineStart.UNDISPATCHED) {
                        val refusal = ply.refusalOf(link.transportId, bytes)
                        taken = refusal == null
                        tooLarge = refusal as? PayloadTooLarge
                        if (refusal == null) {
                            refusing -= bytes[0]
                        } else if (tooLarge == null) {
                            if (refusing.isEmpty() && ply.lists(link.transportId)) {
                                raisePlyFailure(id, PlyReconcileException.Phase.SEND, refusal)
                            }
                            refusing += bytes[0]
                        }
                    }
                    locked { link.underWay(attempt, it) }
                    attempt.join()
                    locked { link.finished(taken, it, tooLarge) }
                }
            }
        } finally {
            // An Error ends the writer alone. Whoever waits on this link is let go.
            locked { link.end(it) }
        }
    }

    private fun Seam.lists(transportId: PeerId): Boolean = state.value !is SeamState.Torn && transportId in peers.value

    /**
     * What the ply threw rather than take the frame, or `null` if it took it. A ply can tear, or lose the peer, at any
     * moment, and the point of bonding plies is that another one may still carry it (#542). So whatever it throws is a
     * refusal, a cancellation of its own making included. This coroutine's own cancellation goes further, and an [Error]
     * escapes, as everywhere in this class.
     */
    private suspend fun Seam.refusalOf(transportId: PeerId, bytes: ByteArray): Throwable? =
        try {
            sendTo(transportId, bytes)
            null
        } catch (error: Error) {
            throw error
        } catch (refusal: Throwable) {
            currentCoroutineContext().ensureActive()
            refusal
        }

    /** Wait until [call] may return. If this coroutine is cancelled first, take back the copies no ply has taken. */
    private suspend fun awaitSettled(call: SendCall, copies: List<Pair<PlyLink, PlyLink.Copy>>) {
        try {
            call.settled.await()
        } catch (cancelled: Throwable) {
            locked { wakes -> copies.forEach { (link, copy) -> link.withdraw(copy, wakes) } }
            throw cancelled
        }
    }

    /**
     * Send to every peer in [peers], on every link in use that reaches it. Returns once one ply has taken the frame for
     * each of them, or every ply that could has refused it. The caller is not told of a refusal, as [Seam.broadcast] says.
     */
    override suspend fun broadcast(payload: ByteArray) {
        check(state.value !is SeamState.Torn) { "seam is Torn" }
        val call = SendCall()
        val copies = locked { wakes -> links.send(payload, to = null, call, wakes).also { call.seal(wakes) } }
        awaitSettled(call, copies)
    }

    /**
     * Send to [peer] on every link that reaches it, as a [broadcast] does. Returns once one ply has taken the frame, and
     * throws [PeerNotConnected] once every one of them has refused it (#542), or [PayloadTooLarge] if one of them would
     * have taken a smaller one.
     *
     * On one ply alone, a broadcast that went by another could overtake the frame by more than the receiver waits for,
     * and the frame was lost (#4518).
     */
    override suspend fun sendTo(peer: PeerId, payload: ByteArray) {
        check(state.value !is SeamState.Torn) { "seam is Torn" }
        // Checked HERE rather than left to the plies, because this seam rewrites the address: it
        // resolves the caller's LOGICAL peer id through its links to a per-ply transport id, and the
        // composite's own `selfId` is a key no ply ever carries. Delegating would therefore have a
        // ply refuse some *other* identity, or — as it did before #2428 — resolve nothing and fall
        // through to `PeerNotConnected(selfId)`, false for an id this seam's own `peers` names.
        require(peer != selfId) { "Cannot send to self — use broadcast if you intend to loop back" }
        val call = SendCall()
        val copies = locked { wakes -> links.send(payload, to = peer, call, wakes).also { call.seal(wakes) } }
        if (copies.isEmpty()) throw PeerNotConnected(peer)
        awaitSettled(call, copies)
        // One recipient, however many links and runs it has.
        val recipient = copies.first().second.recipient
        if (recipient.taken) return
        // Closing this seam refuses every copy too, and says nothing about the peer.
        check(state.value !is SeamState.Torn) { "seam is Torn" }
        recipient.tooLarge?.let { throw it.lessFraming(PlyFrame.DATA_HEADER_BYTES) }
        throw PeerNotConnected(peer)
    }

    /** Waits for every link's queue to pass this point, then for the plies themselves. */
    override suspend fun flush(timeout: Duration): FlushOutcome = flushBelow(timeout) {
        val (plies, barriers) = locked { wakes ->
            val up = live.filterValues { it.seam.state.value !is SeamState.Torn }
            up.values.map { it.seam } to up.keys.flatMap { links.links(it) }.map { link ->
                link to PlyLink.Barrier().also { link.offer(it, wakes) }
            }
        }
        try {
            barriers.forEach { (_, barrier) -> barrier.passed.await() }
        } catch (cancelled: Throwable) {
            locked { wakes -> barriers.forEach { (link, barrier) -> link.withdraw(barrier, wakes) } }
            throw cancelled
        }
        plies.flushAll()
    }

    /**
     * Publish the terminal [SeamState.Torn] and start best-effort ply teardown.
     *
     * **[flush] first, if the last frames matter.** A send returns once one ply has taken its frame, and what is still
     * queued for the other plies is dropped here. If the ply that has it then dies, the frame is lost.
     *
     * **Correct by construction, not by ordering.** This seam *derives* its aggregate [state] from a
     * live collector — the `init` block's `combine(_plies, opened)`. The
     * [SeamStateGate] makes teardown ordering irrelevant to state correctness: `tear()` latches `Torn`
     * atomically, and any rollup collector still in flight (or resumed after the cancel below)
     * publishes through `update()`, which is a **no-op once latched**. So the #1135 lost-terminal-Torn
     * race — an in-flight rollup write clobbering the terminal `Torn` — is unrepresentable regardless
     * of whether the scope is cancelled before or after, joined or not. The tactical `cancelAndJoin`
     * the earlier point-fix needed is therefore gone: the scope is cancelled (non-joining) purely to
     * release the pump coroutines. `tear()` also subsumes the old single-shot `closed` atomic.
     *
     * **[peers] is the exception, and it *is* ordering-sensitive in two ways** — [_peers] has no gate, so
     * [collapseAndTear] both stops the single [peersWriter] before publishing `{ selfId }` (or an
     * in-flight publish holding a pre-close snapshot lands last) *and* publishes it before `tear()`, so a
     * consumer woken by the terminal state already sees the collapse. That is why the tear is not the
     * first statement of this method. See [collapseAndTear] (#1816).
     *
     * **Ordinary ply failures do not skip later close attempts.** This method is the plies' last holder — it
     * drains `live` and is single-shot — so the per-ply close goes through [closePlyBestEffort] and the
     * statements before it sit in a `try`/`finally`. An [Error] from closing or reporting escapes
     * immediately and can leave later plies unclosed; retrying cannot reclaim them after `live` has
     * been drained. The caller's own cancellation can also stop cleanup. See [closePlyBestEffort] (#1861).
     */
    override suspend fun close(reason: CloseReason) {
        // Collapse the roster and latch Torn as ONE ordered step, and single-shot on its verdict — a
        // loser sees the gate already torn and returns. See [collapseAndTear] (#1816).
        if (!collapseAndTear(reason)) return
        // Snapshot the plies to close under the lock; perform the suspending closes outside it. Keyed by
        // [PlyId] rather than `live.values`, because a failing close is reported through [onPlyFailure] and
        // a [PlyReconcileException] with no ply identity is not a diagnosis.
        val toClose = locked { wakes ->
            val snapshot = live.toList()
            live.clear()
            snapshot.forEach { (id, _) -> links.remove(id, wakes) }
            snapshot
        }
        // The `finally` enters the close loop even if either statement in the `try` throws. An Error
        // or the caller's cancellation can still stop the loop before later plies close.
        // Both statements are ours, non-suspending and cannot throw today
        // (`Spool.close` delegates to `Channel.close`, which returns a Boolean; [Job.cancel] is a state
        // transition), but that is a property of a collaborator and this method is the plies' only holder —
        // so the guarantee is written into the control flow instead of resting on it. Deliberately NOT a
        // `catch`: a throw from either would be a kuilt bug, not a consumer's, and must surface.
        try {
            // The gate guarantees state correctness; cancel is a plain resource release (non-joining).
            scope.coroutineContext[Job]?.cancel()
            spool.close()
        } finally {
            toClose.forEach { (id, handle) -> closePlyBestEffort(id, handle, reason) }
        }
    }

    /**
     * Close one ply on the [close] path, best-effort: **this ply's** failure to close must not skip the
     * plies after it (#1861). An [Error] from closing or reporting escapes to the caller immediately;
     * the remaining plies are not guaranteed cleanup in that fatal case.
     *
     * ### Why it is per-ply, and why the loop is the wrong axis to think about
     * [close] has already drained `live` and is single-shot, so after it returns nothing else will ever
     * close these transports — this loop is their only remaining holder. An unguarded throw therefore does
     * not merely lose one ply: it leaks every ply after it in iteration order, on a `Seam` whose reason to
     * exist is not leaking transports. The trigger is the same one `MeshSeam.closeBestEffort` records —
     * *does anything this seam still owes follow the call* — and here the answer is the rest of the roster.
     *
     * ### `try`/`catch (Throwable)` + [ensureActive], not `runCatchingCancellable`
     * This site is **unshielded**: [close] is a suspending call on the *caller's* coroutine, so the caller's
     * own cancellation is real and must still propagate — a consumer that cancels `close()` has to be able
     * to stop it. `runCatchingCancellable` discriminates by TYPE, and type cannot separate "my job was
     * cancelled" from "the ply minted one": a ply bounding its close handshake with
     * `withTimeout(closeTimeout)` throws `TimeoutCancellationException` **to its caller** without cancelling
     * that caller, and rethrowing it strands the rest. [ensureActive] is the discriminator that decides it
     * at runtime — it fires on our own cancellation and falls through on a minted one. This is the
     * asymmetry with [detachPly] and [discardOrphanedPly], which run inside `withContext(NonCancellable)`
     * where our job can never be cancelled and the same `ensureActive` is therefore dead code.
     *
     * ### It is also this seam's own conformance
     * A [CompositeSeam] is a [Seam], so [close] carries the *"a close failure must NOT be reported as a
     * cancellation"* obligation (#1826) that its plies do. Unguarded, one non-conforming ply made this
     * decorator break the very rule it enforces on its members — and maximally silently, since the escaping
     * throwable *is* a `CancellationException`, so the caller is **cancelled rather than failed**: no
     * handler, no stack trace. `SeamConformanceSuite.closeDoesNotReportFailureAsCancellation` passed
     * throughout, because every in-tree ply conforms; correct-by-convention is precisely what #1826 is
     * about, and a ply is consumer-authored.
     *
     * ### Absorbed is not silent
     * [PlyReconcileException.Phase.DETACH] rather than a phase of its own: its contract — "its pumps are
     * stopped and it is out of the composite regardless" — is exactly true here, `live` having been drained
     * and [scope] cancelled before this runs. Contrast [PlyReconcileException.Phase.SALVAGE], which exists
     * because that claim would have been *false* for a ply that never entered the live set.
     */
    private suspend fun closePlyBestEffort(id: PlyId, handle: PlyHandle, reason: CloseReason) {
        try {
            handle.seam.close(reason)
        } catch (error: Error) {
            throw error
        } catch (failure: Throwable) {
            currentCoroutineContext().ensureActive()
            raisePlyFailure(id, PlyReconcileException.Phase.DETACH, failure)
        }
    }

    /**
     * Collapse [peers] to `{ selfId }` and **then** latch the terminal [SeamState.Torn], returning the
     * gate's single-shot verdict — `true` for the one winning caller.
     *
     * The [Seam.peers] obligation (#1816) is an *ordered* one: the collapsed roster must be published
     * before, or atomically with, the `Torn` latch, so a consumer that observes the terminal state
     * already observes the collapse. Before this, a closed composite reported its pre-close roster
     * forever — and a [CompositeLoom] is a [Loom], so a composite nested as a *ply* of another composite
     * made this seam the in-tree instance of the very defect [publishPeers]' fold is written to survive.
     *
     * ### Why the ORDER is load-bearing, and not merely tidy
     * An outer composite folding this one reads [PlyHandle.transportPeers] — the value this seam's
     * `peers` last *delivered* — and that mirror advances only on a `peers` emission. So for every
     * instant between a `Torn` publish and the collapse, the outer fold's input still names the pre-close
     * roster, and **any other trigger** (a sibling ply's peers edge, a hello on any inbound pump, a
     * detach) that runs a fold in that window publishes a composite [peers] advertising a peer reachable
     * only through this dead seam — #1816's exact defect, transiently. Latching first and collapsing
     * afterwards would make that window *wider* here than anywhere else in the tree, because the collapse
     * below is preceded by a **suspending** join. Collapsing first removes the window instead of
     * narrowing it. `LinkSeam.tearDown` and `MeshSeam.tearDown` are the same shape, for the same reason.
     *
     * ### The collapse is not `_peers.value = setOf(selfId)` — that races the writer
     * [publishPeers] snapshots under [lock] and writes **outside** it. A writer preempted in that gap
     * holds a pre-close snapshot and, resuming after a bare assignment here, lands the old roster
     * **last** — with no periodic backstop and no trigger left, permanently. That is #1784's defect
     * approached from the other side, so the fix is the same shape: stop the single writer *first*.
     * [Job.cancelAndJoin], never `cancel()` — the **join** is what turns "no publish is in flight" from
     * likely into true. It is bounded: the writer's only suspension point is the conflated-channel
     * receive and [publishPeers] never suspends, so the join waits at most for one fold.
     *
     * It does **not** deadlock when reached *from* [peersWriter] — and that path is reachable, contrary
     * to the obvious argument. [publishPeers] writes `_peers` outside [lock] precisely because emitting
     * to a [StateFlow] can resume an unconfined collector inline, so arbitrary consumer code can run on
     * the writer's own coroutine and call [close] from there. What saves it is not unreachability but
     * unwinding: the [Job.join] suspends, which returns control through the inline resumption back into
     * the writer; the writer then observes its own cancellation at the conflated receive, completes, and
     * resumes the join.
     *
     * Any [recomputePeers] arriving afterwards is inert: the channel has no reader, and [_peers] has no
     * other writer, so the collapse is final regardless of when `live` is cleared.
     *
     * ### Why the shield, and why `tear` is inside it
     * Cancelled after the latch but before the collapse, the seam would be permanently `Torn` while
     * permanently advertising peers — unrecoverable, and a best-effort teardown is usually running
     * precisely *because* something is being cancelled.
     *
     * The other direction is subtler than "cancelled between the two statements". A shield boundary is
     * not itself a cancellation point: a `withContext(NonCancellable)` block runs to completion in an
     * already-cancelled caller, and — since [close] keeps the caller's dispatcher, so the block takes
     * the undispatched fast path — the code *after* the shield still runs too. So a shielded collapse
     * followed by an unshielded [SeamStateGate.tear] would in practice still latch. Keeping all three
     * inside one shield is nonetheless the only shape that does not rest on that undocumented exit
     * behaviour, and it is the only one that also covers the genuinely reachable variant: with the join
     * left *outside* the shield, [Job.cancelAndJoin] throws in a cancelled caller and strands a live
     * seam holding a frozen **pre-close** roster with no writer left to correct it — strictly worse,
     * since the roster still names peers that are already gone.
     *
     * Everything inside is bounded and makes no consumer-authored call.
     *
     * ### A losing caller re-runs the collapse, harmlessly
     * Both statements before the gate are idempotent — the writer is already dead, the roster is already
     * `{ selfId }` — so an unwinnable second [close] costs a completed-job join and one identical write.
     * This is exactly the argument `LinkSeam.tearDown` records for its own collapse-before-latch.
     */
    private suspend fun collapseAndTear(reason: CloseReason): Boolean =
        withContext(NonCancellable) {
            peersWriter.cancelAndJoin()
            _peers.value = setOf(selfId)
            stateGate.tear(reason)
        }

    internal companion object {
        /**
         * A relaying ply hears its broadcasts passed on, and a composite sends each peer its own frame by `sendTo`, which
         * a relay does not pass on. The peers further away would be lost without a word (#4518).
         */
        fun relayingPlyRefused(id: PlyId): IllegalArgumentException = IllegalArgumentException(
            "ply $id relays broadcasts (Reach.FLOODED), and a composite reaches only the peers its plies' " +
                "sendTo reaches. Put the relay above the composite instead.",
        )

        /** Made of the plies' ids, or drawn if that is longer than a hello can carry. */
        private fun mintCompositeId(initial: List<InitialPly>, random: Random): PeerId {
            val joined = PeerId("composite-" + initial.joinToString("-") { it.seam.selfId.value })
            return if (joined.fitsAHello()) joined else PeerId("composite-${random.nextLong().toHexString()}${random.nextLong().toHexString()}")
        }

        private fun PeerId.fitsAHello() = value.encodeToByteArray().size <= PlyFrame.MAX_ID_BYTES

        /** 0 stands for no name. */
        private fun nonZero(random: Random): Long {
            while (true) random.nextLong().let { if (it != PlyFrame.NO_NAME) return it }
        }
    }
}

/** What a composite over [plies] says. It sends every frame by `sendTo`, so its reach is its own and not theirs. */
private fun leastOf(
    plies: List<TransportCapability>,
    availability: FabricAvailability,
    confirmsFlush: Claim,
): TransportCapability = TransportCapability(
    roles = plies.flatMap { it.roles }.toSet(),
    availability = availability,
    encrypted = plies.map { it.encrypted }.least(NO_PLY),
    confirmsFlush = confirmsFlush,
    watchesPath = plies.map { it.watchesPath }.least(NO_PLY),
    reach = Reach.DIRECT,
    features = plies.map { it.features }.least(NO_PLY),
)
