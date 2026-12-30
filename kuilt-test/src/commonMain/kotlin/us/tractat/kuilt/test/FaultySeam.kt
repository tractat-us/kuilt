package us.tractat.kuilt.test

import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import us.tractat.kuilt.core.CloseReason
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.FlushOutcome
import us.tractat.kuilt.core.InMemoryLoom
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PayloadTooLarge
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.PeerNotConnected
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Roster
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.Spool
import us.tractat.kuilt.core.Swatch
import us.tractat.kuilt.core.Tag
import us.tractat.kuilt.core.TransportCapability
import kotlin.time.Duration
import us.tractat.kuilt.core.SeamTorn
import us.tractat.kuilt.core.fabric.Claim
import us.tractat.kuilt.core.mapCapability

/**
 * A [Seam] wrapper that injects configurable faults for use in tests.
 *
 * Faults are driven by a [FaultProfile] which can be swapped atomically at
 * any point during a test via [setFaultProfile]. The profile change takes
 * effect on the next frame — frames already in-flight at the moment of the
 * switch complete under the old profile.
 *
 * **Determinism guarantee:** every probabilistic and randomised fault takes
 * an explicit seed. No wall-clock time is consumed — delays go through
 * [kotlinx.coroutines.delay] so [kotlinx.coroutines.test.runTest] controls
 * virtual time.
 *
 * **Teardown is a second, orthogonal axis** — [TeardownFault], swappable via [setTeardownFault] and
 * defaulting to [TeardownFault.None]. A [FaultProfile] describes what happens to *frames* and is
 * never consulted by [close]; see [TeardownFault]'s KDoc for why the two are not one hierarchy.
 *
 * **Inspection hooks:** [framesDropped], [framesDelayed], [framesDelivered] and
 * [teardownFaultsFired] counters are updated atomically so tests can assert on
 * fault behaviour without inspecting internal channels.
 *
 * Consumed by partition / reconnect test suites. Exposes the same
 * [Seam] contract as [InMemoryLoom]-produced links.
 */
