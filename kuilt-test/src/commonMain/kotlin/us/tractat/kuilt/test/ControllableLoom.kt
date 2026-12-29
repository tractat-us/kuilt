@file:OptIn(us.tractat.kuilt.core.CoreInternalApi::class)

package us.tractat.kuilt.test

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import us.tractat.kuilt.core.CloseReason
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.FabricAvailability
import us.tractat.kuilt.core.FlushOutcome
import us.tractat.kuilt.core.Loom
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Roster
import us.tractat.kuilt.core.asRosterOf
import us.tractat.kuilt.core.PeerNotConnected
import us.tractat.kuilt.core.Rendezvous
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.Spool
import us.tractat.kuilt.core.Swatch
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.core.latchingTo
import kotlin.time.Duration
import us.tractat.kuilt.core.SeamTorn

/**
 * A drop-in replacement for [us.tractat.kuilt.core.InMemoryLoom] with
 * **controllable per-peer delivery** for deterministic concurrency testing.
 *
 * By default every frame fans out immediately — identical to [us.tractat.kuilt.core.InMemoryLoom].
 * When a peer is *held*, outbound frames addressed to that peer are buffered locally and
 * not forwarded to its `incoming` until [releaseDelivery] or [deliverNext] is called.
 *
 * This lets tests script interleavings that the atomic `InMemoryLoom.dispatch` cannot
 * express — for example: peer A acts on local state while peer C's concurrent frame
 * is held, then release C's frames to observe late-delivery convergence.
 *
 * ## Control surface
 *
 * - [holdDelivery] — buffer all subsequent frames destined for [to].
 * - [releaseDelivery] — flush the hold queue for [to] in FIFO order and resume
 *   immediate delivery.
 * - [deliverNext] — flush exactly one buffered frame to [to]; hold mode stays active.
 * - [bufferedCount] — number of frames currently buffered for [to].
 *
 * ## Peers and IDs
 *
 * Peers join by calling [weave] (or the [host]/[join] shortcuts). A seam's `selfId` is the
 * [Rendezvous.selfId] when the rendezvous chooses one. Otherwise a [Rendezvous.New] takes it from
 * the [us.tractat.kuilt.core.Pattern]'s session name (or auto-generates `peer-N` when blank), and
 * [Rendezvous.Existing] uses the tag's session name the same way.
 */
