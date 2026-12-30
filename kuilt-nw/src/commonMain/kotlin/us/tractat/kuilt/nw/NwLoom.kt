package us.tractat.kuilt.nw

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock as withMutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.core.CloseReason
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.FabricAvailability
import us.tractat.kuilt.core.Reach
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.core.TransportRole
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.LoomDefaults
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.fabric.Claim
import us.tractat.kuilt.core.fabric.FeatureSupport
import us.tractat.kuilt.core.fabric.LinkFeatures
import us.tractat.kuilt.core.freshPeerId
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

private val log = KotlinLogging.logger("us.tractat.kuilt.nw.NwLoom")

/**
 * Thrown by [NwLoom.weave] when no peer is reached within the weave timeout — the fabric never wove — or
 * when the seam tears first, or a previous session on the loom never finishes closing.
 *
 * A plain [Exception], deliberately **not** a [kotlin.coroutines.cancellation.CancellationException]:
 * the earlier code rethrew the raw [TimeoutCancellationException], so a caller wrapping [NwLoom.weave]
 * in `runCatchingCancellable` saw it as its OWN structured cancellation and rethrew — an unreachable
 * fabric masqueraded as caller cancellation. This distinct type lets callers catch a fabric failure.
 *
 * Its [message] carries the deadline **and** the formation state that explains it — the same
 * `key=value` line [NwLoom.dumpFormationState] renders, appended after a ` | ` (#2386). Treat it as
 * diagnostic text, not a parseable format: read [NwLoom.dumpFormationState] if you want the state.
 */
public class NwUnreachableException(message: String) : Exception(message)

/**
 * Full-mesh [Loom] over an [NwApi] — Apple Network.framework's peer-to-peer fabric.
 *
 * ## Symmetric full mesh (advertise + browse + dial)
 * There is no client/server split. Both roles do exactly the same thing on [weave]:
 * **advertise** ([NwApi.startListening]) so peers can find this one, **browse**
 * ([NwApi.startBrowsing]) to find other peers, and **auto-dial** ([NwApi.connect]) every
 * discovered endpoint. Each unordered pair therefore double-dials (both ends dial); the
 * redundant connection is given up by the mesh below [NwSeam]. Discovery is by
 * Bonjour [serviceType], so the advertised *service name* does not gate who connects — but it IS the
 * dial target, which mDNS re-resolves at connect time, so it must name exactly one device: **both**
 * rendezvous arms advertise this peer's own [selfId] (ADR-005 / #2416). Under [Rendezvous.New] that
 * used to be the session name, shared by every peer, which made a dial armed for one peer able to land
 * on another — or on self.
 *
 * ## Redial with unbounded backoff (#1513)
 * Dialling is not one-shot. A [RedialCoordinator] keeps an outstanding dial for every
 * discovered-but-not-currently-connected endpoint, backing off exponentially
 * ([INITIAL_REDIAL_BACKOFF] → double → ceiling [MAX_REDIAL_BACKOFF]) with jitter drawn from the
 * loom's injected [random], **unbounded** (no attempt cap) for as long as the seam is open. It reads
 * [NwSeam.settledEndpoints] to know which endpoints are already reached (a connected peer's endpoint,
 * or a self-resolved endpoint) and dials only the complement; the moment an endpoint settles the loop
 * parks, and the moment its peer drops (the seam re-forms to [us.tractat.kuilt.core.SeamState.Weaving],
 * #1513) it redials. A fresh `endpointFound` sighting resets that endpoint's backoff. So does this device's own path when it comes
 * back or gains an interface ([NwApi.pathState]), and the next dial is then made at once. The whole
 * mechanism lives on the seam scope, so [Seam.close] cancels it.
 *
 * ## Deferring the dial until identity resolves (#1709)
 * A browse `add` can arrive BEFORE the endpoint's TXT record does, so [NwEndpoint.id] is briefly the
 * [NwEndpoint.serviceName] backstop rather than the peer's `PeerId`. When an endpoint arrives with
 * `identityResolved = false` under the serviceName this loom itself advertises, the dial is
 * **deferred**: the endpoint might be self, and there is no way to tell yet. It is neither dialled nor
 * rostered into [visiblePeers] until identity settles one way or the other. The deferral is **bounded**
 * by [IDENTITY_GRACE] so a peer that publishes no TXT at all is still reached — see that constant.
 *
 * Since ADR-005 (#2416) the advertised name IS `selfId.value`, so the backstop id equals the resolved
 * TXT id and the pre-dial self-filter already fires on an unresolved *self* sighting. That makes this
 * deferral near-redundant on both arms; it is retained deliberately (its retirement is its own PR, so a
 * revert-check can isolate either half) and still covers a sighting whose id and serviceName diverge.
 * No current build advertises one: the JVM bridge did while its dylib published a UUID of its own in the
 * TXT record, until #3954 had `RealNwApi` publish the name it advertises; an older bridge peer still may.
 *
 * ## UUID self-identity (#1405)
 * [selfId] defaults to a fresh random UUID via [freshPeerId], so two devices never mint the same
 * identity and collide the instant they meet — unlike a per-loom monotonic counter.
 *
 * ## A chosen id (#3954)
 * A weave whose [Rendezvous.selfId] chooses an id is woven as that id instead of [selfId]: the seam
 * presents it to every peer, and it is the name this peer advertises and the id it skips as
 * itself. One session at a time still holds, so a weave choosing another id while a session is live
 * is refused like any other second rendezvous.
 *
 * ## Await-first-peer, or return alone
 * By default ([NwWeaveReturn.OnFirstPeer]) [weave] does not return until the seam has resolved its first
 * remote peer (mirrors the role-split conformance contract: `host()`/`join()` both return *connected*
 * seams). If no peer resolves within [weaveTimeout] the seam is closed [CloseReason.Unreachable] and [weave]
 * throws [NwUnreachableException] — a plain exception, NOT a `CancellationException`, so a caller wrapping
 * `weave` in `runCatchingCancellable` sees a fabric failure rather than its own cancellation.
 *
 * A loom built with [NwWeaveReturn.AtOnce] returns as soon as the seam is listening and browsing, with this
 * peer alone in it and its state `Weaving` (#4384). The seam goes on advertising and accepting until it is
 * closed, and peers join it as they arrive. That is the lobby a device opens first: alone, it has to stay
 * listed until somebody comes. A repeat of the same rendezvous gets the live seam too, once the weave that
 * started it has it listening and browsing; if that weave fails or is cancelled first, the repeat starts afresh.
 *
 * **[weaveTimeout] of [Duration.INFINITE] is not a way to wait alone.** The weave would never return while
 * alone, and the `nw.loom.formation-stuck` WARN that [dumpFormationState] feeds, first logged at half the
 * timeout, would never be logged for this loom's seams, even one stuck for an hour.
 *
 * ## One session at a time (#3031)
 * A device has one [NwApi] and [NwApi.bytesReceived] has one collector, so this loom holds at most one live
 * seam, and that is the first thing [weave] looks at:
 *  - **The same rendezvous while that seam is live** gets that seam, once it has a peer, so a re-weave heals in
 *    place. A seam here re-forms by itself (`Woven → Weaving → Woven`), which is the same-instance heal a
 *    joiner's `reweave` asks for. The seam stays its first caller's: a repeat that times out throws and leaves
 *    it open.
 *  - **Any other rendezvous while that seam is live** is a different session, which cannot run beside it. It
 *    is refused with an [IllegalStateException], thrown at the caller. Sharing the seam would merge two
 *    sessions without telling either.
 *  - **After the seam is closed**, a weave starts fresh, waiting first until the closed seam has finished with
 *    the binding ([NwSeam.tornDown]), or [weaveTimeout] if it never does. `Torn` is published before the last
 *    collector has let go of the byte stream and before the close's `stopListening` has run, and a new session
 *    overlapping either of those loses its bytes or its listener. A repeat already waiting on a seam that
 *    closes is the same case, and it starts fresh the same way.
 *
 * **To start another session, wait for the old one to be closed, which for a room means waiting for `leave` to
 * return.** Do not react to `MembershipEvent.HostLost`, which a room emits before its `leave` closes the seam.
 * In that window the seam is still live, so a different rendezvous is refused with the [IllegalStateException]
 * above, and a repeat of the same one can be answered with a seam about to close.
 *
 * A second room built over the same tag while the first is live cannot be told from a re-weave, so it gets the
 * same seam. Two looms over one [NwApi] cannot be seen from here at all: the second seam's collection fails, and
 * that seam tears itself ([CloseReason.Error]) and fails its [weave]. Its close then stops the listener and the
 * browser on that binding, which are the first seam's. Only a consumer-authored [NwApi] can reach this, since
 * this module's own factories build one binding per loom.
 *
 * ## An unavailable binding
 * A loom whose binding reports [FabricAvailability.Unavailable] — the JVM's `appleNwLoom` anywhere but
 * macOS-arm64 — refuses every weave with an [IllegalStateException] carrying the reason, before anything
 * listens or browses. That is the same exception type as a second rendezvous above, so tell the two apart by
 * [availability] before weaving rather than by the exception.
 *
 * ## Closing a seam
 * `close` on a woven seam hangs up every link, then stops listening and browsing, and finishes even if its caller
 * is cancelled halfway (#4378). **So a `withTimeout` around it does not cut it short.** It waits for a listen or a
 * browse still starting, and then for one short call per link and two more. This library's own bindings do not
 * wait for the network or a peer in any of them. An [NwApi] of yours that never returns from one keeps `close`
 * waiting for ever, and the next [weave] fails after [weaveTimeout].
 *
 * ## Closing (#4192)
 * [close] ends the loom: every later [weave] throws [IllegalStateException] and [capability] reports
 * [FabricAvailability.Unavailable], and a weave still waiting for its first peer fails promptly with that
 * [IllegalStateException] rather than running out [weaveTimeout]. It then releases what this loom owns,
 * once. A loom built over a binding you passed in owns nothing, so closing it never closes your [NwApi]. A
 * loom from the desktop JVM's `appleNwLoom` owns the bridge it opened, and closing it destroys the bridge's
 * native runtime: at once, or, if a native call is in flight, as soon as that call returns. A dropped loom
 * otherwise leaves that to the garbage collector. On the Apple targets there is no native runtime of the
 * loom's own to release, so closing only ends the loom.
 *
 * **Close the seam first, which for a room means waiting for `leave` to return.** A seam still open when
 * its loom closes is not closed with it: on the JVM its binding is gone, so its sends fail, a redial or a
 * re-listen fails, and the departure of a peer may never reach it.
 *
 * ## A peer that stops reading
 * Each peer has a queue of its own, so a broadcast returns once its frame is in every queue. It waits only while a queue has no room: more than
 * [maxQueuedBytes] waiting. A peer that is slow holds a sender to its own pace that way, and stays. A `sendTo` returns once the transport has the whole
 * frame.
 *
 * A peer whose app takes nothing at all for [stallBound] has stopped reading, as a suspended app has, and one whose app does not collect `incoming`. It is
 * dropped from [Seam.peers], and may come back at once. If the same happens again within two minutes, it is kept out: for [stallBound] at first, and
 * for twice as long each time, up to two minutes. So a broadcast is held up by such a peer for [stallBound] at most, while its network path is
 * up (#4368). Time with the path out does not count, and [wovenPathGrace] limits each outage.
 *
 * **Frames can go missing while their peer stays.** Two phones may have two links for a moment, and give one up. If that one fails, what was handed to it
 * and not confirmed may or may not have arrived, up to 256 KiB. It is not sent again, and later frames do arrive. An app that must have every
 * frame needs a way to notice a gap, as a replicated structure has.
 *
 * What a broadcast left in a queue is lost if the seam closes. Call [Seam.flush] first.
 *
 * ## Scope
 * The seam's collectors and this loom's discovery and dial loops run on
 * `CoroutineScope(currentCoroutineContext() + SupervisorJob())`, inheriting the caller's dispatcher
 * (so tests keep virtual time) with an independent [SupervisorJob] cancelled when the seam is closed.
 *
 * @param api         the Network.framework binding (real `RealNwApi`, or `FakeNwApi` under test).
 * @param serviceType the Bonjour service type both advertised and browsed; peers with the same type meet.
 * @param selfId      this peer's stable identity, presented by a weave that chooses none; defaults to a
 *   fresh random UUID ([freshPeerId], #1405).
 * @param policy      inbound delivery policy for each woven [Seam] (default [DeliveryPolicy.Reliable]). With
 *   [us.tractat.kuilt.core.Overflow.FAIL], a frame that finds the buffer full costs its peer the link, and not the session. The peer leaves
 *   [Seam.peers], the log has a warning, and that frame and those behind it are lost. It may come back at once.
 * @param random      what chooses between two links to one peer, and the jitter of a redial. A test passes a seeded one, so that
 *   each run chooses the same.
 * @param weaveTimeout how long [weave] waits for the first peer before throwing
 *   [NwUnreachableException] (default [DEFAULT_WEAVE_TIMEOUT]). Injectable (#1447 item 1) so a
 *   "wait for a friend" lobby can pass a generous value and hold the session open far longer than the
 *   default; deliberately NOT infinite by default. Tests inject a small value. It also bounds the wait for a
 *   previous session to finish closing, and sets the formation dump's schedule, under either [weaveReturns].
 * @param wovenPathGrace how long a path-lost (`ready → waiting`) connection is given to recover before
 *   the woven seam tears it as [CloseReason.Unreachable] (#1478); default [DEFAULT_WOVEN_PATH_GRACE]
 *   (10s), injectable for tests. Positive and finite.
 * @param weaveReturns when [weave] returns: once the seam has a peer (default [NwWeaveReturn.OnFirstPeer]),
 *   or at once, alone ([NwWeaveReturn.AtOnce]); see *Await-first-peer, or return alone* above.
 * @param maxQueuedBytes how many bytes may wait to be sent to one peer. A send to a peer with more than that
 *   waiting waits for room (default [DEFAULT_MAX_QUEUED_BYTES], 4 MiB). Positive.
 * @param stallBound how long a peer may take none of what it is sent before the seam drops it. Time with its network path out
 *   does not count (default [DEFAULT_STALL_BOUND], 10s): see *A peer that stops reading* above. At least 1 ms, and finite.
 * @param replacementBound how long, in all, a link may take to finish what is on its way there once another link to that peer has
 *   replaced it (default [DEFAULT_REPLACEMENT_BOUND], 30s). Then it is closed. Positive and finite.
 * @param ownedBinding what [close] releases: the binding when a kuilt factory opened it for this loom
 *   alone, else [NOT_OWNED]. Shared with `:kuilt-nw-sockets`, whose factory owns its binding too.
 * @throws IllegalArgumentException if one of the limits is out of its range.
 */