public class FaultySeam(
    private val delegate: Seam,
    private val scope: CoroutineScope,
    initialProfile: FaultProfile = FaultProfile.Healthy,
    policy: DeliveryPolicy = DeliveryPolicy.Reliable,
    initialTeardownFault: TeardownFault = TeardownFault.None,
) : Seam {
    private val faultState = FaultState(initialProfile)

    // A lock, not a coroutine Mutex: evaluating a profile never suspends, and [setFaultProfile] —
    // which cannot suspend — has to swap the profile and empty the reorder windows as one step, or
    // a frame evaluated between the two would land in a window nobody will ever drain (#2882).
    private val lock = reentrantLock()

    // An AtomicRef rather than a plain `var`: [close] is reachable from any thread (a teardown path,
    // a best-effort cleanup loop, a test's own scope) while a test swaps the arm from another, and
    // this type must be correct under a multi-threaded dispatcher. `FaultState.profile` is a plain
    // `var` guarded by [lock] on every read; a teardown has no such critical section to join, so it
    // gets its own primitive rather than inheriting a lock it does not need.
    private val _teardownFault = atomic<TeardownFault>(initialTeardownFault)

    // Incoming — bounded per the injected DeliveryPolicy (the Spool invariant, #701).
    private val spool = Spool<Swatch>(policy)

    // Counters — atomic so concurrent sender coroutines and the inbound pump race-free.
    private val _framesDropped = atomic(0L)
    private val _framesDelayed = atomic(0L)
    private val _framesDelivered = atomic(0L)
    private val _teardownFaultsFired = atomic(0L)

    public val framesDropped: Long get() = _framesDropped.value
    public val framesDelayed: Long get() = _framesDelayed.value
    public val framesDelivered: Long get() = _framesDelivered.value

    /**
     * How many times [close] has **selected** a non-[TeardownFault.None] arm — counted at selection,
     * before the arm runs.
     *
     * At selection, not at completion, so a caller that bounds [close] in a `withTimeout` and never
     * lets [TeardownFault.Slow] finish still leaves evidence the rig fired. A test asserting on
     * teardown behaviour reads this as its **precondition**: a suite whose fault never reached the
     * seam under test would otherwise pass by absence, which is the vacuity this knob exists to
     * remove rather than relocate.
     */
    public val teardownFaultsFired: Long get() = _teardownFaultsFired.value

    init {
        // Pipe from the delegate's incoming flow through fault injection.
        scope.launch {
            delegate.incoming.collect { frame -> injectInbound(frame) }
            // The link has ended: anything still in a reorder window can never be delivered.
            discardHeld()
            spool.close()
        }
    }

    /**
     * Replace the active [FaultProfile] atomically.
     *
     * Frames held in a [FaultProfile.ReorderWindow] are released by the swap rather than stranded in
     * a window the new profile will never fill (#2882): each outbound frame goes to its own route,
     * each inbound frame to [incoming], in the order they arrived. This function cannot suspend, so
     * the release runs in the seam's scope — a frame sent straight after the swap can overtake it.
     * An outbound [SeamTorn] counts in [framesDropped]. A plain [IllegalStateException] does only if the
     * delegate is [SeamState.Torn] when the failure is handled; otherwise it is rethrown in the seam's scope.
     * Cancellation of the release coroutine is checked first and still propagates.
     */
    public fun setFaultProfile(profile: FaultProfile) {
        val held =
            lock.withLock {
                faultState.profile = profile
                faultState.drainHeld()
            }
        if (held.size > 0) scope.launch { release(held) }
    }

    /** Shorthand for [setFaultProfile] with [FaultProfile.Healthy]. */
    public fun heal(): Unit = setFaultProfile(FaultProfile.Healthy)

    /** Shorthand for [setFaultProfile] with [FaultProfile.DropAll]. */
    public fun partition(direction: Direction = Direction.Both): Unit = setFaultProfile(FaultProfile.DropAll(direction))

    /**
     * Replace the active [TeardownFault] atomically.
     *
     * Independent of [setFaultProfile]: a link can be partitioned and have a failing teardown at the
     * same time, and healing one leaves the other alone.
     */
    public fun setTeardownFault(fault: TeardownFault) {
        _teardownFault.value = fault
    }

    // ── Seam ─────────────────────────────────────────────────────────────────

    override val selfId: PeerId get() = delegate.selfId

    override val peers: StateFlow<Roster> get() = delegate.peers

    override val state: StateFlow<SeamState> get() = delegate.state

    override val incoming: Flow<Swatch> = spool.incoming

    override suspend fun broadcast(payload: ByteArray) {
        dispatchOutbound(OutboundFrame(payload, Route.Broadcast))
    }

    override suspend fun sendTo(
        peer: PeerId,
        payload: ByteArray,
    ) {
        // BEFORE the fault evaluation, not after. A `Drop`/`Buffer` decision never calls the
        // delegate at all, so leaving this to the wrapped seam would make the refusal a coin flip on
        // the injected fault profile — a lossy link is allowed to lose frames, never to launder a
        // caller's programming error into one (#2428).
        require(peer != selfId) { "Cannot send to self — use broadcast if you intend to loop back" }
        dispatchOutbound(OutboundFrame(payload, Route.To(peer)))
    }

    /** Cannot tell: a [FaultProfile] may have dropped the frame that these bytes were part of, so they would hide the fault. */
    override fun arrivedFrom(peer: PeerId): Long? = null

    /**
     * Waits for the wrapped seam, and never says [FlushOutcome.Drained]: a [FaultProfile] may have dropped a frame,
     * or be holding one in a reorder window.
     */
    override suspend fun flush(timeout: Duration): FlushOutcome =
        delegate.flush(timeout).takeUnless { it == FlushOutcome.Drained } ?: FlushOutcome.Unsupported

    /** The wrapped seam's, except that no [flush] here is confirmed. */
    override val capability: StateFlow<TransportCapability> = delegate.capability.mapCapability { it.withFaults() }

    override val maxPayloadBytes: Int? get() = delegate.maxPayloadBytes

    /**
     * Close the link, applying the active [TeardownFault].
     *
     * [FaultProfile] is deliberately **not** consulted here — it describes frame handling, and a
     * teardown has no frame and no [Direction]. With the default [TeardownFault.None] this is the
     * unconditional passthrough it has always been.
     */
    override suspend fun close(reason: CloseReason) {
        // Frames still in a reorder window are lost with the link (#2882). Counted before the
        // teardown arm runs, so a Slow or Fails close cannot leave them uncounted.
        discardHeld()
        when (val fault = _teardownFault.value) {
            is TeardownFault.None -> delegate.close(reason)
            is TeardownFault.Slow -> {
                _teardownFaultsFired.incrementAndGet()
                delay(fault.delay)
                delegate.close(reason)
            }
            is TeardownFault.Fails -> {
                _teardownFaultsFired.incrementAndGet()
                // Delegate FIRST, then throw — see TeardownFault.Fails' KDoc. The link underneath is
                // genuinely closed, so the rest of the harness stays assertable after the failure.
                delegate.close(reason)
                throw fault.cause
            }
        }
    }

    // ── Internal outbound dispatch ────────────────────────────────────────────

    private suspend fun dispatchOutbound(frame: OutboundFrame) {
        when (val decision = lock.withLock { faultState.evaluateOutbound(frame) }) {
            is OutboundDecision.Send -> {
                send(frame.route, decision.payload)
                _framesDelivered.incrementAndGet()
            }
            is OutboundDecision.Delay -> {
                _framesDelayed.incrementAndGet()
                delay(decision.delay)
                send(frame.route, decision.payload)
                _framesDelivered.incrementAndGet()
            }
            is OutboundDecision.Drop -> {
                _framesDropped.incrementAndGet()
            }
            is OutboundDecision.Buffer -> {
                // Held in FaultState's reorder window until a later send fills it or the profile
                // changes: delayed, and delivered (to its own route) by whichever comes first. If the
                // seam closes first, discardHeld counts it as dropped (#2882).
                _framesDelayed.incrementAndGet()
            }
            is OutboundDecision.SendBurst -> {
                // Each held frame goes where IT was addressed — not where the call that happened to
                // fill the window was going (#2879).
                //
                // Routing each frame to its own peer means a held `sendTo` can name a peer that has
                // left since it was queued. That PeerNotConnected belongs to the held frame, not to
                // the unrelated call flushing the window — which may be a `broadcast`, which never
                // throws for a missing peer — so the frame is dropped and the rest of the burst still
                // goes out. Narrow on purpose: PeerNotConnected is not a supertype of
                // CancellationException, so cancellation still propagates.
                for (held in decision.frames) sendHeld(held)
            }
            is OutboundDecision.CloseLink -> {
                discardHeld()
                delegate.close(decision.reason)
            }
        }
    }

    /** Send one frame out of a reorder window to its own route, counting it delivered or dropped. */
    private suspend fun sendHeld(held: OutboundFrame) {
        try {
            send(held.route, held.payload)
        } catch (_: PeerNotConnected) {
            _framesDropped.incrementAndGet()
            return
        } catch (_: PayloadTooLarge) {
            // Its own call returned when it was held, and this one may be a send of something else.
            _framesDropped.incrementAndGet()
            return
        }
        _framesDelivered.incrementAndGet()
    }

    /**
     * Deliver frames a profile swap drained out of the reorder windows (#2882).
     *
     * Runs after [setFaultProfile] has returned, so the link may close before or during a send.
     * Guard the outbound send itself: a state pre-check cannot prevent a concurrent close from
     * refusing it with a throw nobody is waiting for.
     */
    private suspend fun release(held: HeldFrames) {
        for (frame in held.outbound) {
            try {
                sendHeld(frame)
            } catch (refused: IllegalStateException) {
                // CancellationException is an IllegalStateException too: our own cancellation
                // must stop the release, not count as a drop and carry on with the next frame.
                currentCoroutineContext().ensureActive()
                if (refused !is SeamTorn && delegate.state.value !is SeamState.Torn) throw refused
                _framesDropped.incrementAndGet()
            }
        }
        for (frame in held.inbound) {
            if (delegate.state.value is SeamState.Torn) {
                _framesDropped.incrementAndGet()
            } else {
                spool.deliver(frame)
                _framesDelivered.incrementAndGet()
            }
        }
    }

    /** Empty both reorder windows and count what they held as dropped: it will never be delivered. */
    private fun discardHeld() {
        val held = lock.withLock { faultState.drainHeld() }
        if (held.size > 0) _framesDropped.addAndGet(held.size.toLong())
    }

    private suspend fun send(
        route: Route,
        payload: ByteArray,
    ) {
        when (route) {
            is Route.Broadcast -> delegate.broadcast(payload)
            is Route.To -> delegate.sendTo(route.peer, payload)
        }
    }

    // ── Internal inbound injection ────────────────────────────────────────────

    private suspend fun injectInbound(frame: Swatch) {
        val outcome = lock.withLock { faultState.evaluateInbound(frame) }
        val toDeliver = outcome.frames
        val inboundDelay = faultState.inboundDelay(faultState.profile)

        if (outcome.held) {
            // In a reorder window, not lost: a later frame that fills the window, or a profile swap,
            // delivers it (#2879, #2882).
            _framesDelayed.incrementAndGet()
            return
        }
        if (toDeliver.isEmpty()) {
            _framesDropped.incrementAndGet()
            return
        }
        if (inboundDelay != null) {
            _framesDelayed.incrementAndGet()
            delay(inboundDelay)
        }
        for (f in toDeliver) {
            spool.deliver(f)
            _framesDelivered.incrementAndGet()
        }
    }
}