public class ControllableLoom(
    public val policy: DeliveryPolicy = DeliveryPolicy.Reliable,
) : Loom {

    private val mutex = Mutex()
    private val _peers = MutableStateFlow<Set<PeerId>>(emptySet())
    private val seams = mutableMapOf<PeerId, ControllableSeam>()
    private var counter = 0

    /** Peers whose inbound queue is held. */
    private val held = mutableSetOf<PeerId>()

    /** Buffered (sender, payload) pairs per destination peer. */
    private val holdQueues = mutableMapOf<PeerId, ArrayDeque<Pair<PeerId, ByteArray>>>()

    override suspend fun weave(rendezvous: Rendezvous): ControllableSeam =
        mutex.withLock { newSeam(peerId(rendezvous)) }

    override fun capability(): TransportCapability =
        testCapability(availability = FabricAvailability.Available)

    // ── Control surface ───────────────────────────────────────────────────────
    // holdDelivery and bufferedCount are synchronous — they only touch the hold
    // bookkeeping structures, never the Spool.  releaseDelivery and deliverNext
    // are suspend because flushing the hold queue calls the suspending Spool.deliver.

    /** Start buffering frames destined for [to] rather than delivering them immediately. */
    public fun holdDelivery(to: PeerId) {
        held.add(to)
        holdQueues.getOrPut(to) { ArrayDeque() }
    }

    /**
     * Flush all buffered frames for [to] in FIFO order and resume immediate delivery.
     */
    public suspend fun releaseDelivery(to: PeerId) {
        held.remove(to)
        drainQueue(to)
    }

    /**
     * Flush exactly one buffered frame to [to]; hold mode remains active.
     *
     * @return `true` if a frame was delivered, `false` if the queue was empty.
     */
    public suspend fun deliverNext(to: PeerId): Boolean {
        val queue = holdQueues[to] ?: return false
        if (queue.isEmpty()) return false
        val (sender, payload) = queue.removeFirst()
        val delivery = snapshotDelivery(to, sender, payload) ?: return true
        delivery.first.deliver(delivery.second)
        return true
    }

    /** Number of frames currently buffered for [to]. */
    public fun bufferedCount(to: PeerId): Int = holdQueues[to]?.size ?: 0

    // ── Internal mesh ─────────────────────────────────────────────────────────

    internal suspend fun dispatch(sender: PeerId, payload: ByteArray, recipient: PeerId?) {
        // A held frame outlives the send, so keep the bytes as they are now.
        val sent = payload.copyOf()
        // Snapshot sequence-assigned frames under the lock, then deliver outside so a
        // SUSPEND-policy backpressure suspension never holds the factory mutex.
        val deliveries: List<Pair<ControllableSeam, Swatch>> = mutex.withLock {
            val targets = recipientsFor(sender, recipient)
            targets.mapNotNull { target ->
                if (target in held) {
                    holdQueues.getOrPut(target) { ArrayDeque() }.addLast(sender to sent)
                    null
                } else {
                    snapshotDelivery(target, sender, sent)
                }
            }
        }
        for ((seam, frame) in deliveries) {
            seam.deliver(frame)
        }
    }

    /**
     * The only way a seam leaves the registry. It flips the seam's [peersLatch] and runs [onLatched]
     * before it touches the registry, and does nothing, returning `false`, if the latch was already up.
     * The order keeps the registry's `{}`, once the last seam leaves, out of every seam's `peers`
     * (#4251). Identical to `InMemoryLoom.leave`.
     */
    internal suspend fun leave(id: PeerId, peersLatch: MutableStateFlow<Boolean>, onLatched: () -> Unit): Boolean {
        if (!peersLatch.compareAndSet(expect = false, update = true)) return false
        onLatched()
        mutex.withLock {
            seams.remove(id)
            _peers.update { it - id }
        }
        return true
    }

    internal val peersState: StateFlow<Set<PeerId>> = _peers.asStateFlow()

    // ── Private helpers ───────────────────────────────────────────────────────

    private fun newSeam(id: PeerId): ControllableSeam {
        check(id !in seams) {
            "ControllableLoom already has a live seam as ${id.value}; two seams on one loom need two ids"
        }
        val seam = ControllableSeam(id, this, policy)
        seams[id] = seam
        _peers.update { it + id }
        return seam
    }

    private fun peerId(rendezvous: Rendezvous): PeerId =
        rendezvous.selfId ?: when (rendezvous) {
            is Rendezvous.New -> PeerId(rendezvous.pattern.sessionName.ifBlank { freshId() })
            is Rendezvous.Existing -> PeerId(rendezvous.tag.sessionName.ifBlank { freshId() })
        }

    /** The next `peer-N` no live seam holds, so a chosen `peer-2` is never minted twice. */
    private fun freshId(): String {
        do {
            counter++
        } while (PeerId("peer-$counter") in seams)
        return "peer-$counter"
    }

    private fun recipientsFor(sender: PeerId, recipient: PeerId?): List<PeerId> =
        if (recipient == null) seams.keys.filter { it != sender } else listOf(recipient)

    /** Assigns a sequence number and builds the [Swatch] for a single (target, sender, payload) triple. */
    private fun snapshotDelivery(
        target: PeerId,
        sender: PeerId,
        payload: ByteArray,
    ): Pair<ControllableSeam, Swatch>? {
        val seam = seams[target] ?: return null
        val frame = Swatch(payload = payload, sender = sender, sequence = seam.nextSequence())
        return seam to frame
    }

    private suspend fun drainQueue(to: PeerId) {
        val queue = holdQueues[to] ?: return
        val deliveries = buildList {
            while (queue.isNotEmpty()) {
                val (sender, payload) = queue.removeFirst()
                val delivery = snapshotDelivery(to, sender, payload)
                if (delivery != null) add(delivery)
            }
        }
        for ((seam, frame) in deliveries) {
            seam.deliver(frame)
        }
    }
}