public class NwLoom @NwInternalApi public constructor(
    private val api: NwApi,
    private val serviceType: String,
    public val selfId: PeerId,
    private val policy: DeliveryPolicy,
    private val random: Random,
    private val weaveTimeout: Duration,
    private val wovenPathGrace: Duration,
    private val weaveReturns: NwWeaveReturn,
    private val maxQueuedBytes: Int,
    private val stallBound: Duration,
    private val replacementBound: Duration,
    private val ownedBinding: AutoCloseable,
) : Loom, AutoCloseable {

    init {
        // Here and not only at the weave, which would fail far from the call that named the value.
        require(maxQueuedBytes > 0) { "maxQueuedBytes must be positive (got $maxQueuedBytes)" }
        require(stallBound.isFinite() && stallBound >= 1.milliseconds) { "stallBound must be finite and at least 1 ms (got $stallBound)" }
        require(wovenPathGrace.isFinite() && wovenPathGrace.isPositive()) { "wovenPathGrace must be positive and finite (got $wovenPathGrace)" }
        require(replacementBound.isFinite() && replacementBound.isPositive()) { "replacementBound must be positive and finite (got $replacementBound)" }
    }

    /**
     * A loom over a binding you supply. It does not own [api], so [close] ends the loom and leaves [api]
     * to you. The parameters are the class's.
     */
    public constructor(
        api: NwApi,
        serviceType: String,
        selfId: PeerId = freshPeerId(),
        policy: DeliveryPolicy = DeliveryPolicy.Reliable,
        random: Random = Random.Default,
        weaveTimeout: Duration = DEFAULT_WEAVE_TIMEOUT,
        wovenPathGrace: Duration = DEFAULT_WOVEN_PATH_GRACE,
        weaveReturns: NwWeaveReturn = NwWeaveReturn.OnFirstPeer,
        maxQueuedBytes: Int = DEFAULT_MAX_QUEUED_BYTES,
        stallBound: Duration = DEFAULT_STALL_BOUND,
        replacementBound: Duration = DEFAULT_REPLACEMENT_BOUND,
    ) : this(
        api, serviceType, selfId, policy, random, weaveTimeout, wovenPathGrace, weaveReturns,
        maxQueuedBytes, stallBound, replacementBound, ownedBinding = NOT_OWNED,
    )

    private val _visiblePeers = MutableStateFlow<Set<NwEndpoint>>(emptySet())

    /**
     * The endpoints this loom currently sees while browsing — a live *discovery* roster for a lobby view
     * (Phase 5), distinct from a woven [Seam.peers] set (resolved, connected identities). An endpoint is
     * added when the browser first reports it ([NwApi.endpointFound]) and **pruned** when the browser
     * reports it removed ([NwApi.endpointLost], #1447 item 2), so a departed peer does not linger as a
     * ghost. Removal is best-effort (a binding with no removal signal never prunes), so this is a *hint*
     * for a lobby UI, never authoritative membership — that is [Seam.peers]' job.
     */
    public val visiblePeers: StateFlow<Set<NwEndpoint>> = _visiblePeers.asStateFlow()

    /**
     * One [weave]'s session: the rendezvous that started it, the id it is woven as, the seam and the scope
     * it runs on, the dial campaign driving it, and the name this loom asked to advertise.
     */
    private class Formation(
        val rendezvous: Rendezvous,
        val selfId: PeerId,
        val seam: NwSeam,
        val scope: CoroutineScope,
        val redial: RedialCoordinator,
        val requestedServiceName: String,
    ) {
        /**
         * Set once the weave that started this session is about to return its seam: listening, browsing and, under
         * [NwWeaveReturn.OnFirstPeer], reached. A repeat under [NwWeaveReturn.AtOnce] waits for it, so that it is
         * not handed a seam still being set up, which the starter may yet discard (#4384 review).
         */
        val formed = MutableStateFlow(false)
    }

    /** Guards [formation]. A plain lock, not confinement: [dumpFormationState] is callable from any thread. */
    private val formationLock = reentrantLock()

    /**
     * The session this loom holds. Set by [weave] before it awaits its first peer; cleared once the seam is
     * [torn down][NwSeam.tornDown], and not before, because that is what a later weave has to wait for. So a
     * value here may read `Torn` and still be releasing the binding. Guarded by [formationLock].
     */
    private var formation: Formation? = null

    /**
     * Set once by [close]. **Written only under [formationLock]**, and read under it wherever a decision
     * rests on it, so [startSession]'s check and its write of [formation] are one step against [close]
     * (#4192 review). It is a flow so that a weave waiting for its first peer also wakes on it.
     */
    private val closed = MutableStateFlow(false)

    private fun isClosed(): Boolean = formationLock.withLock { closed.value }

    /**
     * End this loom and release what it owns: see *Closing* in the class KDoc. Idempotent; only the first
     * call releases anything. A weave still waiting for its first peer fails promptly with
     * [IllegalStateException]. A seam already returned is not closed by it; close that first.
     */
    override fun close() {
        val first = formationLock.withLock { (!closed.value).also { closed.value = true } }
        if (first) ownedBinding.close()
    }

    private fun refuseClosed(): Nothing = error("nw weave refused: ${CLOSED.reason}")

    /**
     * Serializes [weave]'s decision to answer with the held session or start another, so two callers cannot
     * both start one. A [Mutex] rather than [formationLock] because the decision can wait out a close, and
     * starting a session runs the seam's collectors up to their first suspension.
     */
    private val weaveMutex = Mutex()

    /**
     * A one-line, `grep`-able snapshot of the session this loom holds: what this peer advertises, what it can
     * see, what it has stopped dialling and **why**, what it is still dialling and how hard, which links
     * exist, and what the radio says (#2420). A session still closing renders as `state=Torn`, because it still
     * holds the binding; `formations=none` means it has let go, and a weave would start at once.
     *
     * ## Why this exists
     * This fabric's failure mode is **silence**. A redialer parked on a wrongly-settled endpoint emits
     * nothing for the seam's whole lifetime, so a wedged device and an idle one produce identical logs —
     * which is what made #2416 a two-device forensic exercise (pull both phones' stores, decode, correlate
     * by hand) rather than a one-line read. This is the fabric-side equivalent of the Raft/warp sim
     * harnesses' `dumpState()`: a hang that names its own state.
     *
     * The loom calls it on a bounded geometric schedule while a formation is stuck (see
     * [MAX_FORMATION_DUMP_INTERVAL]) and once on the [weave] timeout path, logging the result at WARN under
     * `nw.loom.formation-stuck`. It is public so a consumer can also pull it on demand — from a "still
     * connecting…" UI timeout, a crash reporter, or an integration harness — and it is safe to call at any
     * time: it takes no lock it does not already need and changes no decision.
     *
     * The returned body carries no event tag; the loom's own emission prefixes `nw.loom.formation-stuck`.
     * A caller logging it itself should include an equivalent marker, or the line is unfindable in a
     * capture.
     */
    public fun dumpFormationState(): String {
        val held = formationLock.withLock { formation }
            ?: return "self=${selfId.value} serviceType=$serviceType formations=none (no seam is being woven)"
        return render(held)
    }

    /** Compose one formation's line from its three collaborators' read-only snapshots. */
    private fun render(formation: Formation): String = renderFormationDump(
        selfId = formation.selfId.value,
        serviceType = serviceType,
        requestedName = formation.requestedServiceName,
        effectiveName = api.advertisedName.value,
        seam = formation.seam.formationSnapshot(),
        redial = formation.redial.snapshot(),
        visible = _visiblePeers.value,
        path = api.pathState.value,
        listener = api.listenerState.value,
    )

    /**
     * The ONE site that emits `nw.loom.formation-stuck`, so the curated field trail's level guard is
     * checking the level the line is actually written at (the tag is a literal here, never a parameter).
     *
     * WARN: it fires only when something is already wrong, and WARN is retained by a release device's
     * store — measured during the #2425 wedge, a field capture held 664 INFO / 7 WARN / 1 ERROR and **zero**
     * DEBUG records, in a store that had not wrapped.
     *
     * Takes an already-[render]ed [state] rather than the [Formation], because the timeout path below needs
     * the *same* string in two places — this line and the [NwUnreachableException] — and rendering twice
     * there would produce two different answers: the log is written before `discardUnreturnedSeam` and the
     * throw happens after it, and `close` wipes `settledEndpoints` and cancels every redialer. One render,
     * two readers, no way for them to disagree (#2386).
     */
    private fun logFormationStuck(reason: String, state: String) {
        log.warn { "nw.loom.formation-stuck reason=$reason $state" }
    }

    /**
     * Dump [formation]'s state on a bounded geometric schedule for as long as it is stuck (#2420).
     *
     * **Trigger — stuck, not merely unwoven.** A dump is emitted only while the seam is not
     * [SeamState.Woven] **and** this formation has an endpoint it knows about: "we can see somebody and have
     * not connected". An idle device with nobody around emits nothing, ever, which is what keeps this from
     * being noise on every app that opens a lobby and waits. The "somebody" test is
     * [NwRedialSnapshot.sawSomebody] rather than a non-empty [visiblePeers] — see that property for why the
     * roster alone would go quiet in exactly one wedge shape.
     *
     * **Schedule — geometric, and it cannot spam.** First at `weaveTimeout / 2` (so the state that explains
     * a timeout is already in the trail before the timeout fires), then ×[FORMATION_DUMP_GROWTH] each time,
     * capped at [MAX_FORMATION_DUMP_INTERVAL]. The wait is `withTimeoutOrNull` on "did we become Woven",
     * so the timer both **elapses only while unwoven** and is **cancelled the instant the seam weaves** —
     * one mechanism for both obligations, rather than a timer plus a racing cancel. Weaving resets the
     * schedule, so a `Woven → Weaving` re-form (#1513) is re-armed at the first interval rather than
     * inheriting a five-minute silence.
     *
     * With the default 30 s weave timeout that is 15 s, 60 s, 240 s, then 300 s apart: about a dozen lines
     * across an hour of wedge, against the ~3600 a per-second poll would write. [SeamState.Torn] ends the
     * loop; the seam's scope is cancelled on close anyway, so this is belt-and-braces for a binding that
     * latches Torn without tearing the scope down.
     *
     * Note that within ONE weave attempt at most one periodic dump can fire — the second would be due at
     * `2.5 × weaveTimeout`, past the timeout that closes the seam. The repeating schedule is for the seam
     * that WOVE and then lost its peer for good: #1513 re-forms `Woven → Weaving` rather than tearing, so
     * that seam lives for as long as the consumer holds it, and it is the shape a device sits in for an
     * hour. A seam woven with [NwWeaveReturn.AtOnce] lives as long from the start, so one that sees a peer
     * it cannot reach gets the whole schedule too.
     *
     * **No timer is armed on a device that has seen nobody.** The park below is not an optimisation: a
     * timer that re-arms forever with nothing to report is a coroutine that never lets its scheduler go
     * idle, and it would make every idle lobby pay for a diagnostic that could not produce a line. It waits
     * on the coordinator's monotone [RedialCoordinator.armedEndpoints] rather than on [visiblePeers] —
     * see that property for why a prunable roster is the wrong thing to park on.
     */
    private suspend fun formationStuckLoop(formation: Formation) {
        // Never zero: `withTimeoutOrNull(ZERO)` returns immediately without suspending, which would spin.
        val firstInterval = (weaveTimeout / 2).coerceAtLeast(1.milliseconds)
        while (true) {
            if (formation.seam.state.first { it !is SeamState.Woven } is SeamState.Torn) return
            formation.redial.armedEndpoints.first { it > 0 }
            var interval = firstInterval
            while (true) {
                val wove = withTimeoutOrNull(interval) { formation.seam.state.first { it is SeamState.Woven } }
                if (wove != null) break // woven → stop dumping and re-arm from the top on the next un-weave
                if (formation.seam.state.value is SeamState.Torn) return
                if (formation.redial.snapshot().sawSomebody) {
                    logFormationStuck("stuck-for>=$interval", render(formation))
                }
                interval = (interval * FORMATION_DUMP_GROWTH).coerceAtMost(MAX_FORMATION_DUMP_INTERVAL)
            }
        }
    }

    override fun capability(): TransportCapability =
        nwCapability(
            roles = NW_ROLES,
            availability = if (isClosed()) CLOSED else api.availability(),
            watchesPath = Claim.No("not every binding has a path monitor: a session says so once one has reported"),
        )

    override suspend fun weave(rendezvous: Rendezvous): Seam {
        // A binding that knows it cannot work here says so before anything listens: the JVM bridge off macOS
        // (#4189), or a closed loom (#4192). Without this a weave would listen for `weaveTimeout` and then
        // blame an unreachable peer. `Loom.capability` names this shape: a loom that reports Unavailable is
        // one whose weave throws.
        (availability() as? FabricAvailability.Unavailable)?.let { error("nw weave refused: ${it.reason}") }
        while (true) {
            val (session, started) = weaveMutex.withMutex {
                val held = heldSessionAfterAnyClose()
                when {
                    held == null -> startSession(rendezvous) to true
                    held.rendezvous == rendezvous -> held to false
                    // Kinds, never the rendezvous: `join` takes any Tag, and a room key is the bearer
                    // secret on this fabric whatever type carries it (#4122).
                    else -> error(
                        "NwLoom holds a live session (${held.rendezvous::class.simpleName}) and one NwApi carries " +
                            "one session: close its seam before weaving another (${rendezvous::class.simpleName}).",
                    )
                }
            }
            if (started) return formSession(session)
            // `null` is a seam that closed while this repeat waited on it: round again, to wait out the close
            // and start fresh. Each turn either returns, throws, or found a session that closed in the meantime.
            awaitHeldSession(session)?.let { return it }
        }
    }

    /**
     * The session this loom holds if it is live, or `null` when a new one may start, which can mean waiting
     * out a close still in flight.
     *
     * Bounded by [weaveTimeout] like the other waits in [weave]: a close that never finishes is a failure to
     * reach anyone, and a weave does not get to hang on it.
     */
    private suspend fun heldSessionAfterAnyClose(): Formation? {
        val held = formationLock.withLock { formation } ?: return null
        if (held.seam.state.value !is SeamState.Torn) return held
        withTimeoutOrNull(weaveTimeout) { held.seam.tornDown.await() }
            ?: throw NwUnreachableException(
                "nw weave: the previous session on serviceType=$serviceType did not finish closing within $weaveTimeout",
            )
        return null
    }

    /**
     * Answer a repeat of the rendezvous with the session already held, keeping [weave]'s promise: under
     * [NwWeaveReturn.OnFirstPeer] a seam with a peer, under [NwWeaveReturn.AtOnce] one its starter has finished
     * setting up ([Formation.formed]). Never closes it on the way out, by timeout or by this caller's cancellation:
     * the seam belongs to whoever started it, and a peer may yet come back.
     *
     * Returns `null` when the seam closes during the wait, which says nothing about whether a peer can be
     * reached: a room emits `HostLost` before its `leave` closes the seam, so a consumer reacting to it gets
     * here first. It throws only for the wait that really did run out.
     */
    private suspend fun awaitHeldSession(session: Formation): Seam? {
        val seam = session.seam
        log.info { "nw.loom.weave-repeat self=${session.selfId.value} rendezvous=${session.rendezvous::class.simpleName} state=${seam.state.value} → the live seam" }
        val settled = when (weaveReturns) {
            NwWeaveReturn.OnFirstPeer -> withTimeoutOrNull(weaveTimeout) { awaitFirstPeerTornOrClosed(seam) } != null
            // A lone seam is the answer, as it was to the weave that started it, once that weave has set it up. A
            // starter that fails or is cancelled first discards it, which tears it, and this caller goes round again.
            NwWeaveReturn.AtOnce -> withTimeoutOrNull(weaveTimeout) { awaitFormedTornOrClosed(session) } != null
        }
        // Closed first: the starter's own weave discards an unreturned seam on close, so `Torn` here can be
        // that discard, and rounding again would only reach the same refusal later.
        if (isClosed()) refuseClosed()
        if (seam.state.value is SeamState.Torn) return null
        if (settled) return seam
        val unmet = when (weaveReturns) {
            NwWeaveReturn.OnFirstPeer -> "has no peer"
            NwWeaveReturn.AtOnce -> "was still being set up"
        }
        throw NwUnreachableException(
            "nw weave: the session on serviceType=$serviceType $unmet after $weaveTimeout | ${render(session)}",
        )
    }

    /** As [awaitFirstPeerTornOrClosed], with the session [formed][Formation.formed] in place of a first peer. */
    private suspend fun awaitFormedTornOrClosed(session: Formation): Boolean =
        combine(session.formed, session.seam.state, closed) { formed, state, loomClosed ->
            formed || state is SeamState.Torn || loomClosed
        }.first { it }

    /**
     * Wait until [seam] has a peer, tears, or this loom is [closed]. Returns `true` so a `withTimeoutOrNull`
     * around it can tell finishing from expiring. The closed arm is what lets [close] end a weave still
     * waiting here, rather than leave it to run out [weaveTimeout] against a released binding and then blame
     * an unreachable peer (#4192 review).
     *
     * It reads the state alone: a seam is `Woven` exactly while it has a peer, and the mesh changes the two in one step (#4395).
     */
    private suspend fun awaitFirstPeerTornOrClosed(seam: NwSeam): Boolean =
        combine(seam.state, closed) { state, loomClosed ->
            state !is SeamState.Weaving || loomClosed
        }.first { it }

    /** Build a session and take the [formation] slot. The listen, the browse and the wait are [formSession]'s. */
    private suspend fun startSession(rendezvous: Rendezvous): Formation {
        // The id this session is woven as: the one the rendezvous chooses, else the loom's own (#3954).
        // Everything below that names this peer names it, so the far side sees one id everywhere.
        val selfId = rendezvous.selfId ?: this.selfId
        // Derive from the caller so background work runs on the test dispatcher; independent Job
        // so seam close() cancels only this session's coroutines.
        val seamScope = CoroutineScope(currentCoroutineContext() + SupervisorJob())
        // NW_ROLES, not capability(): the seam takes ROLES only. Its availability may come from the path
        // monitor and nowhere else — `capability().availability` is a platform-support answer (#1712).
        val seam = NwSeam(
            selfId, api, seamScope, random, policy, wovenPathGrace,
            staticRoles = NW_ROLES, maxQueuedBytes = maxQueuedBytes, stallBound = stallBound,
            replacementBound = replacementBound,
        )

        // Per-peer, NOT the session name (ADR-005 / #2416). Every peer sharing one instance name made
        // the dial target ambiguous: identity comes from the TXT record, but the dial goes to a NAME
        // that mDNS re-resolves at connect time, so a dial armed for one peer could land on another —
        // or on self. `Rendezvous.Existing` already advertised `selfId.value`; both arms now agree, and
        // the pre-TXT fallback id (= serviceName) equals the resolved TXT id, so exactly one redialer
        // is armed per peer.
        val serviceName = selfId.value
        log.debug { "nw.loom.weave self=${selfId.value} serviceType=$serviceType serviceName=$serviceName rendezvous=${rendezvous::class.simpleName}" }

        // Subscribe to discovery BEFORE advertising/browsing (subscribe-before-trigger: the API's flows
        // are hot with no replay). The coordinator's endpointFound collector is UNDISPATCHED so it is live
        // before the first emit; it drives redial with backoff (#1513) instead of a one-shot dial.
        val redial = RedialCoordinator(
            api = api,
            seam = seam,
            scope = seamScope,
            selfId = selfId,
            // The name THIS loom advertises — the discriminator for the #1709 identity deferral: an
            // endpoint under this name whose identity has not resolved could be our own advertisement.
            advertisedServiceName = serviceName,
            random = random,
            onDiscovered = { endpoint -> _visiblePeers.update { it + endpoint } },
            onLost = { endpoint -> _visiblePeers.update { it - endpoint } },
        )
        redial.start()

        // Register the session BEFORE anything can go wrong, so a dump taken at any point from here on
        // describes a real one; deregister when the seam is torn down, which every exit reaches through
        // `NwSeam.close` — consumer close, weave timeout, caller cancellation, a failed byte stream. One
        // mechanism. By identity, because this can run after a waiter in [heldSessionAfterAnyClose] has
        // already started the next session.
        val session = Formation(rendezvous, selfId, seam, seamScope, redial, serviceName)
        // The closed check and the write are one step under the lock [close] writes under, so a close between
        // [weave]'s entry check and here cannot be missed (#4192 review). A refused session never listened;
        // its seam is discarded so the redialer started above stops with it.
        val taken = formationLock.withLock { (!closed.value).also { open -> if (open) formation = session } }
        if (!taken) {
            discardUnreturnedSeam(seam)
            refuseClosed()
        }
        seam.tornDown.invokeOnCompletion {
            formationLock.withLock { if (formation === session) formation = null }
        }
        // Not UNDISPATCHED: it subscribes to nothing that must be live before a trigger, and its first act
        // is a park. Cancelled with the seam's scope.
        seamScope.launch { formationStuckLoop(session) }
        return session
    }

    /** Listen, browse and await the first peer, for the session this [weave] call started. */
    private suspend fun formSession(session: Formation): Seam {
        val selfId = session.selfId
        val seam = session.seam
        val serviceName = session.requestedServiceName
        val seamScope = session.scope

        // The listen — including the FIRST one — belongs to the supervisor (#2449). `startListening` returns
        // Unit and the OS reports the registration later on a callback, so a failure is invisible to any
        // `runCatchingCancellable` around the call; and a listen that throws synchronously must still start
        // the campaign at attempt 1 rather than leave a supervisor parked on a verdict that never comes.
        // One call site, one failure policy.
        //
        // Await the first resolved remote so the returned seam is already connected. On ANY exit before
        // the seam is returned, the caller can never close() it — so we MUST close it here, or its scope
        // (a parentless SupervisorJob, NOT cancelled by the caller) leaks the RedialCoordinator loops,
        // which then dial every discovered endpoint at the backoff ceiling forever (#1513). Two exit paths:
        //  - timeout: the fabric never wove → close Unreachable and throw NwUnreachableException (NOT a
        //    TimeoutCancellationException, which a runCatchingCancellable caller would mistake for its own
        //    cancellation and rethrow). `withTimeoutOrNull` rather than a catch of that type, which would
        //    take the caller's own shorter `withTimeout` for ours (#4393);
        //  - ANY other throwable — crucially the CALLER cancelling while we await the first peer (the "wait
        //    for a friend" back-out: a user leaving the lobby, a withTimeout wrapper, scope teardown) —
        //    close the seam (under NonCancellable so the in-flight cancellation can't skip the close) and
        //    rethrow unchanged.
        //
        // The listen and the browse sit inside the `try` for the same reason: a caller cancelled at either
        // used to leak only a seam, and now it would also leave that seam holding this loom's one session.
        val settled = try {
            ListenSupervisor(api, seam, seamScope, serviceName, serviceType, selfId).startSeededWithInitialListen()
            browseOnce(session)
            // A loom that weaves alone does not wait: its seam goes on listening and browsing, and peers join it
            // later (#4384). The checks below still run, so a closed loom or a seam already torn is still refused.
            val waited = when (weaveReturns) {
                NwWeaveReturn.OnFirstPeer -> withTimeoutOrNull(weaveTimeout) { awaitFirstPeerTornOrClosed(seam) } != null
                NwWeaveReturn.AtOnce -> true
            }
            // A loom closed while this weave waited ends it here, promptly and with the close's reason; the
            // arm below discards the seam. Checked even when a peer also arrived: a closed loom returns no seam.
            if (isClosed()) refuseClosed()
            waited
        } catch (e: Throwable) {
            log.info { "nw.loom.weave-aborted self=${selfId.value} serviceType=$serviceType reason=${e::class.simpleName} → closing seam so redial stops" }
            discardUnreturnedSeam(seam)
            throw e
        }
        if (!settled) {
            log.info { "nw.loom.weave-timeout self=${selfId.value} serviceType=$serviceType after=$weaveTimeout → Unreachable" }
            // UNCONDITIONALLY, and BEFORE the discard — a failed weave must leave behind the state that
            // explains it, not a bare "timed out". Unconditional because the trigger's "did we see anybody"
            // guard exists to keep the PERIODIC dump off idle devices; here the formation has demonstrably
            // failed, and "we saw nobody at all for the whole timeout" is itself the finding. Before the
            // discard because `close` wipes `settledEndpoints` and cancels every redialer, so a dump taken
            // afterwards would report an empty, blameless seam.
            // ONE render, read twice: the WARN line a field capture reads, and the exception message a CI
            // reader reads (#2386). A Kotlin/Native failure renders through the results XML and log capture
            // is not guaranteed to reach it — on the two K/N lanes of `apple-nightly` it does not — so the
            // throwable is the only artifact that is always there, and a bare "no peer reached … within 30s"
            // makes a contended host indistinguishable from a broken fabric. Computed BEFORE the discard for
            // the same reason the log line is: `close` wipes `settledEndpoints` and cancels every redialer.
            val state = render(session)
            logFormationStuck("weave-timeout after=$weaveTimeout", state)
            discardUnreturnedSeam(seam)
            throw NwUnreachableException(
                "nw weave timed out: no peer reached for serviceType=$serviceType within $weaveTimeout | $state",
            )
        }
        // Torn without a timeout: the seam's own byte stream failed, or a repeat caller already holding it closed it.
        (seam.state.value as? SeamState.Torn)?.let { torn ->
            throw NwUnreachableException("nw weave: the seam tore before it reached a peer: ${torn.reason}")
        }
        log.debug { "nw.loom.wove self=${selfId.value} peers=${seam.peers.value.map { it.value }} state=${seam.state.value}" }
        session.formed.value = true
        return seam
    }

    /**
     * Start browsing. A browse that fails does not end the weave: a peer that finds this one can still dial it.
     *
     * [ensureActive] rather than `runCatchingCancellable`, as in [ListenSupervisor]'s `listenOnce`: a binding
     * that runs a `withTimeout` of its own throws a [TimeoutCancellationException] here without cancelling this
     * caller, and rethrown out of [weave] it would pass for the caller's cancellation (#4393).
     */
    private suspend fun browseOnce(session: Formation) {
        try {
            session.seam.startRole { startBrowsing(serviceType) }
        } catch (failure: Throwable) {
            currentCoroutineContext().ensureActive()
            log.debug(failure) { "nw.browse failed serviceType=$serviceType selfId=${session.selfId.value}" }
        }
    }

    /**
     * Close a seam [weave] wove but will never return, so its parentless [kotlinx.coroutines.SupervisorJob]
     * scope stops redialling every discovered endpoint forever (#1513). Shielded, because on both callers'
     * paths the throwable being handled may itself be this coroutine's cancellation and `Seam.close`
     * suspends.
     *
     * `try`/`catch (Throwable)` rather than `runCatchingCancellable` — the distinction this file documents at
     * `:41-48` and, until #1803, contradicted right here. Inside the shield this block's Job is parented to
     * [NonCancellable], so a `CancellationException` arriving here can only be one `close` minted itself (a
     * close-handshake `withTimeout` — non-conforming since #1826 put the "must not report failure as a
     * cancellation" obligation on `Seam.close` too, but a library cannot trust a consumer to honour it).
     * `runCatchingCancellable` rethrows exactly that case —
     * which would replace the caller's deliberate [NwUnreachableException] (or the original abort cause) with
     * a bare masquerading cancellation, silently cancelling the caller instead of failing it.
     */
    private suspend fun discardUnreturnedSeam(seam: Seam) {
        withContext(NonCancellable) {
            try {
                seam.close(CloseReason.Unreachable)
            } catch (failure: Throwable) {
                log.debug { "nw.loom.discard-close-failed self=${seam.selfId.value} reason=${failure::class.simpleName}" }
            }
        }
    }

    public companion object {
        /**
         * The BASE roles a Network.framework fabric plays: it both finds peers ([TransportRole.Discovery], via
         * Bonjour advertise+browse) and carries frames ([TransportRole.Data]). The single source of these
         * roles for both [capability] (pre-connect static) and the [NwSeam] capability seed (live per-session).
         * The pre-connect [capability] carries exactly this base set (no path observed yet). Per-session, the
         * live path monitor now folds the observed Wi-Fi medium ([TransportRole.WifiLan] infrastructure vs
         * [TransportRole.WifiDirect] peer-to-peer AWDL) ON TOP of this base — recovered from the BSD interface
         * name by [classifyWifiInterface] (#1554), the follow-up to #1541's availability-only reactive capability.
         */
        internal val NW_ROLES: Set<TransportRole> = setOf(TransportRole.Discovery, TransportRole.Data)

        /** The `ownedBinding` of a loom that owns nothing: closing it releases nothing. */
        internal val NOT_OWNED: AutoCloseable = AutoCloseable { }

        /** What a closed loom reports, and the reason its [weave] gives for refusing. */
        private val CLOSED = FabricAvailability.Unavailable("this NwLoom is closed")

        /** How long [weave] waits for the first peer before declaring the fabric [CloseReason.Unreachable]. */
        public val DEFAULT_WEAVE_TIMEOUT: Duration = LoomDefaults.WEAVE_TIMEOUT

        /**
         * How long a path-lost (`ready → waiting`) connection is given to recover before the woven seam
         * evicts the peer and tears the connection as [CloseReason.Unreachable] (#1478) — the public
         * name for the fabric's grace window, so a consumer (or an out-of-tree hardware harness) can
         * read the shipping value rather than mirroring the literal.
         *
         * The value itself lives on `NwSeam`, which is `internal`; this is the one exported alias.
         */
        public val DEFAULT_WOVEN_PATH_GRACE: Duration = NwSeam.DEFAULT_WOVEN_PATH_GRACE

        /** How many bytes may wait to be sent to one peer: 4 MiB. A starting value to tune, not a derived one (#4368). */
        public const val DEFAULT_MAX_QUEUED_BYTES: Int = NwSeam.DEFAULT_MAX_QUEUED_BYTES

        /**
         * How long a peer may take none of what it is sent before it is dropped: 10s. A starting value to tune, not
         * a derived one (#4368).
         */
        public val DEFAULT_STALL_BOUND: Duration = NwSeam.DEFAULT_STALL_BOUND

        /**
         * How long, in all, a duplicate link may take to finish its message once another has replaced it: 30s. A
         * starting value to tune, not a derived one. Keep it well above the stall bound (#4368).
         */
        public val DEFAULT_REPLACEMENT_BOUND: Duration = NwSeam.DEFAULT_REPLACEMENT_BOUND

        /** First redial backoff after a dial that has not (yet) connected (#1513). */
        internal val INITIAL_REDIAL_BACKOFF: Duration = 250.milliseconds

        /**
         * How long one dial may take to open. It is given up then, and dialled again after the backoff.
         *
         * A dial can hang without opening or failing: to a phone that sleeps, or over a path that is out. Another beside it would
         * not do better, and each one that a sleeping phone has not answered may still open once it wakes.
         */
        internal val DIAL_BOUND: Duration = 10.seconds

        /** Ceiling the redial backoff doubles up to — a gone endpoint's dials keep failing fast here (#1513). */
        internal val MAX_REDIAL_BACKOFF: Duration = 5.seconds

        /**
         * Factor the formation-stuck dump interval grows by after each dump (#2420).
         *
         * Four, not two: doubling from `weaveTimeout / 2` takes ~7 dumps to reach
         * [MAX_FORMATION_DUMP_INTERVAL] where ×4 takes 3, and the interesting state changes fastest in the
         * first seconds of a formation and then stops changing at all. A wedge that has lasted a minute is
         * unlikely to say anything new at 2 minutes that it did not say at 1.
         */
        internal const val FORMATION_DUMP_GROWTH: Int = 4

        /**
         * Ceiling on the formation-stuck dump interval (#2420) — a permanently wedged seam settles to one
         * line every five minutes and stays there for as long as the consumer keeps it open.
         *
         * Bounded on both sides deliberately. Uncapped growth would make a long-lived stuck seam go silent
         * again, which is the exact failure this whole mechanism exists to remove; no cap on the *rate*
         * (i.e. a fixed short period) would flood a bounded on-device store and evict the event trail the
         * dump is meant to be read alongside. Five minutes is ~12 lines an hour against the store's
         * observed ~670 records per session — legible, and nowhere near the eviction pressure.
         */
        internal val MAX_FORMATION_DUMP_INTERVAL: Duration = 5.minutes

        /**
         * How long a possibly-self endpoint whose TXT identity has NOT resolved is held back before it is
         * dialled on the [NwEndpoint.serviceName] fallback anyway (#1709).
         *
         * **Why bounded at all.** `RealNwApi.onBrowseResult` cannot distinguish "TXT has not arrived yet"
         * from "this advertiser publishes no TXT" — both surface as `readPeerIdFromTxt() == null`. A hard
         * gate would therefore never dial a peer on a pre-#1673 build, trading a self-dial storm for a
         * liveness cliff. After the grace the loom dials the fallback id and the post-connect `NwSeam`
         * self-connection guard (the greeting says who is at the far end) stays the
         * correctness backstop, exactly as it is today.
         *
         * **Why 750 ms.** Bonjour resolves a TXT record within tens of milliseconds on a warm mDNS cache
         * and a few hundred on a cold AWDL link, so 750 ms clears the observed resolution window with
         * room to spare while staying far below [DEFAULT_WEAVE_TIMEOUT] and below
         * [MAX_REDIAL_BACKOFF] (5 s) — a peer held back by the grace is delayed by less than one redial
         * backoff step, and a full mesh has that peer dialling US in the meantime regardless.
         *
         * **Residual, stated plainly.** The deferral is dropped early the moment this loom sees its OWN
         * advertisement resolve under the same serviceName, which is the common case and is what removes
         * the self-dial outright. When it is not dropped, the post-grace dial is a coin flip over the
         * endpoints collapsed onto that name and may still land on self — once, not repeatedly, since the
         * seam guard settles the endpoint and the redial loop parks.
         *
         * **What ADR-005 (#2416) changed.** That residual needed two peers to share one instance name.
         * Both rendezvous arms now advertise `selfId.value`, so no two peers collide on a name and the
         * unresolved backstop id is already this peer's own `PeerId` — the self-filter fires without TXT
         * and the coin flip has nothing to flip over. This grace therefore no longer guards the #1660
         * root-1 self-dial on either arm; what remains is the liveness bound above, plus an older JVM
         * bridge peer's id/serviceName divergence (see the class KDoc). Retiring it is its own change.
         */
        internal val IDENTITY_GRACE: Duration = 750.milliseconds

        /** First back-off after the inbound listener reports [NwListenerState.Failed], before re-listening (#2449). */
        internal val INITIAL_LISTEN_BACKOFF: Duration = 500.milliseconds

        /** Ceiling the listen back-off doubles up to (#2449) — a path that can never bind stops burning attempts here. */
        internal val MAX_LISTEN_BACKOFF: Duration = 8.seconds

        /**
         * How many CONSECUTIVE listener failures a campaign absorbs before it gives up and parks on a
         * device-path change (#2449). With no path signal to wait for, it slows down instead of giving up:
         * see [NO_PATH_SIGNAL_WAIT].
         *
         * The failure is **recoverable by re-creating the listener**, which is what makes retrying right at
         * all: Apple's own `com.apple.network:listener` log shows `Error advertising bonjour service: DNS
         * Error: DefunctConnection` (`dns(2)/-65569`) on app suspend, with the listener's TCP inboxes
         * starting fine across every interface (`en0`/`en1`/`awdl0`/`pdp_ip0`/`utun*`) milliseconds
         * earlier. A dead advertiser channel to mDNSResponder, not a bind conflict. The
         * 0.5 + 1 + 2 + 4 + 8 s ≈ 15.5 s of cover is sized for a resume settling its interface set.
         *
         * Bounded rather than unbounded because the same signal cannot distinguish a re-registration that
         * will succeed on the next attempt from one that will keep failing, and a peer must not spin on the
         * second forever. What makes the give-up safe is that it is not final: a [NwApi.pathState] change
         * re-arms a fresh campaign — and since suspend/resume churns the interface set, that is the signal
         * most likely to arrive precisely when a retry would now succeed.
         */
        internal const val MAX_LISTEN_ATTEMPTS: Int = 6

        /**
         * How long a campaign past [MAX_LISTEN_ATTEMPTS] waits between listens, on top of the back-off it had
         * reached, while [NwApi.pathState] is `null` (#4361). That is a binding with no path monitor, so no
         * path change will ever say that the network is back, and giving up would last as long as the seam.
         *
         * Long, because the next listen is no likelier to succeed than the last. Not longer, because it is
         * also how long a peer can stay impossible to find after its network has returned.
         */
        internal val NO_PATH_SIGNAL_WAIT: Duration = 30.seconds

        /**
         * How long the listen campaign will sit on a NON-VERDICT listener state before treating the stall as
         * a failure and re-creating (#2449).
         *
         * `nw_listener_state_t` has five values; only `ready` and `failed` are verdicts. A listener parked in
         * `waiting` ("waiting for a usable network before being able to receive connections") is the expected
         * state of a phone resuming from suspend, and it can stay there indefinitely — so an unbounded wait
         * for a verdict is a silent park, the same family of bug as a `startListening` that throws.
         *
         * Generous rather than tight: this is a backstop against a stall, not an assertion about how fast a
         * listener should come up. A healthy listener resolves in milliseconds and never reaches it, and a
         * `waiting` listener that recovers on its own is observed the instant it does. It deliberately does
         * NOT apply to [NwListenerState.Unknown] — see `awaitFailure`.
         */
        internal val LISTEN_VERDICT_TIMEOUT: Duration = 10.seconds
    }
}

