@file:OptIn(us.tractat.kuilt.core.CoreInternalApi::class)

package us.tractat.kuilt.conformance

import kotlinx.atomicfu.atomic
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import us.tractat.kuilt.core.CloseReason
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.FabricAvailability
import us.tractat.kuilt.core.FlushOutcome
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Roster
import us.tractat.kuilt.core.asRosterOf
import us.tractat.kuilt.core.PeerNotConnected
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.Spool
import us.tractat.kuilt.core.Swatch
import us.tractat.kuilt.core.Tag
import us.tractat.kuilt.core.TransportCapability
import kotlin.time.Duration
import us.tractat.kuilt.core.SeamTorn
import us.tractat.kuilt.test.testCapability
import us.tractat.kuilt.test.testCapabilityFlow

/**
 * A test [Loom] whose [Seam]s start in [SeamState.Weaving] and only transition
 * to [SeamState.Woven] when [DelayedWovenSeam.markWoven] is called explicitly.
 *
 * This harness reproduces the radio-fabric timing window — the state where
 * `weave()` has returned but the fabric link is not yet live — in a fully
 * deterministic, in-memory environment. Use it to verify that consumers
 * (e.g. `SeamRoom`) correctly await [SeamState.Woven] before transmitting,
 * rather than assuming the seam is live immediately after `weave()` returns.
 *
 * ## Usage
 * ```kotlin
 * val loom = DelayedWovenLoom()
 * val seam = loom.host(pattern)              // state == Weaving
 * // ... seam is Weaving here ...
 * (seam as DelayedWovenSeam).markWoven()     // state → Woven
 * ```
 *
 * Frame routing is in-memory. [broadcast] and [sendTo] deliver frames to all
 * other seams on the same loom regardless of [SeamState] — this lets tests
 * inspect whether frames sent while [SeamState.Weaving] ever arrive.
 *
 * Inbound delivery is bounded and backpressured via one [Spool] per receiver,
 * with overflow behaviour chosen by [policy] (default [DeliveryPolicy.Reliable]).
 */
public class DelayedWovenLoom(
    private val policy: DeliveryPolicy = DeliveryPolicy.Reliable,
) : Loom {
    private val _peers = MutableStateFlow<Set<PeerId>>(emptySet())
    private val links = mutableMapOf<PeerId, DelayedWovenSeam>()
    private var counter = 0

    override fun capability(): TransportCapability =
        testCapability(availability = FabricAvailability.Available)

    override suspend fun weave(rendezvous: Rendezvous): Seam {
        val id = rendezvous.selfId ?: freshId()
        check(id !in links) { "DelayedWovenLoom already has a live seam as ${id.value}" }
        val seam = DelayedWovenSeam(id, this, policy)
        links[id] = seam
        _peers.update { it + id }
        return seam
    }

    internal suspend fun dispatch(sender: PeerId, payload: ByteArray, recipient: PeerId?) {
        val targets = if (recipient == null) {
            links.keys.filter { it != sender }
        } else {
            listOf(recipient)
        }
        for (targetId in targets) {
            val target = links[targetId] ?: continue
            val swatch = Swatch(payload = payload, sender = sender)
            target.deliver(swatch)
        }
    }

    internal fun remove(id: PeerId) {
        links.remove(id)
        _peers.update { it - id }
    }

    /** Test hook: the seams woven by this loom, in weave order. */
    public val wovenSeams: List<DelayedWovenSeam> get() = links.values.toList()

    internal val peers: StateFlow<Set<PeerId>> = _peers.asStateFlow()

    private fun freshId(): PeerId {
        counter++
        return PeerId("delayed-woven-$counter")
    }
}

/**
 * A [Seam] produced by [DelayedWovenLoom] that starts [SeamState.Weaving].
 *
 * Call [markWoven] to transition to [SeamState.Woven], simulating a radio
 * fabric completing its link-establishment phase.
 *
 * Inbound delivery is bounded via a [Spool] — the same primitive used by
 * `InMemoryLoom` — so backpressure and overflow behaviour follow the loom's
 * [DeliveryPolicy].
 */
public class DelayedWovenSeam internal constructor(
    override val selfId: PeerId,
    private val loom: DelayedWovenLoom,
    policy: DeliveryPolicy,
) : Seam {
    // ALLOW-bareSeamState: neither writer can lose a terminal write. [markWoven] is a
    // `compareAndSet(Weaving, Woven)`, which fails outright once `Torn` is published; [close]'s
    // `Torn` is the sole other write and sits behind the `closed.compareAndSet` close-once latch.
    private val _state = MutableStateFlow<SeamState>(SeamState.Weaving)
    override val capability: StateFlow<TransportCapability> = testCapabilityFlow()
    override val state: StateFlow<SeamState> = _state.asStateFlow()

    override val peers: StateFlow<Roster> = loom.peers.asRosterOf(selfId)

    private val spool = Spool<Swatch>(policy)
    override val incoming: Flow<Swatch> = spool.incoming

    private var sequenceCounter = 0L

    /**
     * The close-once latch. Atomic, not a plain `var`: [close] is reachable from any coroutine on
     * any dispatcher, and a check-then-set guard lets two callers both observe `false` and both run
     * the body — which then calls [DelayedWovenLoom.remove] twice, mutating the loom's plain map
     * concurrently. A plain `var` also has no visibility guarantee at all, so a close on one thread
     * need never become observable to [deliver] on another (#2328).
     */
    private val closed = atomic(false)

    /** Transition this seam from [SeamState.Weaving] to [SeamState.Woven]. */
    public fun markWoven() {
        _state.compareAndSet(SeamState.Weaving, SeamState.Woven)
    }

    override suspend fun broadcast(payload: ByteArray) {
        checkNotClosed()
        loom.dispatch(sender = selfId, payload = payload, recipient = null)
    }

    override suspend fun sendTo(peer: PeerId, payload: ByteArray) {
        checkNotClosed()
        require(peer != selfId) { "Cannot send to self — use broadcast if you intend to loop back" }
        if (peer !in loom.peers.value) throw PeerNotConnected(peer)
        loom.dispatch(sender = selfId, payload = payload, recipient = peer)
    }

    override suspend fun close(reason: CloseReason) {
        if (!closed.compareAndSet(expect = false, update = true)) return
        _state.value = SeamState.Torn(reason)
        loom.remove(selfId)
        spool.close()
    }

    internal suspend fun deliver(swatch: Swatch) {
        if (!closed.value) spool.deliver(swatch.copy(sequence = ++sequenceCounter))
    }

    private fun checkNotClosed() {
        if (_state.value is SeamState.Torn) throw SeamTorn("DelayedWovenSeam for $selfId is closed")
    }

    /** Cannot tell: it hands each frame over whole, so there is never a part of one that has come. */
    override fun arrivedFrom(peer: PeerId): Long? = null

    // A test seam for the Weaving state, with nothing to say about sends.
    override suspend fun flush(timeout: Duration): FlushOutcome = FlushOutcome.Unsupported
}
