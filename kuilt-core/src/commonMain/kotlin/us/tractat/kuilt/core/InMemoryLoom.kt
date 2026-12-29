package us.tractat.kuilt.core

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import us.tractat.kuilt.core.SeamState.Torn
import us.tractat.kuilt.core.SeamState.Woven
import kotlin.time.Duration
import us.tractat.kuilt.core.fabric.Claim
import us.tractat.kuilt.core.fabric.LinkFeatures

/**
 * In-memory implementation of [Loom] for use in tests and
 * integration harnesses. All [Seam] instances produced by the same
 * factory instance share a single in-memory mesh.
 *
 * **One instance is exactly one flat mesh — hence one *concurrently* hosted room.**
 * A single [InMemoryLoom] has no notion of separate sessions: every seam it
 * weaves (whether via [host]/[Rendezvous.New] or [join]/[Rendezvous.Existing])
 * joins the *same* peer set and receives every broadcast on it. So the correct
 * shape is **one [host] plus any number of [join]s** — that is the whole mesh.
 *
 * Hosting a **second, concurrent** room on one instance (a second
 * [Rendezvous.New] while the first host seam is still live) is a misuse: the two
 * "rooms" would silently cross-admit each other's members over the shared mesh
 * rather than being isolated. To make that loud rather than silently corrupt, a
 * second concurrent [Rendezvous.New] throws [IllegalStateException]. For
 * multi-room tests, use one [InMemoryLoom] per room, or the `InMemoryRoomFabric`
 * helper in `:kuilt-test`.
 *
 * **Re-hosting after the prior host tears is allowed.** Once the hosting seam is
 * closed/removed, a fresh [Rendezvous.New] is permitted again — this models a
 * real fabric's re-host-after-drop and keeps client-side resume (`MuxClientLoom`
 * re-weaves its base after a tear) and dynamic ply re-attach (`CompositeLoom`
 * re-weaves a detached ply) working over the in-memory bedrock. The guard rejects
 * two *live* hosts, never a sequential re-weave. [Rendezvous.Existing] (joiners)
 * stays unlimited and never touches the guard.
 *
 * Thread-safe, from two separate mechanisms — worth naming apart, because the [Mutex] is the
 * *factory's* and does not reach inside a seam. The shared mesh state (the link registry, the peer
 * roster, sequence assignment) is protected by that [Mutex]; a seam's own close-once latch is
 * outside it and is atomic in its own right, since `close` is reachable concurrently from any
 * dispatcher (#2328). Frame delivery is bounded and backpressured via one [Spool] per link, with
 * overflow behaviour chosen by [DeliveryPolicy].
 *
 * The suspending [deliver] call happens **outside** the factory mutex —
 * sequence numbers are assigned under the lock, then delivery is performed
 * after releasing it, so a `SUSPEND`-policy backpressure suspension never
 * holds the mutex.
 *
 * Not a production transport — no discovery, no network, no serialization.
 * Intended to be the test bedrock for `:session-protocol` and every layer
 * above it.
 *
 * **Three of the four universal factory knobs are deliberately absent (#1430).** The convention
 * puts `selfId`, `policy`, `weaveTimeout` and `dispatcher` on a fabric factory *only where the
 * fabric honours them* — an accepted-then-ignored argument is worse than an absent one — and here
 * only [policy] survives that test:
 *
 * - **`selfId`** — one loom is one mesh with *many* seams, and the link registry is keyed by each
 *   seam's [PeerId]. A loom-level identity would hand every seam the same key, so a second
 *   [weave] would evict the first from the registry and [peers] would collapse to a single entry.
 *   The knob is not merely meaningless here, as it is on a one-seam-per-loom fabric; it is
 *   structurally incompatible with one-loom-many-seams. A seam's id is per weave instead: the
 *   [Rendezvous.selfId] it names, or else one minted by `nextMeshPeerId`, whose KDoc explains why
 *   it is a counter and not [freshPeerId]. A chosen id already live on this mesh is refused with
 *   [IllegalStateException]: two seams under one key would evict each other from the registry.
 * - **`weaveTimeout`** — [weave] reaches no remote and never suspends on one: both branches take
 *   the mutex and hand back an already-live seam. There is no rendezvous for a clock to bound,
 *   so [LoomDefaults.WEAVE_TIMEOUT] has nothing to apply to.
 * - **`dispatcher`** — this loom owns no [kotlinx.coroutines.CoroutineScope] and launches nothing.
 *   There is no work here for a dispatcher to schedule.
 */