/**
 * Keeps this peer LISTENING for as long as the seam is open (#2449) — the accept-side twin of
 * [RedialCoordinator], which does the same job for the dial side.
 *
 * ## The gap it fills
 * [NwApi.startListening] is `suspend fun … : Unit`. Network.framework decides whether the registration
 * succeeded *after* it returns, on a GCD callback, so the `runCatchingCancellable` in [NwLoom.weave] can
 * only catch a synchronous throw — and there is none. A listener refused at start, or torn down by the OS
 * while the app was suspended, produced no observable signal at all: **there was no retry because there
 * was no signal.** [NwApi.listenerState] is that signal; this watches it.
 *
 * ## What the retry must DO: re-create, never restart
 * The observed failure is `Error advertising bonjour service: DNS Error: DefunctConnection`
 * (`dns(2)/-65569`), triggered by **app suspend** — a screen-lock mid-game. What goes defunct is the
 * Bonjour **advertiser's** channel to mDNSResponder, not a TCP bind: the listener's inboxes were starting
 * fine on every interface milliseconds earlier. So re-arming the same `nw_listener_t` would re-arm the
 * very object whose advertiser channel is dead, and would not recover. Recovery requires a **fresh
 * listener and a fresh advertise descriptor**.
 *
 * This retries by calling [NwApi.startListening], which is exactly that: `RealNwApi` builds a new
 * `nw_listener_t` and a new `nw_advertise_descriptor_create_bonjour_service` on every call and cancels the
 * superseded handle. That is a load-bearing property of the binding, flagged as such at the swap site —
 * a "reuse the existing listener" optimisation there would silently turn this whole mechanism into a
 * retry that cannot work, which is worse than no retry because it looks like a fix.
 *
 * Bounded because a signal cannot tell a transient re-registration failure from one that will keep
 * failing: back off ([NwLoom.INITIAL_LISTEN_BACKOFF] → double → [NwLoom.MAX_LISTEN_BACKOFF]) for at most
 * [NwLoom.MAX_LISTEN_ATTEMPTS] CONSECUTIVE failures, then stop rather than advertise forever. (Without a
 * path signal it slows down instead of stopping, as below.)
 *
 * ## The path-change trigger
 * Stopping is not final: a [NwApi.pathState] change re-arms a fresh campaign, and also cuts a pending
 * back-off short. This is not a speculative extra — the interface churn IS the cause, so a path change is
 * the single event most likely to arrive exactly when a retry would now succeed. In the field capture
 * `pathState` fired dozens of times through the dead window, including a real cellular↔Wi-Fi flap 70 s
 * before the host's listener failed, and nothing was watching any of it.
 *
 * **On a binding that reports no path (`pathState` is `null`) nothing would ever wake a campaign that gave
 * up**, so there it goes on, one listen every [NwLoom.NO_PATH_SIGNAL_WAIT] plus the back-off (#4361).
 *
 * ## Scope and logging
 * Runs on the seam [scope], so [Seam.close] cancels it. It listens through [NwSeam.startRole], so that a listen
 * in progress then is over before the close stops the listener (#4374).
 *
 * Every attempt logs at `error` with `attempt=` and `retryIn=`, so a terminal give-up is distinguishable in a field capture from a first failure that
 * recovered — the distinction the original single unconditional line could not make.
 */