/**
 * A [Seam] produced by [ControllableLoom]. Delivery is controlled by the parent loom;
 * callers interact with it identically to any other [Seam].
 */
public class ControllableSeam internal constructor(
    override val selfId: PeerId,
    private val loom: ControllableLoom,
    policy: DeliveryPolicy,
) : Seam {

    private val spool = Spool<Swatch>(policy)

    // Monotonic: flipped exactly once, by `loom.leave` from close(). A StateFlow rather than a
    // plain `var` because `peers` below latches on it, and because an atomic compareAndSet is
    // what makes close() idempotent under a multi-threaded dispatcher.
    private val closed = MutableStateFlow(false)
    private var sequenceCounter = 0L

    override val capability: StateFlow<TransportCapability> = testCapabilityFlow()

    /**
     * The loom's shared registry while this seam is live, and exactly `{ selfId }` once it has closed
     * (#2443, obligation from #1816). Handing the raw registry through failed **both** halves at once:
     * a torn seam kept naming every remaining remote, and [close] removes this peer from that registry
     * so its own id went missing too.
     *
     * [latchingTo] rather than a mapped view: the registry is **shared**, so it keeps changing after
     * this seam tears, and a constant transform over it would re-publish `{ selfId }` to every
     * surviving collector on each of those changes. Identical to `InMemorySeam`, which this loom is a
     * drop-in replacement for and which was fixed the same way in #1849.
     */
    override val peers: StateFlow<Roster> =
        loom.peersState.asRosterOf(selfId).latchingTo(latched = closed, terminal = Roster(selfId))

    // ALLOW-bareSeamState: one writer. `close()` is the only site that writes it, behind the
    // close-once latch `loom.leave` flips with a compareAndSet, so there is no second write to
    // lose the `Torn` to.
    private val _state = MutableStateFlow<SeamState>(SeamState.Woven)
    override val state: StateFlow<SeamState> = _state.asStateFlow()

    override val incoming: Flow<Swatch> = spool.incoming

    override suspend fun broadcast(payload: ByteArray) {
        checkNotClosed()
        loom.dispatch(sender = selfId, payload = payload, recipient = null)
    }

    override suspend fun sendTo(peer: PeerId, payload: ByteArray) {
        checkNotClosed()
        require(peer != selfId) { "Cannot send to self — use broadcast if you intend to loop back" }
        // Deliberately the loom's registry rather than `peers` above: `checkNotClosed` already refused
        // a torn *self*, and a torn *addressee* has been removed from the registry by its own close().
        // Making every fabric's `sendTo` read its own `peers` is #2456, and `InMemorySeam` has the
        // identical shape — changing one of the pair here would only split them.
        if (peer !in loom.peersState.value) throw PeerNotConnected(peer)
        loom.dispatch(sender = selfId, payload = payload, recipient = peer)
    }

    override suspend fun close(reason: CloseReason) {
        // Publish the roster collapse FIRST. `peers` latches the instant this flips, so a consumer
        // woken by the terminal `Torn` below already reads `{ selfId }` and can never observe the
        // pre-close roster through a torn seam (#1816). `leave` flips it with a compareAndSet, which
        // makes the close-once guard atomic rather than a read-then-write race, and flips it before
        // it empties the registry, which keeps the registry's `{}` out of `peers` (#4251).
        if (!loom.leave(selfId, peersLatch = closed) { _state.value = SeamState.Torn(reason) }) return
        spool.close()
    }

    internal fun nextSequence(): Long = ++sequenceCounter

    internal suspend fun deliver(frame: Swatch) {
        if (!closed.value) spool.deliver(frame)
    }

    private fun checkNotClosed() {
        if (_state.value is SeamState.Torn) throw SeamTorn("Seam for $selfId is closed")
    }

    /** Cannot tell: the test delivers each frame whole, so there is never a part of one that has come. */
    override fun arrivedFrom(peer: PeerId): Long? = null

    // The test decides when a frame is delivered, so none has left until it says so.
    override suspend fun flush(timeout: Duration): FlushOutcome = FlushOutcome.Unsupported
}