public class InMemoryLoom(
    private val policy: DeliveryPolicy = DeliveryPolicy.Reliable,
) : Loom {
    private val mutex = Mutex()

    // Shared peer set: every link in the mesh observes this same StateFlow.
    private val _peers = MutableStateFlow<Set<PeerId>>(emptySet())

    // Registry of active links by their selfId.
    private val links = mutableMapOf<PeerId, InMemorySeam>()

    // Monotonically increasing counter used to generate unique peer IDs.
    private var peerCounter = 0

    // A single flat mesh hosts one room at a time. Holds the PeerId of the live
    // host seam while one exists; null when no host is live. A second New while
    // this is non-null would silently cross-admit two concurrent rooms; it is
    // cleared when the host seam is removed, so a sequential re-host is allowed.
    private var hostId: PeerId? = null

    /**
     * [FabricAvailability.Available] is a **fact** here, not a guess (#1746): this fabric is the
     * object itself. It opens no socket, acquires no OS resource, needs no permission and reaches
     * no remote, so there is nothing left that could make a weave unattemptable. Roleless because
     * no [TransportRole] describes an in-process mesh.
     */
    override fun capability(): TransportCapability =
        TransportCapability(
            roles = emptySet(),
            availability = FabricAvailability.Available,
            encrypted = Claim.No("in memory: there is no wire to encrypt"),
            confirmsFlush = Claim.Yes,
            watchesPath = Claim.No("in memory: there is no path to watch"),
            reach = Reach.DIRECT,
            features = LinkFeatures.none("in memory: there is no link"),
        )

    override suspend fun weave(rendezvous: Rendezvous): Seam =
        when (rendezvous) {
            is Rendezvous.New -> mutex.withLock {
                check(hostId == null) {
                    "InMemoryLoom is a single flat mesh — hosting two rooms on one instance cross-admits " +
                        "their members. Use InMemoryRoomFabric (:kuilt-test) for multi-room tests, or one " +
                        "InMemoryLoom per room."
                }
                newSeam(rendezvous.selfId).also { hostId = it.selfId }
            }
            is Rendezvous.Existing -> mutex.withLock {
                require(rendezvous.tag is InMemoryTag) {
                    "InMemoryLoom only joins InMemoryTag, got ${rendezvous.tag::class}"
                }
                newSeam(rendezvous.selfId)
            }
        }

    /** A seam on this mesh as [chosen], or as the next ordinal when the rendezvous chose no id. */
    private fun newSeam(chosen: PeerId?): InMemorySeam {
        val id = chosen ?: nextMeshPeerId()
        check(id !in links) {
            "InMemoryLoom already has a live seam as ${id.value}; two seams on one mesh need two ids"
        }
        val link = InMemorySeam(id, this, policy)
        links[id] = link
        _peers.update { it + id }
        return link
    }

    public val peers: StateFlow<Set<PeerId>> = _peers.asStateFlow()

    internal suspend fun dispatch(
        sender: PeerId,
        payload: ByteArray,
        recipient: PeerId?,
    ) {
        // Snapshot (target, sequenced-frame) pairs under the lock — sequence assignment stays
        // atomic and ordered — then deliver outside the lock so a SUSPEND-policy backpressure
        // suspension never holds the factory mutex.
        val deliveries: List<Pair<InMemorySeam, Swatch>> = mutex.withLock {
            val targetIds = if (recipient == null) {
                links.keys.filter { it != sender }
            } else {
                listOf(recipient)
            }
            targetIds.mapNotNull { targetId ->
                val target = links[targetId] ?: return@mapNotNull null
                target to Swatch(payload = payload, sender = sender, sequence = target.nextSequence())
            }
        }
        for ((target, frame) in deliveries) {
            target.deliver(frame)
        }
    }

    /**
     * The only way a seam leaves the registry. It flips the seam's [peersLatch] and runs [onLatched]
     * before it touches the registry, and does nothing, returning `false`, if the latch was already up.
     *
     * The order is the point (#4251). The seam's `peers` is the registry viewed through
     * [latchingTo], which hides a registry value only if it was written after the latch flipped.
     * When the last seam leaves, the registry becomes `{}`, and that must never reach a collector.
     * Taking the latch here, rather than leaving the seam to flip it first, means no caller can
     * empty the registry ahead of its own latch.
     */
    internal suspend fun leave(id: PeerId, peersLatch: MutableStateFlow<Boolean>, onLatched: () -> Unit): Boolean {
        if (!peersLatch.compareAndSet(expect = false, update = true)) return false
        onLatched()
        mutex.withLock {
            links.remove(id)
            _peers.update { it - id }
            // The host seam tore/left: clear the guard so a sequential re-host
            // (client-side resume, dynamic ply re-attach) can weave a fresh New.
            if (id == hostId) hostId = null
        }
        return true
    }

    /**
     * Mint the next identity for a seam woven on THIS mesh — a readable ordinal, not [freshPeerId].
     *
     * The counter is deliberate, and is not the per-loom counter that [freshPeerId] exists to
     * replace. That defect was cross-*device* collision: two phones each minting `peer-1` and
     * colliding the instant they met. One [InMemoryLoom] is one in-process mesh whose frames never
     * leave it, so a value unique among the instance's live seams is unique everywhere it can be
     * observed, and the counter buys back something a UUID costs — a failing test in any module
     * above this one prints `peer-1`/`peer-2` rather than two indistinguishable hex blobs.
     *
     * Unique among *live* seams only: an ordinal is skipped only while a live seam has chosen it, so
     * an id that a since-closed seam chose can be minted later. A test that compares ids across a
     * closed seam's lifetime should choose them.
     *
     * Guarded by the factory [mutex]: both [weave] branches hold it across [newSeam].
     */
    private fun nextMeshPeerId(): PeerId {
        // Skips an ordinal a rendezvous already chose, so a chosen `peer-2` is never minted twice.
        do {
            peerCounter++
        } while (PeerId("peer-$peerCounter") in links)
        return PeerId("peer-$peerCounter")
    }
}