private class ListenSupervisor(
    private val api: NwApi,
    private val seam: NwSeam,
    private val scope: CoroutineScope,
    private val serviceName: String,
    private val serviceType: String,
    private val selfId: PeerId,
) {
    /**
     * Perform the FIRST listen inline on the caller's coroutine (preserving `weave`'s ordering), then launch
     * the campaign seeded with its outcome.
     *
     * The seeding is the point. When the initial listen was a separate call site that merely logged its own
     * throw, a synchronous failure there left the supervisor started but unaware: it parked awaiting a
     * verdict that would never come, and the peer stayed inbound-unreachable for the seam's life with no
     * error logged — exactly the pre-#2449 outcome the campaign exists to prevent. One failure policy, one
     * place.
     */
    suspend fun startSeededWithInitialListen() {
        val initialFailure = listenOnce(phase = "initial")
        scope.launch { supervise(initialFailure) }
    }

    private suspend fun supervise(initialFailure: NwListenerState.Failed?) {
        var consecutiveFailures = 0
        var backoff = NwLoom.INITIAL_LISTEN_BACKOFF
        // The failure this round is handling. Normally observed on [NwApi.listenerState], but a listen that
        // throws SYNCHRONOUSLY carries its own — including the very first one. Without that second source
        // the campaign wedges exactly where it must not: a throwing `startListening` publishes no verdict,
        // so awaiting one parks the supervisor forever and silently restores the pre-#2449 behaviour.
        var pendingFailure: NwListenerState.Failed? = initialFailure
        while (true) {
            val failure = pendingFailure ?: awaitFailure {
                consecutiveFailures = 0
                backoff = NwLoom.INITIAL_LISTEN_BACKOFF
            }
            pendingFailure = null
            consecutiveFailures += 1
            if (consecutiveFailures >= NwLoom.MAX_LISTEN_ATTEMPTS) {
                val hasPathSignal = api.pathState.value != null
                log.error {
                    "nw.listen.gave-up self=${selfId.value} serviceName=$serviceName " +
                        "attempt=$consecutiveFailures/${NwLoom.MAX_LISTEN_ATTEMPTS} " +
                        "nw_error domain=${nwErrorDomainName(failure.domain)}(${failure.domain}) code=${failure.code} " +
                        "— this peer is UNREACHABLE INBOUND (existing links keep working); " +
                        if (hasPathSignal) {
                            "no further listen until the device network path changes"
                        } else {
                            "no path signal to wait for, so listening again in ${NwLoom.NO_PATH_SIGNAL_WAIT + backoff}"
                        }
                }
                if (awaitPathChangeOrTimeToGoOn(hasPathSignal)) {
                    log.error {
                        "nw.listen.path-changed self=${selfId.value} serviceName=$serviceName " +
                            "path=${api.pathState.value} → re-arming the listen campaign that had given up"
                    }
                    // Reset the ATTEMPT count but deliberately NOT the back-off. A campaign that exhausted its
                    // attempts re-arms at whatever interval it had reached, so sustained path churn cannot use
                    // the give-up branch as a fast path back to a 0.5 s cadence.
                    consecutiveFailures = 0
                }
            } else {
                log.error {
                    "nw.listen.retry self=${selfId.value} serviceName=$serviceName " +
                        "attempt=$consecutiveFailures/${NwLoom.MAX_LISTEN_ATTEMPTS} " +
                        "nw_error domain=${nwErrorDomainName(failure.domain)}(${failure.domain}) code=${failure.code} " +
                        "retryIn=$backoff"
                }
            }
            waitBeforeRelisten(backoff)
            backoff = (backoff * 2).coerceAtMost(NwLoom.MAX_LISTEN_BACKOFF)
            pendingFailure = listenOnce(phase = "retry")
        }
    }

    /**
     * Wait [backoff] before the next re-listen, waking early on a device-path change — but never sooner than
     * a floor of [NwLoom.INITIAL_LISTEN_BACKOFF].
     *
     * The floor is the whole point, and it is not a nicety. Every re-listen is a fresh `nw_listener_create`
     * plus a fresh Bonjour registration plus a cancel of the superseded handle, aimed at mDNSResponder —
     * **whose unhealthy channel is the very thing being recovered from**. Letting a path change collapse the
     * wait to zero would make the effective retry rate the `pathState` update rate, and iOS emits those in
     * bursts during exactly the resume this targets: the attempt bound would buy nothing and the fix would
     * become a re-registration storm pointed at the sick component. So a path change may shorten the wait,
     * never remove it. This is the single place any re-listen waits, so the floor cannot be bypassed by
     * adding a branch above.
     */
    private suspend fun waitBeforeRelisten(backoff: Duration) {
        val floor = minOf(NwLoom.INITIAL_LISTEN_BACKOFF, backoff)
        delay(floor)
        withTimeoutOrNull(backoff - floor) { awaitPathChange() }
    }

    /**
     * Listen once, returning a synthesized [NwListenerState.Failed] when the call threw synchronously and
     * `null` when it handed off normally (the usual case — Network.framework reports asynchronously).
     *
     * The synthesized failure carries [NW_ERROR_DOMAIN_INVALID]/0 rather than an invented domain, matching
     * how `RealNwApi` reports a FAILED transition it could not decode.
     *
     * `try`/`catch` with an explicit [ensureActive], NOT `runCatchingCancellable`. [NwApi] is a public
     * interface, so `startListening` may be consumer-authored, and a `withTimeout` inside one mints a
     * `TimeoutCancellationException` **at its caller** without cancelling that caller.
     * `runCatchingCancellable` rethrows both cancellations alike, so that minted one would escape into
     * `scope.launch { supervise(…) }` under a `SupervisorJob` — where the child is **cancelled rather than
     * failed**: no handler runs, no stack trace is logged, and the entire campaign disappears silently. The
     * whole campaign is work that follows this call, which is CLAUDE.md's trigger for the explicit form;
     * none of its documented elisions cover `startListening`. [ensureActive] is what tells the two apart at
     * runtime — it throws only when THIS job is genuinely cancelled.
     */
    private suspend fun listenOnce(phase: String): NwListenerState.Failed? =
        try {
            seam.startRole { startListening(serviceName, serviceType) }
            null
        } catch (failure: Throwable) {
            currentCoroutineContext().ensureActive()
            log.error { "nw.listen.threw self=${selfId.value} serviceName=$serviceName phase=$phase: $failure" }
            NwListenerState.Failed(NW_ERROR_DOMAIN_INVALID, code = 0)
        }

    /**
     * Suspend until the listener reports [NwListenerState.Failed], calling [onReady] whenever it comes up
     * [NwListenerState.Ready] first — a listener that genuinely came up ends the *consecutive* failure run,
     * so a session that loses its listener once an hour never walks into the give-up.
     *
     * ## Why the verdict wait is BOUNDED
     * `nw_listener_state_t` has five values and only two of them are verdicts. A listener can sit in
     * `waiting` ("waiting for a usable network before being able to receive connections") indefinitely —
     * which is precisely where a phone resuming from suspend with a churning interface set is expected to
     * be. An unbounded `first { Ready || Failed }` would park the campaign there forever, emitting no
     * `attempt=` and no `gave-up`: invisible in a field capture, and the same silent-park family as a
     * throwing `startListening`. So a stall past [NwLoom.LISTEN_VERDICT_TIMEOUT] is converted into a failure
     * that advances the campaign, carrying the waiting state's own decoded reason when it has one. No
     * unmodelled state can park this loop.
     *
     * The ONE deliberate exception is [NwListenerState.Unknown]: that is the never-updating default of a
     * binding which wires no listener signal at all. It has no verdict to give and never will, so treating
     * its silence as a failure would turn an inert default into a perpetual re-listen loop on every such
     * binding. That case parks — permanently, and by design, since it is exactly the pre-#2449 behaviour.
     *
     * Reading [NwApi.listenerState] as a [kotlinx.coroutines.flow.StateFlow] means a [NwListenerState.Failed]
     * can never be missed, only observed late. It can be *conflated over*: a `Ready` immediately superseded
     * by a `Failed` may never be seen, which costs at most one un-reset counter — the conservative direction.
     */
    private suspend fun awaitFailure(onReady: () -> Unit): NwListenerState.Failed {
        while (true) {
            val settled = withTimeoutOrNull(NwLoom.LISTEN_VERDICT_TIMEOUT) {
                api.listenerState.first { it is NwListenerState.Ready || it is NwListenerState.Failed }
            }
            if (settled is NwListenerState.Failed) return settled
            if (settled is NwListenerState.Ready) {
                onReady()
                log.info { "nw.listen.ready self=${selfId.value} serviceName=$serviceName — listener up; back-off reset" }
                // Park until it leaves Ready, so the next failure is observed rather than spun on. Unbounded
                // deliberately: Ready is the healthy steady state, not a stall.
                api.listenerState.first { it !is NwListenerState.Ready }
                continue
            }
            when (val stalled = api.listenerState.value) {
                is NwListenerState.Unknown -> {
                    log.debug {
                        "nw.listen.no-signal self=${selfId.value} serviceName=$serviceName — this binding " +
                            "reports no listener state; parking (no signal, so nothing to retry on)"
                    }
                    api.listenerState.first { it !is NwListenerState.Unknown }
                }
                is NwListenerState.Waiting -> {
                    log.error {
                        "nw.listen.stalled self=${selfId.value} serviceName=$serviceName state=waiting " +
                            "nw_error domain=${nwErrorDomainName(stalled.domain)}(${stalled.domain}) code=${stalled.code} " +
                            "after=${NwLoom.LISTEN_VERDICT_TIMEOUT} → treating as a failure and re-creating the listener"
                    }
                    return NwListenerState.Failed(stalled.domain, stalled.code)
                }
                else -> {
                    log.error {
                        "nw.listen.stalled self=${selfId.value} serviceName=$serviceName state=$stalled " +
                            "after=${NwLoom.LISTEN_VERDICT_TIMEOUT} → no verdict; treating as a failure"
                    }
                    return NwListenerState.Failed(NW_ERROR_DOMAIN_INVALID, code = 0)
                }
            }
        }
    }

    /**
     * Suspend until the device's network path CHANGES from whatever it is right now. On a binding that reports no path
     * this parks forever, so a caller that must go on there has to bound it.
     */
    private suspend fun awaitPathChange() {
        val observedAt = api.pathState.value
        api.pathState.first { it != observedAt }
    }

    /**
     * Where a campaign past its bound waits. `true` once the path has changed. Without a path signal, `false`
     * after [NwLoom.NO_PATH_SIGNAL_WAIT], because no change may ever come.
     */
    private suspend fun awaitPathChangeOrTimeToGoOn(hasPathSignal: Boolean): Boolean {
        if (!hasPathSignal) return withTimeoutOrNull(NwLoom.NO_PATH_SIGNAL_WAIT) { awaitPathChange(); true } ?: false
        awaitPathChange()
        return true
    }
}

