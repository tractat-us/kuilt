package us.tractat.kuilt.core

import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * A client [Loom] that weaves **one** base fabric and serves many logical sessions as
 * named channels over a single [NamedMux] — the fix for "every join opens a new socket."
 *
 * In plain terms: a client that joins a lobby *and* a table normally opens two connections.
 * [MuxClientLoom] opens **one** connection and splits it into independent named channels, so
 * `join("lobby")` and `join("table-7")` share a single underlying link.
 *
 * ## How it works
 *
 * The first [weave] lazily weaves [base] once (using [baseRendezvous]) and wraps the resulting
 * [Seam] in a [NamedMux]. Every [weave] thereafter returns `namedMux.channel(nameOf(rendezvous))`
 * — so [host] and [join] for the same logical tag (mapped through [nameOf]) land on the **same**
 * channel name. Concurrent first-weaves are serialised by an internal [Mutex]; the base weaves
 * exactly once per identity (below).
 *
 * ## One base per identity
 *
 * A channel is a view of its base, so it presents the base's id and the far side reads its frames
 * as the base's. A [weave] whose [Rendezvous.selfId] chooses an id therefore gets a channel over a
 * base woven as that id: the first weave as an identity weaves [baseRendezvous] with
 * [Rendezvous.selfId] set to it, and later weaves as that identity share it. A weave that chooses
 * no id runs as [baseRendezvous]'s own identity, the id it chooses or else the base loom's.
 *
 * So two identities never share a link, and each channel presents the id its weave chose. What that
 * protects is the id and nothing more. Two personas joining one room from one device present two
 * ids, not one socket's id twice. Two rooms under two fresh ephemeral personas, an anonymous table
 * each, present ids that share nothing, which is why each such table costs a socket of its own. It
 * does not hide one stored persona's rooms from each other: every roster names that persona, its key
 * and its device id to co-players however many sockets carry them, and a hub server sees every socket
 * a device opens. Who can link what is decided in the anonymous-play record,
 * `docs/architecture/personas.md`. A persona's peer id is derived per room, so for personas this
 * means **one socket per room**: the sharing this loom exists for applies only to the sessions woven
 * as one identity. Over a hub link the app declared per hub ([TransportCapability.derivedIdScope]),
 * a stored persona derives one id for every room on that hub, so its rooms there share one socket.
 *
 * A chosen identity's base lives as long as its channels: closing the last channel woven as that
 * identity closes its base, so a room left leaves no socket behind. The identity a weave gets when
 * it chooses none, [baseRendezvous]'s own, keeps its base until [closeBase], as it always has.
 *
 * Over a hosting base ([baseRendezvous] a [Rendezvous.New]), each chosen identity **hosts its own
 * session** on [base], and tells old clients nothing ([ChosenHostId.OldClients.TellNothing]): a base
 * is a link, never a hub room, so no client too old to read a chosen id dials it. A base loom that
 * holds one hosted session at a time, as `InMemoryLoom` does, then refuses the second identity's
 * weave. The client of a hub joins its base ([Rendezvous.Existing]) rather than hosting it.
 *
 * Each returned channel is a **stable, resumable handle**: weaving the same name twice returns
 * the same [Seam], and closing it ([Seam.close]) tears down only that channel — the base stays
 * live for the others (per-channel close).
 *
 * ## A hub room's chosen id (protocol 16)
 *
 * This loom is the client of a [MuxServerLoom] hub, and its mux speaks the hub link's control frames
 * ([HubControl]), which a plain [NamedMux] does not. Before its first channel frame it says on the
 * link that it reads a room's chosen id, and a channel then presents the hub as the id the hub names
 * for that room: in [Seam.peers], as the sender of its frames, and as a [Seam.sendTo] target. A hub
 * hosting a room as an id its rendezvous chose admits only a client that has said so.
 *
 * ## Resume — heal every channel over one re-established base
 *
 * If the base fabric tears (the socket drops), the next [weave] re-weaves the base **once** and
 * re-keys every previously-woven channel name onto the new base. Each prior handle heals
 * transparently — callers keep the same [Seam] instances and the same stable [Seam.selfId], so a
 * server can re-associate each per-channel membership by [PeerId]. One re-established base heals
 * all channels; no fan-out of N reconnections.
 *
 * A handle keeps the id its room presented as into the fresh generation (#4179). The hub tells a
 * room's chosen id only in answer to a channel's frame, and a resumed session may first need to
 * send to the room by that id: a joiner waits for its host to be in [Seam.peers] before it says
 * anything. So a resumed channel opens with the id its room last presented as, provisionally:
 *
 * - it applies only while the fresh base's one far side is the base peer that said it, so a fresh
 *   base that reaches a hub of another id, or a link with several far sides, drops it at once;
 * - the hub's next word for the room replaces it, its own id included, which the hub sends ahead of
 *   admitting this end to the room again;
 * - and a hub of the same id that no longer hosts the room says nothing, so the id stays presented
 *   on that handle until the handle closes or the hub hosts the room again. A send to it reaches the
 *   hub, which drops a frame for a room it does not host, so a joiner's resume runs out its window.
 *
 * A handle's observable surfaces heal asymmetrically, by design: [Seam.selfId] is frozen across
 * resumes, [Seam.state] and [Seam.peers] **follow** the handle onto the fresh generation (a flow
 * captured before the resume keeps up), but [Seam.incoming] is **per-generation** — it completes at
 * its generation's [SeamState.Torn] and must be re-collected after a resume. Making `incoming`
 * follow would break its "completes on `Torn`" termination contract, which downstream `onCompletion`
 * cleanup relies on.
 *
 * @param base the underlying transport [Loom] (any fabric — WebSocket, TCP, in-memory).
 * @param baseRendezvous how to weave the single base fabric (host a new session or join one).
 * @param scope a [CoroutineScope] owning the per-generation [NamedMux] collectors. **Required** —
 *   no real-dispatcher default, so tests drive the mux under virtual time.
 * @param nameOf maps a [Rendezvous] to the channel name a [weave] resolves to. `host` and `join`
 *   for one logical session must map to the same name.
 * @sample us.tractat.kuilt.core.sampleMuxClientLoom
 */
public class MuxClientLoom(
    private val base: Loom,
    private val baseRendezvous: Rendezvous,
    private val scope: CoroutineScope,
    private val nameOf: (Rendezvous) -> String,
) : Loom {

    /** Serialises base (re-)weaving and channel-handle bookkeeping. */
    private val lock = Mutex()

    /** The active [NamedMux] generation over each identity's current base, absent before its first weave. */
    private val generations = mutableMapOf<PeerId?, NamedMux>()

    /**
     * Stable handles, per identity and channel name. Survive base re-weaves — each re-points to its
     * identity's current generation.
     */
    private val handles = mutableMapOf<Handle, ResumableChannel>()

    /** Which base a channel rides: the identity it presents, and its name on that base's mux. */
    private data class Handle(val identity: PeerId?, val name: String)

    override suspend fun weave(rendezvous: Rendezvous): Seam {
        val key = Handle(identity = rendezvous.selfId ?: baseRendezvous.selfId, name = nameOf(rendezvous))
        return lock.withLock {
            val mux = ensureGeneration(key.identity)
            handles.getOrPut(key) { ResumableChannel(key) }.also { it.repointTo(mux.channel(key.name)) }
        }
    }

    /**
     * The [base] fabric's verdict, verbatim. Multiplexing changes how many logical sessions share a
     * link — not which medium carries it, nor whether that medium is usable on this runtime — so the
     * base's capability *is* this loom's capability, in both halves.
     *
     * Inheriting [Loom]'s default would be strictly worse than an un-established guess: it would
     * discard a verdict already established one layer down. A base that knows its dylib will not
     * load reports [FabricAvailability.Unavailable], and wrapping it must not launder that into a
     * confident `Available`. The [TransportCapability.roles] half matters just as much — it is read
     * pre-weave by `CompositeLoom.weave` and `CompositeSeam.attachDesiredPly` and captured onto the
     * ply for the composite's role rollup, so a muxed ply defaulting to `emptySet()` silently
     * under-reports what the composite can do (#1936).
     *
     * Deliberately **not** generation-aware: [Loom.capability] is the pre-connect surface, answered
     * before and independently of any [weave]. The live per-session view is [Seam.capability].
     */
    override fun capability(): TransportCapability = base.capability()

    /**
     * Closes every current base fabric, tearing down the shared socket of each identity. The next
     * [weave] as an identity re-weaves its base and heals that identity's channel handles onto it.
     */
    public suspend fun closeBase(reason: CloseReason = CloseReason.Normal): Unit =
        lock.withLock { generations.values.forEach { it.closeBase(reason) } }

    /**
     * Let go of [handle] once its channel has closed. When it was the last channel woven as a chosen
     * identity, that identity's base closes and its generation is forgotten, so the next weave as it
     * weaves a fresh base. The default identity's base is the caller's to close ([closeBase]).
     */
    private suspend fun release(key: Handle, handle: ResumableChannel) {
        if (key.identity == baseRendezvous.selfId) return
        val emptied = lock.withLock {
            if (handles[key] === handle) handles.remove(key)
            if (handles.keys.any { it.identity == key.identity }) null else generations.remove(key.identity)
        }
        emptied?.closeBase(CloseReason.Normal)
    }

    /**
     * Returns [identity]'s live generation, re-weaving its base if absent or torn. Caller holds
     * [lock]. A `null` identity weaves [baseRendezvous] as it stands.
     */
    private suspend fun ensureGeneration(identity: PeerId?): NamedMux {
        val previous = generations[identity]
        if (previous != null && previous.baseState.value !is SeamState.Torn) return previous
        val freshBase = base.weave(baseRendezvousAs(identity))
        val fresh = NamedMux(freshBase, scope, HubLinkFraming)
        // Handles of this identity exist only while its generation does ([release]), so with no
        // previous generation there is nothing to repoint.
        if (previous != null) {
            handles.forEach { (key, handle) ->
                if (key.identity == identity) handle.repointTo(fresh.resumedChannel(key.name, previous))
            }
        }
        generations[identity] = fresh
        return fresh
    }

    /**
     * [baseRendezvous] woven as [identity]. The default identity weaves it as it stands. Another
     * hosts or joins as that id, and a hosting base tells old clients nothing
     * ([ChosenHostId.OldClients.TellNothing]): a base is a link, never a hub room, so no client too old
     * to read a chosen id dials it.
     */
    private fun baseRendezvousAs(identity: PeerId?): Rendezvous {
        // Only the default identity can be null (a weave choosing none runs as the base's own), so
        // the null test decides nothing the second one does not; it is the smart cast below needs.
        if (identity == null || identity == baseRendezvous.selfId) return baseRendezvous
        return when (val own = baseRendezvous) {
            is Rendezvous.New -> own.copy(chosenId = ChosenHostId(identity, ChosenHostId.OldClients.TellNothing))
            is Rendezvous.Existing -> own.copy(selfId = identity)
        }
    }

    /**
     * A name-keyed [Seam] handle whose underlying channel is swapped out on every base re-weave.
     * Presents a [selfId] frozen at first resolution so the peer identity is stable across
     * resumes; delegates everything else to the current channel.
     *
     * ## Resume semantics — the surfaces split deliberately
     *
     * - [selfId] is **frozen** at first resolution (stable across every heal).
     * - [state] and [peers] **follow** the handle across heals: a flow captured before a resume
     *   switches to the fresh generation (see [FollowingStateFlow]).
     * - [incoming] is **per-generation**: it binds at collection start and completes at that
     *   generation's [SeamState.Torn]; it does **not** follow a heal — re-collect after a resume.
     *
     * The [state]/[peers] flows are [FollowingStateFlow]s: `.value` reads the current generation
     * live, and a **captured** flow's `collect` follows the swap — on heal the old generation's
     * collection is cancelled and the new generation's flow switched in, emitting its fresh
     * [SeamState.Woven]. A naive `get() = current().state` re-reads the delegate only at property
     * access, leaving a long-lived collector pinned at the pre-heal generation's terminal
     * [SeamState.Torn] (#1387). Following per-collector (no shared relay) means a `.first()` /
     * `filterIsInstance<Torn>().first()` consumer that terminates at/before the first heal behaves
     * exactly as before — only a collector that outlives a heal sees the difference. [incoming] is
     * intentionally *not* made following: its "completes on `Torn`" termination is load-bearing for
     * downstream `onCompletion` cleanup (a following `incoming` would break it).
     */
    private inner class ResumableChannel(private val key: Handle) : Seam {
        private val name: String get() = key.name

        /** Flipped by the first [close], so the handle is let go of once. */
        private val released = atomic(false)

        /** The current generation's channel, published so [state]/[peers] follow every re-point. */
        private val delegate = MutableStateFlow<Seam?>(null)
        private val frozenSelfId = atomic<PeerId?>(null)

        fun repointTo(channel: Seam) {
            frozenSelfId.compareAndSet(null, channel.selfId)
            delegate.value = channel
        }

        private fun current(): Seam =
            delegate.value ?: error("MuxClientLoom channel \"$name\" used before it was woven")

        override val selfId: PeerId get() = frozenSelfId.value ?: current().selfId

        override val peers: StateFlow<Set<PeerId>> = FollowingStateFlow { it.peers }
        override val state: StateFlow<SeamState> = FollowingStateFlow { it.state }

        /**
         * The current generation's per-ply breakdown (#2393), following a heal exactly as [state]
         * and [peers] do.
         *
         * A handle sits one hop above the channel view that actually forwards the base's plies, so
         * without this the breakdown a `MuxClientLoom` consumer reads collapses back to the
         * synthetic `{ PlyId.Sole: state }` the interface default synthesises — and the transitive
         * forwarding stops short of the public entry point.
         *
         * [FollowingStateFlow] rather than a `get() = current().plies`, for the reason recorded
         * there: a captured flow must switch to the fresh generation instead of pinning to the
         * pre-heal one's terminal breakdown (#1387).
         */
        override val plies: StateFlow<Map<PlyId, SeamState>> = FollowingStateFlow { it.plies }

        /**
         * The current generation's channel budget (#2058) — already net of the [NamedMux] header
         * that generation applies, since this handle is a view onto that channel view.
         *
         * Follows a heal for free: the generation is re-read per call, so a resume onto a fresh base
         * publishes the fresh base's number rather than the pre-heal one.
         *
         * `null` before the first [weave], where [current] has nothing to read. That is the honest
         * answer — an unwoven handle knows no ceiling — and it is deliberately a `null` rather than
         * the `error(…)` [selfId] raises: a budget is read on the send path, and a property that
         * throws would turn "I cannot tell you yet" into a crash.
         */
        override val maxPayloadBytes: Int? get() = delegate.value?.maxPayloadBytes

        /**
         * Binds to the current generation **at collection start** and completes when *that*
         * generation reaches [SeamState.Torn]. Unlike [state]/[peers], it does **not** follow a
         * heal — a collection spanning a resume ends on the pre-heal generation. Re-collect
         * `handle.incoming` after a resume. This asymmetry is deliberate (see [ResumableChannel]):
         * [Seam.incoming]'s "completes on Torn" termination is load-bearing for downstream
         * `onCompletion` cleanup, which a cross-generation following flow would break.
         */
        override val incoming: Flow<Swatch> = flow { emitAll(current().incoming) }

        /**
         * A scope-free [StateFlow] view over the current generation's `select`ed flow that follows
         * generation swaps. `.value` reads the live current generation; `collect` re-collects the
         * newest generation via [flatMapLatest] over [delegate], so a captured flow keeps up with a
         * heal instead of pinning to the torn pre-heal generation.
         *
         * [distinctUntilChanged] upholds the [StateFlow] contract that a collector never receives
         * two consecutive equal values *across a swap*: at heal time the pre-heal generation's
         * collapsed value and the fresh generation's initial value can coincide (e.g. `peers`
         * collapses to `{selfId}` on both sides) and [flatMapLatest] alone would deliver it twice.
         *
         * **Missed-`Torn` window.** A following collector is **not** guaranteed to observe the
         * pre-heal generation's terminal [SeamState.Torn]: if a heal completes before the collector
         * resumes, [flatMapLatest] cancels the old generation's collection at the swap and the
         * intermediate `Torn` is conflated away. Inherent to any conflated following design; benign
         * while heals are weave-driven (a wide window between tear and re-weave), but worth noting
         * for a future auto-reconnect that could heal within that window.
         */
        @OptIn(ExperimentalCoroutinesApi::class, ExperimentalForInheritanceCoroutinesApi::class)
        private inner class FollowingStateFlow<T>(
            private val select: (Seam) -> StateFlow<T>,
        ) : StateFlow<T> {
            override val value: T get() = select(current()).value
            override val replayCache: List<T> get() = listOf(value)
            override suspend fun collect(collector: FlowCollector<T>): Nothing {
                delegate.filterNotNull().flatMapLatest { select(it) }.distinctUntilChanged().collect { collector.emit(it) }
                awaitCancellation()
            }
        }

        override suspend fun broadcast(payload: ByteArray): Unit = current().broadcast(payload)

        /**
         * Refused against **this view's** [selfId], not the current generation's.
         *
         * [selfId] is frozen at the first generation (see [frozenSelfId]) precisely so a heal cannot
         * change the identity a holder reads — so that frozen id is the one a caller can self-send
         * to, and delegating the check would hold the send against whatever id the *post-heal* seam
         * happens to publish. Those differ exactly when the freeze is doing its job (#2428).
         */
        override suspend fun sendTo(peer: PeerId, payload: ByteArray) {
            require(peer != selfId) { "Cannot send to self — use broadcast if you intend to loop back" }
            current().sendTo(peer, payload)
        }

        override suspend fun close(reason: CloseReason) {
            try {
                current().close(reason)
            } finally {
                // Shielded, and in a finally: a close that throws or is cancelled must still let the
                // base go, or the socket outlives its rooms.
                if (released.compareAndSet(expect = false, update = true)) {
                    withContext(NonCancellable) { release(key, this@ResumableChannel) }
                }
            }
        }
    }
}