/**
 * A [Tag] implementation for the in-memory transport. Since
 * the in-memory factory does not need network discovery, this carries only
 * the session name. The factory itself provides the mesh context.
 */
public data class InMemoryTag(
    override val sessionName: String,
    override val peerKey: String = sessionName,
    override val roomKey: String? = null,
) : Tag

private class InMemorySeam(
    override val selfId: PeerId,
    private val factory: InMemoryLoom,
    policy: DeliveryPolicy,
) : Seam {
    private val spool = Spool<Swatch>(policy)

    // Monotonic: flipped exactly once, by `factory.leave` from close(). A StateFlow rather than a
    // plain `var` because `peers` below latches on it, and because an atomic compareAndSet is
    // what makes close() idempotent under a multi-threaded dispatcher.
    private val closed = MutableStateFlow(false)
    private var sequenceCounter = 0L

    override val capability: StateFlow<TransportCapability> = MutableStateFlow(
        TransportCapability(
            roles = emptySet(),
            availability = FabricAvailability.Unknown("no live path observer on this fabric"),
            encrypted = Claim.No("in memory: there is no wire to encrypt"),
            confirmsFlush = Claim.Yes,
            watchesPath = Claim.No("in memory: there is no path to watch"),
            reach = Reach.DIRECT,
            features = LinkFeatures.none("in memory: there is no link"),
        ),
    ).asStateFlow()

    /**
     * The shared mesh registry while this seam is live, and exactly `{ selfId }` once it has closed
     * (#1849, obligation from #1816). A torn fabric can reach nobody, so a decorator folding this
     * seam must not read a remote peer out of it, and `selfId` must not go missing either — which
     * it would if this stayed the raw registry, since `close()` removes this peer from it.
     *
     * [latchingTo] rather than a mapped view: the registry is **shared**, so it keeps changing after
     * this seam tears, and a constant transform over it would re-publish `{ selfId }` on every one of
     * those changes. See that function's KDoc.
     */
    override val peers: StateFlow<Roster> =
        @OptIn(CoreInternalApi::class) factory.peers.asRosterOf(selfId).latchingTo(latched = closed, terminal = Roster(selfId))

    // In-memory fabric is immediately live — no async link establishment.
    // ALLOW-bareSeamState: one writer. `close()` is the only site that writes it, behind the
    // close-once latch `factory.leave` flips with a compareAndSet, so there is no second write to
    // lose the `Torn` to.
    private val _state = MutableStateFlow<SeamState>(Woven)
    override val state: StateFlow<SeamState> = _state.asStateFlow()

    override val incoming: Flow<Swatch> = spool.incoming

    override suspend fun broadcast(payload: ByteArray) {
        checkNotClosed()
        factory.dispatch(sender = selfId, payload = payload, recipient = null)
    }

    override suspend fun sendTo(
        peer: PeerId,
        payload: ByteArray,
    ) {
        checkNotClosed()
        require(peer != selfId) { "Cannot send to self — use broadcast if you intend to loop back" }
        if (peer !in factory.peers.value) throw PeerNotConnected(peer)
        factory.dispatch(sender = selfId, payload = payload, recipient = peer)
    }

    // Frames arrive whole.
    override fun arrivedFrom(peer: PeerId): Long? = null

    // No queue here: `sendTo` and `broadcast` return only once the frame is in the recipient's spool.
    override suspend fun flush(timeout: Duration): FlushOutcome =
        if (closed.value) FlushOutcome.Failed(SeamTorn("Seam for $selfId is closed")) else FlushOutcome.Drained

    override suspend fun close(reason: CloseReason) {
        // Publish the roster collapse FIRST. `peers` latches the instant this flips, so a consumer
        // woken by the terminal `Torn` below already reads `{ selfId }` and can never observe the
        // pre-close roster through a torn seam (#1816). `leave` flips it with a compareAndSet, which
        // makes the close-once guard atomic rather than a read-then-write race, and flips it before
        // it empties the registry, which keeps the registry's `{}` out of `peers` (#4251).
        if (!factory.leave(selfId, peersLatch = closed) { _state.value = Torn(reason) }) return
        spool.close()
    }

    internal fun nextSequence(): Long = ++sequenceCounter

    internal suspend fun deliver(frame: Swatch) {
        if (!closed.value) spool.deliver(frame)
    }

    private fun checkNotClosed() {
        if (_state.value is Torn) throw SeamTorn("Seam for $selfId is closed")
    }
}