/**
 * Keeps an outstanding dial for every discovered-but-not-currently-connected endpoint, with unbounded
 * exponential backoff, for as long as the seam is open (#1513). One redial coroutine per endpoint loops:
 * while the endpoint is NOT in [NwSeam.settledEndpoints] it dials and backs off (doubling up to
 * [NwLoom.MAX_REDIAL_BACKOFF], with jitter from [jitterRandom]); once it settles the loop parks on the
 * flow and wakes only when the endpoint's peer drops (the seam re-forms to Weaving). A genuinely-new
 * `endpointFound` sighting starts a redialer at the initial backoff; a re-emit for an already-tracked
 * endpoint does NOT reset it. Every coroutine runs on the seam [scope], so [Seam.close] cancels them all.
 *
 * **One dial for each endpoint at a time.** [NwApi.connect] returns once the dial has opened or failed, and one that does neither is
 * given up after [NwLoom.DIAL_BOUND].
 *
 * **A path that comes back ends the backoff.** So does one that gains an interface, since a phone with a mobile network always has a path.
 * What was tried before says nothing about the new path.
 *
 * ## Why key on [NwSeam.settledEndpoints], not on this loom's own connections
 * The full-mesh double-dial means the dedup loser's `connectionClosed` fires for an endpoint whose peer is
 * still reached via the *surviving* (inbound) link. Keyed on our own outbound connection liveness, that
 * close would provoke an endless redial→dedup→close storm. The seam resolves each endpoint to a stable
 * [PeerId] and reports an endpoint as settled while its peer is connected (learned from whichever link
 * carried the endpoint), so the coordinator dials only genuinely-unreached endpoints — no storm.
 *
 * ## Identity deferral (#1709)
 * A sighting whose identity has not resolved ([NwEndpoint.identityResolved] `false`) and whose
 * [NwEndpoint.serviceName] is the name THIS loom advertises ([advertisedServiceName]) *could be this
 * loom's own endpoint*, since the fallback id is then the same string for self and the sighting. Such a
 * sighting arms no redialer and is not rostered; instead a [deferrals] entry holds it for
 * [NwLoom.IDENTITY_GRACE]. Two things end the wait:
 *  - **our own advertisement resolves under that name** — a resolved self sighting proves this loom
 *    occupies the name, so the pending fallback dial is dropped (it would be a coin flip that may hit
 *    self, which is the whole bug). A later unresolved sighting under the name re-arms a fresh
 *    deferral, so a TXT-less peer arriving afterwards is still reached;
 *  - **the grace expires** — the endpoint is armed on its fallback id, deliberately (see
 *    [NwLoom.IDENTITY_GRACE]: an advertiser that publishes no TXT is indistinguishable from one whose
 *    TXT is merely late, and must not be starved).
 *
 * ## Thread-safety
 * The [redialers] and [deferrals] maps and each entry's mutable `backoffMs`/`job` are read-modify-written
 * only under [lock] (atomicfu). No suspend call ([NwApi.connect], [delay], flow collection) runs under the lock:
 * each iteration snapshots what it needs under the lock and acts outside it. The backoff jitter draws
 * from [jitterRandom] — a DEDICATED [Random] seeded once at construction from the injected `random` —
 * NOT the seam's shared `random`: the seam uses its `random` for nonce generation on its own coroutines,
 * and Kotlin's `XorWowRandom` is not thread-safe, so sharing it across the seam's loops and every redial
 * coroutine would be a data race under a multi-threaded dispatcher. [jitterRandom] is touched only under
 * [lock], so the redial coroutines don't race each other on it either. Correct under a multi-threaded
 * dispatcher; no single-thread-confinement crutch.
 */