/**
 * A [Loom] wrapper that constructs [FaultySeam] instances.
 *
 * A [defaultProfile] applies to every link the factory creates. Individual
 * links can override their profile via [FaultySeam.setFaultProfile].
 *
 * [defaultTeardownFault] is the same idea on the orthogonal teardown axis, overridable per-link via
 * [FaultySeam.setTeardownFault].
 *
 * Useful for fault scenarios where **all** links should start partitioned
 * or delayed, then selectively healed per-peer.
 *
 * [scope] must be a [CoroutineScope] that outlives the test — the standard
 * pattern is to pass the [kotlinx.coroutines.test.TestScope] from [runTest].
 */
public class FaultyLoom(
    private val delegate: Loom,
    private val scope: CoroutineScope,
    private val defaultProfile: FaultProfile = FaultProfile.Healthy,
    private val defaultTeardownFault: TeardownFault = TeardownFault.None,
) : Loom {
    private val _links = MutableStateFlow<List<FaultySeam>>(emptyList())

    /** All [FaultySeam] instances created so far, in creation order. */
    public val links: List<FaultySeam> get() = _links.value

    override suspend fun weave(rendezvous: Rendezvous): FaultySeam = wrap(delegate.weave(rendezvous))

    override suspend fun host(pattern: Pattern): FaultySeam = wrap(delegate.host(pattern))

    override suspend fun join(tag: Tag): FaultySeam = wrap(delegate.join(tag))

    /**
     * The [delegate]'s verdict, including when a [defaultProfile] partitions every link, except that no flush is
     * confirmed ([FaultySeam.flush]).
     *
     * A [FaultProfile] describes **link behaviour** (delay, drop, partition) on a link the delegate's
     * fabric already carries; [us.tractat.kuilt.core.FabricAvailability] answers the different,
     * pre-connect question of whether that fabric is usable *on this runtime at all*. This loom has
     * no answer of its own to that — it weaves whatever the delegate weaves — so substituting one
     * would only discard the delegate's established verdict (#1936). A simulated partition belongs
     * on the seam's live surface, not in a claim that the fabric does not exist here.
     */
    override fun capability(): TransportCapability = delegate.capability().withFaults()

    /** Apply [profile] to every link the factory has created so far. */
    public fun setFaultProfileOnAll(profile: FaultProfile) {
        _links.value.forEach { it.setFaultProfile(profile) }
    }

    /** Apply [fault] to every link the factory has created so far. */
    public fun setTeardownFaultOnAll(fault: TeardownFault) {
        _links.value.forEach { it.setTeardownFault(fault) }
    }

    private fun wrap(delegate: Seam): FaultySeam {
        val link = FaultySeam(delegate, scope, defaultProfile, initialTeardownFault = defaultTeardownFault)
        _links.value = _links.value + link
        return link
    }
}

private fun TransportCapability.withFaults(): TransportCapability =
    copy(confirmsFlush = Claim.No("a fault may have dropped the frame, and the flush would not know"))