private class RedialCoordinator(
    private val api: NwApi,
    private val seam: NwSeam,
    private val scope: CoroutineScope,
    private val selfId: PeerId,
    private val advertisedServiceName: String,
    random: Random,
    private val onDiscovered: (NwEndpoint) -> Unit,
    private val onLost: (NwEndpoint) -> Unit,
) {
    private val lock = reentrantLock()

    // Seeded once from the injected `random` (a single call at construction, before the seam's loops
    // begin consuming `random`, so no race here), then used only for redial jitter under [lock] — never
    // shared with the seam's nonce RNG. Deterministic under a seeded test `random`.
    private val jitterRandom: Random = Random(random.nextLong())

    private class Redialer(val endpoint: NwEndpoint) {
        var backoffMs: Long = NwLoom.INITIAL_REDIAL_BACKOFF.inWholeMilliseconds
        var job: Job? = null

        /**
         * Dials issued since this campaign last started — reset when the endpoint un-settles and the loop
         * begins a fresh campaign, so the number always means "attempts in the CURRENT run of failures"
         * rather than a lifetime total that a reconnect would make meaningless (#2420).
         */
        var attempts: Long = 0

        /**
         * Whether [redialLoop] is parked on [NwSeam.settledEndpoints]. Held explicitly rather than derived
         * from the settled set, because the loop's own belief is what stops the dials — and a disagreement
         * between the two is a finding, not something a dump should smooth over.
         */
        var parked: Boolean = false

        /** Whether this campaign already reported reaching the ceiling — one WARN per campaign, not per dial. */
        var ceilingReported: Boolean = false
    }

    /** What one [redialLoop] iteration decided under [lock], acted on (and logged) outside it. */
    private class RedialStep(val delayMs: Long, val attempts: Long, val reachedCeiling: Boolean, val pathReturns: Int)

    /** endpoint id → its redial state. Guarded by [lock]. Append-only: an entry is never removed. */
    private val redialers = mutableMapOf<String, Redialer>()

    /** How often the path has come back, or gained an interface. */
    private val pathReturns = MutableStateFlow(0)

    private val _armedEndpoints = MutableStateFlow(0)

    /**
     * How many distinct endpoints this coordinator has armed a redialer for (#2420) — the wake signal
     * `NwLoom`'s formation-stuck loop parks on before it will arm any timer at all.
     *
     * **Monotone, and that is the whole point.** [redialers] is append-only, so this only ever grows, and a
     * waiter on `first { it > 0 }` therefore cannot be conflated past the transition it is waiting for.
     * Parking on [NwLoom.visiblePeers] instead would be subtly wrong: that roster is pruned on a Bonjour
     * removal, so an add-then-remove inside one `StateFlow` conflation window would leave the waiter parked
     * forever with a redialer hammering away and nothing reporting it — the exact silence #2420 removes.
     */
    val armedEndpoints: StateFlow<Int> = _armedEndpoints.asStateFlow()

    /**
     * Bonjour serviceName → the pending grace timer for a possibly-self endpoint under that name whose
     * identity has not resolved (#1709). Guarded by [lock]. Keyed on the serviceName rather than the id
     * because that is the *collision set* the ambiguity lives in: an unresolved endpoint's id IS its
     * serviceName (the `readPeerIdFromTxt() ?: name` fallback), so every unresolved sighting under one
     * name shares a single entry, and the resolved self sighting that drops it is matched by name too.
     *
     * Since ADR-005 (#2416) an unresolved sighting under [advertisedServiceName] carries `id ==
     * selfId.value` and is caught by the self-filter first, so this map is normally empty; it still
     * holds the case where a sighting's id and serviceName diverge (an older JVM bridge peer).
     */
    private val deferrals = mutableMapOf<String, Job>()

    /**
     * Bonjour serviceName → the FIRST resolved peer id seen advertising under it, for
     * [observeNameOwner]. Seeded with this loom's own advertisement, so a peer colliding with *our*
     * name is caught as readily as two remote peers colliding with each other. Guarded by [lock];
     * bounded by the number of distinct names seen, the same bound [deferrals] already carries.
     *
     * The incumbent is never overwritten: a second owner must keep comparing against the *same*
     * reference for [reportedNameCollisions] to dedup it.
     */
    private val nameOwners = mutableMapOf(advertisedServiceName to selfId.value)

    /**
     * Collisions already reported, keyed by name plus the id pair in a canonical order, so the warning
     * fires **once per colliding pair** rather than on every browse re-emit. Guarded by [lock].
     */
    private val reportedNameCollisions = mutableSetOf<String>()

    /**
     * This coordinator's contribution to [NwLoom.dumpFormationState] (#2420) — read-only, under [lock].
     *
     * The three maps together answer the question a stuck formation turns on: *what is this device still
     * trying, what has it given up on, and does anybody else hold a name it is dialling*. None of it is
     * recoverable from the event trail once the deciding lines have scrolled out of a bounded on-device
     * store, which is why it is snapshot rather than merely logged at the moment it changes.
     */
    fun snapshot(): NwRedialSnapshot = lock.withLock {
        NwRedialSnapshot(
            redialers = redialers.values.sortedBy { it.endpoint.id }.map {
                NwRedialerState(
                    endpointId = it.endpoint.id,
                    serviceName = it.endpoint.serviceName,
                    backoffMs = it.backoffMs,
                    attempts = it.attempts,
                    parked = it.parked,
                )
            },
            deferrals = deferrals.keys.sorted(),
            nameOwners = nameOwners.toMap(),
        )
    }

    /** Subscribe to discovery UNDISPATCHED (before advertise/browse) so no sighting is missed. */
    fun start() {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            api.endpointFound.collect { onEndpointFound(it) }
        }
        // Prune the discovery roster when the browser reports an endpoint gone (#1447 item 2). This ONLY
        // touches the [onLost]-fed visiblePeers roster — it deliberately does NOT stop that endpoint's
        // redial loop: a real Bonjour removal is often transient interface churn (AWDL↔WiFi swaps), and
        // #1513's unbounded redial (keyed on [NwSeam.settledEndpoints], not on discovery) is what recovers
        // a flapping peer. Tearing the redialer on a removal would defeat that reconnection.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            api.endpointLost.collect { onEndpointLost(it) }
        }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            var before = api.pathState.value
            api.pathState.collect { path ->
                if (path.leadsFurtherThan(before)) onPathReturned()
                before = path
            }
        }
    }

    private fun onPathReturned() {
        lock.withLock { redialers.values.forEach { it.backoffMs = NwLoom.INITIAL_REDIAL_BACKOFF.inWholeMilliseconds } }
        pathReturns.update { it + 1 }
    }

    private fun onEndpointFound(endpoint: NwEndpoint) {
        // BEFORE any filtering: a sighting we are about to drop as self is still evidence about who holds
        // which name, and under a shared name the colliding peer is exactly the one the self-filter drops.
        observeNameOwner(endpoint)
        seam.sighted(endpoint)
        // Drop this loom's OWN endpoint. A device that advertises AND browses the same type is delivered
        // its own advertisement by real Bonjour/mDNS (and by FakeNwRadio, #1485). The self-filter keys on
        // the STABLE [NwEndpoint.id] — the peer's PeerId, published per-peer in the Bonjour TXT record
        // (Option A, #1502) — rather than on the serviceName alone. That was load-bearing when
        // Rendezvous.New made EVERY peer advertise one shared session name: a serviceName-keyed filter
        // could never recognise self there, so the loom dialled its own endpoint dozens of times per
        // session (caught only post-connect by the NwSeam guard) — the AWDL-only symptom of #1502.
        //
        // Since ADR-005 (#2416) BOTH rendezvous arms advertise selfId.value, so the two clauses now agree
        // on the P2P path and the pre-TXT window stops being dangerous: when a browsed endpoint carries no
        // TXT PeerId, RealNwApi falls back to id = serviceName — which is that peer's own PeerId — so this
        // filter fires on an unresolved SELF sighting too, with no TXT record and no identity grace. The
        // NwSeam self-connection guard (#1466) remains the post-connect backstop.
        //
        // The filter stays an OR of id AND serviceName against selfId, because the two can still DIVERGE
        // when the advertiser and the loom don't share one selfId. Until #3954 the JVM↔native bridge was
        // that case: the loom defaulted its selfId while the dylib's RealNwApi published its OWN (a distinct
        // UUID) in the TXT record, so self's own advertisement arrived as (id = dylib-selfId,
        // serviceName = loom-selfId). RealNwApi now publishes the name it advertises, so a current build
        // agrees on both; an older bridge build still diverges. An id-only filter would miss it and reintroduce
        // the #1502 self-dial — on BOTH arms now, since New advertises serviceName = loom-selfId too, which
        // is precisely why ADR-005 also closes the bridge's New-path self-dial. The serviceName clause is a
        // safe backstop: a real peer never advertises OUR selfId as its serviceName.
        if (endpoint.id == selfId.value || endpoint.serviceName == selfId.value) {
            // A RESOLVED self sighting proves our OWN advertisement occupies this serviceName. Any dial
            // still pending on that name's fallback id is therefore a coin flip that may land on self —
            // the #1709 bug itself — so drop it. Non-sticky on purpose: a later unresolved sighting under
            // the name re-arms a fresh deferral, so a genuinely TXT-less peer is not starved.
            if (endpoint.identityResolved) dropDeferralFor(endpoint.serviceName)
            log.info { "nw.loom.self-skip endpoint=${endpoint.id} serviceName=${endpoint.serviceName} self=${selfId.value}" }
            return
        }
        // #1709: identity has not resolved AND the endpoint is advertised under the name THIS loom
        // advertises, so this could be our own endpoint with its TXT record still in flight. Dialling now
        // is what reintroduced the #1660 root-1 self-dial for as long as TXT took to resolve. Hold it,
        // bounded, instead. Since ADR-005 (#2416) `advertisedServiceName` is selfId.value on BOTH arms, so
        // this cannot fire for a REMOTE peer on either — a match means the self-filter above already
        // returned — and it is reached only where id and serviceName diverge (an older JVM bridge peer).
        if (!endpoint.identityResolved && endpoint.serviceName == advertisedServiceName) {
            deferUntilIdentityResolves(endpoint)
            return
        }
        arm(endpoint)
    }

    /**
     * Warn when **two advertisers hold one Bonjour instance name** — the root condition of #2416, named
     * at the moment it becomes observable and BEFORE any dial to the contested name.
     *
     * A name is the *dial target*, and mDNS re-resolves it at connect time; an id is the *identity*, read
     * per-peer from the TXT record. When one name has two owners those two facts come apart, and a dial
     * armed FOR one peer can land on another — including the local device. Everything downstream (the
     * pre-dial self-filter, the #1709 deferral, `NwSeam`'s settle guard and #2417's settle rule) is
     * recovery from this condition; nothing *stated* it, which is why the 2026-08-15 hardware diagnosis
     * had to infer it from a `… (2)` rename that landed 6 s after the fatal dial.
     *
     * ## Why this is general, and not "is someone using MY name"
     * The narrow form — compare against [advertisedServiceName] — is **dead code** now that ADR-005 has
     * landed: both rendezvous arms advertise `selfId.value`, so a match on our own name always returns at
     * the self-filter first. It would also miss the mixed-version fleet that is what actually remains,
     * where two peers on an older build collide with each other on a shared session name while this peer,
     * already per-peer named, is not party to it. Tracking one owner per name catches every pair, whether
     * or not we are in it — [nameOwners] is seeded with our own advertisement precisely so that a peer
     * colliding with *us* is one more case of the same rule rather than a special one.
     *
     * ## Only resolved sightings claim a name
     * An unresolved sighting's id IS its serviceName (the `readPeerIdFromTxt() ?: name` fallback), so
     * recording it would compare a name against itself and manufacture a collision on the pre-TXT window
     * #1709 already handles. Ownership is claimed only by a real per-peer id.
     *
     * ## The one suppression, and why it is sound rather than a heuristic
     * A sighting whose serviceName is literally `selfId.value` is skipped. That is not a guess: it is the
     * premise the production self-filter above already rests on — *"a real peer never advertises OUR
     * selfId as its serviceName"* — and the only thing that produced that shape was the JVM bridge before
     * #3954, where loom and dylib each defaulted an independent UUID so our own advertisement returned as
     * `(id = dylib-selfId, serviceName = loom-selfId)` and would report itself as a rival owner. A current
     * `RealNwApi` publishes the name it advertises, so only an older bridge build still produces it.
     * It costs nothing this line exists for: the #2416 collision that remains is two older-build peers on
     * a *shared session name*, which is not `selfId.value`, so it still fires; and a collision between two
     * remote peers never matches.
     *
     * Diagnostic only — it changes no decision and the endpoint is filtered/deferred/armed exactly as
     * before. WARN, once per (name, id-pair) via [reportedNameCollisions]: `RealNwApi` re-emits
     * `endpointFound` on every browse results-changed callback, so an unguarded line would flood.
     */
    private fun observeNameOwner(endpoint: NwEndpoint) {
        if (!endpoint.identityResolved || endpoint.serviceName == selfId.value) return
        val incumbent = lock.withLock {
            val held = nameOwners.getOrPut(endpoint.serviceName) { endpoint.id }
            // Same owner re-sighted, or the pair is already reported → nothing to say.
            if (held == endpoint.id) return
            val pair = listOf(held, endpoint.id).sorted()
            if (!reportedNameCollisions.add("${endpoint.serviceName}|${pair[0]}|${pair[1]}")) return
            held
        }
        log.warn {
            "nw.loom.name-collision serviceName=${endpoint.serviceName} self=${selfId.value} " +
                "owners=[$incumbent, ${endpoint.id}]${if (incumbent == selfId.value) " (one of them is US)" else ""} " +
                "— two advertisers hold one Bonjour name, so a dial to it may resolve to EITHER device " +
                "(#2416); ADR-005 removes the collision for this peer's own advertisement"
        }
    }

    /** Roster the endpoint and start (or leave running) its redial campaign. */
    private fun arm(endpoint: NwEndpoint) {
        onDiscovered(endpoint)
        val armed = lock.withLock {
            val existing = redialers[endpoint.id]
            // Reset backoff ONLY on a genuinely-NEW endpoint (a new [Redialer] starts at the initial
            // backoff by construction). A re-emit for an already-tracked endpoint must NOT reset it:
            // RealNwApi re-emits `endpointFound` on every `nw_browser` results-changed callback (AWDL↔WiFi
            // interface swaps, TXT-record churn, unrelated roster changes) — exactly during the flaky
            // periods a redial targets — so resetting on a re-emit would peg a present-but-unreachable
            // flapping peer at ~250ms forever instead of backing off to the ceiling. A reconnect (the peer
            // was connected then dropped) resets the backoff in [redialLoop] on the settled→un-settled edge.
            val r = existing ?: Redialer(endpoint).also {
                redialers[endpoint.id] = it
                _armedEndpoints.value = redialers.size // monotone; see [armedEndpoints]
            }
            if (r.job?.isActive == true) {
                false // already redialing this endpoint
            } else {
                // Eager launch: the body is dispatched (never runs inline under this lock — no suspend under
                // the lock), and `isActive` is true the instant we assign it, so a concurrent sighting in the
                // launch→assign window can't spawn a duplicate loop.
                r.job = scope.launch { redialLoop(endpoint.id) }
                true
            }
        }
        // INFO: the complement of nw.loom.self-skip — together they say, per sighting, whether the
        // pre-dial self-filter fired and on what operands. Only INFO+ reaches the on-device store.
        log.info {
            "nw.loom.discovered endpoint=${endpoint.id} serviceName=${endpoint.serviceName} " +
                "self=${selfId.value}${if (armed) " → redial armed" else " (already redialing)"}"
        }
    }

    /**
     * Hold a possibly-self, identity-unresolved [endpoint] for [NwLoom.IDENTITY_GRACE], then [arm] it on
     * its fallback id anyway (#1709). One timer per serviceName; a re-emit while one is pending, or while
     * that name's fallback id is already being redialled, is a no-op.
     *
     * The timer runs on the seam [scope], so it is driven by the caller's dispatcher (virtual time under
     * `runTest`) and is cancelled with the seam. `delay` is the first statement, so the body never touches
     * [lock] inline from under the `launch` site's own lock acquisition.
     */
    private fun deferUntilIdentityResolves(endpoint: NwEndpoint) {
        val deferred = lock.withLock {
            if (deferrals[endpoint.serviceName]?.isActive == true) return@withLock false
            if (redialers[endpoint.id]?.job?.isActive == true) return@withLock false
            deferrals[endpoint.serviceName] = scope.launch {
                delay(NwLoom.IDENTITY_GRACE)
                lock.withLock { deferrals.remove(endpoint.serviceName) }
                log.info {
                    "nw.loom.identity-grace-expired endpoint=${endpoint.id} serviceName=${endpoint.serviceName} " +
                        "self=${selfId.value} → dialling on the unresolved fallback id (advertiser may publish no TXT)"
                }
                arm(endpoint)
            }
            true
        }
        // INFO like its self-skip/discovered siblings: on-device telemetry keeps INFO+, and this is the
        // third possible verdict per sighting — deferred, alongside filtered and armed.
        if (deferred) {
            log.info {
                "nw.loom.identity-deferred endpoint=${endpoint.id} serviceName=${endpoint.serviceName} " +
                    "self=${selfId.value} — TXT unresolved under our own advertised name, could be self"
            }
        }
    }

    /** Drop a pending identity deferral for [serviceName] — its fallback dial is no longer safe to make. */
    private fun dropDeferralFor(serviceName: String) {
        val pending = lock.withLock { deferrals.remove(serviceName) } ?: return
        pending.cancel()
        log.info {
            "nw.loom.identity-deferral-dropped serviceName=$serviceName self=${selfId.value} — " +
                "our own advertisement resolved under this name, so its fallback id may be us"
        }
    }

    private fun onEndpointLost(endpoint: NwEndpoint) {
        // Symmetric with the self-skip in [onEndpointFound] (id OR serviceName == selfId, #1502/#1539):
        // this loom's own endpoint was never added to the roster, so there is nothing to prune (and pruning
        // a set that never held it is a harmless no-op).
        if (endpoint.id == selfId.value || endpoint.serviceName == selfId.value) return
        onLost(endpoint)
        log.debug { "nw.loom.lost endpoint=${endpoint.id} self=${selfId.value} → pruned from visiblePeers" }
    }

    private suspend fun redialLoop(endpointId: String) {
        while (true) {
            val endpoint = lock.withLock { redialers[endpointId]?.endpoint } ?: return
            // Already settled (its peer is connected, or it resolved to self) → park until it un-settles,
            // then start a fresh campaign at the initial backoff.
            //
            // Both edges are logged at INFO because parking is TERMINAL-LOOKING and otherwise SILENT: a
            // redialer that parks on a wrongly-settled endpoint (#2416/#2417) never dials again for the
            // seam's lifetime and emits nothing at all, so a wedged device is indistinguishable from an
            // idle one in a hardware capture. `nw.seam.link` before it says who answered at which connection, and
            // the formation-stuck dump says why each endpoint is settled.
            if (endpointId in seam.settledEndpoints.value) {
                lock.withLock { redialers[endpointId]?.parked = true }
                log.info {
                    "nw.loom.redial-parked endpoint=$endpointId self=${selfId.value} " +
                        "settled=${seam.settledEndpoints.value} — no further dial until it un-settles"
                }
                seam.settledEndpoints.first { endpointId !in it }
                log.info { "nw.loom.redial-resumed endpoint=$endpointId self=${selfId.value} → un-settled, redialing from the initial backoff" }
                // A fresh campaign in every respect: the attempt count and the ceiling report are per-campaign
                // (see [Redialer.attempts]), so a peer that reconnects and later wedges again reports its
                // SECOND campaign's ceiling rather than staying quiet because the first one already fired.
                lock.withLock {
                    redialers[endpointId]?.let {
                        it.backoffMs = NwLoom.INITIAL_REDIAL_BACKOFF.inWholeMilliseconds
                        it.parked = false
                        it.attempts = 0
                        it.ceilingReported = false
                    }
                }
                continue
            }
            if (endpointId in seam.dials.value.opening) {
                // A dial that has connected and has still to open. Another one now would only make a second link. The mesh ends the
                // greeting within its own limit, so this does not wait for ever.
                seam.dials.first { endpointId !in it.opening }
                continue
            }
            seam.dialling(endpointId)
            val attempt = lock.withLock { redialers[endpointId]?.let { it.attempts += 1; it.attempts } } ?: return
            try {
                // One dial at a time: the next one waits until this has opened, failed, or been given up.
                withTimeoutOrNull(NwLoom.DIAL_BOUND) { api.connect(endpoint) } ?: log.debug {
                    "nw.loom.redial-given-up endpoint=$endpointId self=${selfId.value} attempt=$attempt after=${NwLoom.DIAL_BOUND}"
                }
            } catch (failure: Throwable) {
                // Not `runCatchingCancellable`: a binding that times out its own dial throws a cancellation
                // here without cancelling this loop, and rethrown it would end the campaign silently.
                currentCoroutineContext().ensureActive()
                log.debug {
                    "nw.loom.redial-failed endpoint=$endpointId self=${selfId.value} attempt=$attempt: ${failure.message}"
                }
            }
            // Snapshot the backoff, advance it (doubling to the ceiling), and draw the jitter — all under
            // the lock so [jitterRandom] is never touched concurrently by another redial coroutine.
            val step = lock.withLock {
                val r = redialers[endpointId] ?: return
                val w = r.backoffMs
                r.backoffMs = (r.backoffMs * 2).coerceAtMost(NwLoom.MAX_REDIAL_BACKOFF.inWholeMilliseconds)
                val reachedCeiling =
                    r.backoffMs >= NwLoom.MAX_REDIAL_BACKOFF.inWholeMilliseconds && !r.ceilingReported
                if (reachedCeiling) r.ceilingReported = true
                RedialStep(
                    delayMs = w + jitterRandom.nextLong(0, (w / 4).coerceAtLeast(1)),
                    attempts = r.attempts,
                    reachedCeiling = reachedCeiling,
                    // With the backoff, so that a path that comes back from here on ends the wait below.
                    pathReturns = pathReturns.value,
                )
            }
            // The campaign's ONE health line (#2420). Until now a peer dialled forever at the ceiling was
            // reported only by `nw.loom.redial-failed` — at DEBUG, which a release device's store does not
            // retain at all, and with no attempt count, so a capture could not distinguish "dialling hard"
            // from "not dialling". WARN because it is a CONDITION rather than a contract violation: the
            // endpoint may still come back. Edge-triggered on the FIRST arrival at the ceiling, so it is one
            // line per campaign — a dial every 5 s for an hour still writes exactly this one.
            if (step.reachedCeiling) {
                log.warn {
                    "nw.loom.redial-ceiling endpoint=$endpointId serviceName=${endpoint.serviceName} " +
                        "self=${selfId.value} attempts=${step.attempts} backoff=${NwLoom.MAX_REDIAL_BACKOFF} " +
                        "settled=${seam.settledEndpoints.value} state=${seam.state.value} — every dial to " +
                        "this endpoint has failed to connect; dialling continues at the ceiling and this " +
                        "line will not repeat until the endpoint settles and un-settles"
                }
            }
            // Wait the backoff, but wake the instant the endpoint settles so we stop dialing promptly, and the instant the
            // mesh asks for another dial at once ([AddedLink.Stale]), or the path comes back.
            withTimeoutOrNull(step.delayMs.milliseconds) {
                combine(seam.dials, pathReturns) { dials, returns ->
                    endpointId in dials.settled || endpointId in dials.stale || returns != step.pathReturns
                }.first { it }
            }
        }
    }
}

/** Whether a peer that could not be reached over [before] may be in reach now. */
private fun NwPathState?.leadsFurtherThan(before: NwPathState?): Boolean =
    this?.status == NwPathStatus.Satisfied &&
        (before?.status != NwPathStatus.Satisfied || !before.interfaces.containsAll(interfaces))

/** What every seam and loom of this fabric says, whatever its binding. */
internal fun nwCapability(
    roles: Set<TransportRole>,
    availability: FabricAvailability,
    watchesPath: Claim,
): TransportCapability = TransportCapability(
    roles = roles,
    availability = availability,
    // Every binding opens its connections under TLS, with a key made from the room's secret ([NwPsk]).
    encrypted = Claim.Yes,
    confirmsFlush = Claim.Yes,
    watchesPath = watchesPath,
    reach = Reach.DIRECT,
    features = LinkFeatures.of { FeatureSupport.Shared },
)
