package us.tractat.kuilt.core

import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Duration

/**
 * The per-channel framing strategy: how one channel view wraps outbound payloads and
 * recognises / strips its own inbound frames. Precomputed once per channel (in
 * [MuxFraming.forKey]) so the hot send/receive path never re-derives its header — e.g.
 * [NamedMux] encodes the channel name to bytes once, not on every [Seam.broadcast].
 */
internal interface ChannelFraming {
    /**
     * How many bytes [wrap] adds to a payload — the reservation a channel view holds back from the
     * budget it publishes (see [Seam.maxPayloadBytes], #2058).
     *
     * Constant for the life of a view, since the header is precomputed per channel: a byte tag
     * costs one byte, a name costs `1 + nameBytes.size`.
     */
    val overheadBytes: Int

    /** Wrap [payload] with this channel's outbound header. */
    fun wrap(payload: ByteArray): ByteArray

    /** Remove this channel's header from [swatch] (zero-copy view). */
    fun strip(swatch: Swatch): Swatch

    /** True iff [swatch] is framed for this channel. */
    fun belongsTo(swatch: Swatch): Boolean

    /**
     * The id this channel's far side says it presents as here, when [swatch] is that word, or
     * `null` for every other frame. Only a hub link's channels read such a word ([HubControl.RoomId],
     * through [HubLinkFraming]). Every other framing answers `null` always, so no peer on a mesh can
     * rename itself on a channel by sending one.
     */
    fun presentedAs(swatch: Swatch): PeerId? = null
}

/** Maps a channel key [K] to the [ChannelFraming] used by that channel's view. */
internal interface MuxFraming<K> {
    fun forKey(key: K): ChannelFraming

    /**
     * Frames the mux puts on its base, once, before its first channel frame: what this end reads,
     * said to whoever reads the link ([HubControl.Hello]). Empty for every framing but a hub
     * link's. Encoded afresh on each call, so no two sends share an array a base might keep.
     *
     * Sent and never answered for: the mux does not wait for anything back. A send cancelled after
     * its bytes left but before it is marked sent goes out again with the next channel send, which a
     * hub reads as a late [HubControl.Hello] and ignores.
     */
    fun preamble(): List<ByteArray> = emptyList()

    /**
     * The channel [swatch] names its far side's id for, and that id, or `null` for every other frame:
     * [ChannelFraming.presentedAs] for whichever channel it is, read by the mux itself so the word is
     * kept while no view of that channel is open.
     */
    fun presentedAs(swatch: Swatch): Pair<K, PeerId>? = null
}

/** A hub link's far side, [farSide] by its base id, presenting as [id] on one channel. */
internal data class Presented(val farSide: PeerId, val id: PeerId)

/**
 * The shared multiplexer core behind [MuxSeam] (byte-keyed) and [NamedMux] (name-keyed).
 *
 * Owns the single shared subscription on [delegate]'s [Seam.incoming] (satisfying the
 * single-collection contract), the idempotent channel map, and the per-view [ChannelView].
 * Framing is injected via [MuxFraming] so the two public muxers differ only in how they tag
 * frames — everything structural (sharing, locking, spooling, per-view close) lives here once.
 */
internal class MuxBase<K>(
    private val delegate: Seam,
    private val scope: CoroutineScope,
    private val framing: MuxFraming<K>,
) {
    private val lock = reentrantLock()
    private val channels = mutableMapOf<K, ChannelView>()

    /**
     * The id the far side last said it presents as on each channel, for the next view of that channel to
     * open with. The far side says it once per link, as it admits the link to the channel's room, and
     * cannot see a view close. So a view opened after another closed would otherwise never learn it
     * (#3046). Guarded by [lock], and holds only names in [channels].
     *
     * **Not cleared when the far side leaves a base that stays woven.** While it is gone a view opened
     * then lists nobody by the word, and drops it if another far side shows ([ChannelView.livePresented]).
     * If the same far side returns, a view opened next starts with its old word, right or wrong, until it
     * says the next one, which it does as it admits this end again. A hub link's base tears when its hub
     * goes, so there the word goes with the base.
     */
    private val heard = mutableMapOf<K, Presented>()

    /**
     * A single shared subscription on [delegate.incoming]. All channel views subscribe to this
     * rather than [delegate] directly, ensuring exactly one collection of the underlying seam.
     * For an upstream without fused buffer operators, shareIn uses the coroutines default
     * buffer capacity and SUSPEND overflow. A view blocked in spool.deliver can fill that
     * shared buffer and suspend this single upstream collector, stalling every channel.
     *
     * [hear] runs ahead of the share, so a word is in [heard] before any view can be handed it: a view
     * opened before the word was heard is subscribed in time to read it, and one opened after starts
     * with it. Declared after the state [hear] reads, because the collection can start at once.
     */
    private val sharedIncoming = delegate.incoming
        .onEach { hear(it) }
        .shareIn(scope = scope, started = SharingStarted.Eagerly, replay = 0)

    /** Lifecycle of the underlying [delegate] [Seam]. */
    val baseState: StateFlow<SeamState> get() = delegate.state

    /** The id every channel presents: the [delegate]'s own. */
    val selfId: PeerId get() = delegate.selfId

    /** The [delegate]'s live verdict, which every channel forwards. */
    val baseCapability: StateFlow<TransportCapability> get() = delegate.capability

    /**
     * Whether [MuxFraming.preamble] is on the base. Set only once every preamble frame is sent, under
     * [preambleLock], so a send that finds it unset waits for the one sending it rather than racing
     * past: a link carries the preamble ahead of every channel frame or not at all.
     */
    private val preambleSent = atomic(framing.preamble().isEmpty())
    private val preambleLock = Mutex()

    /** Put [MuxFraming.preamble] on the base if it is not there yet. Called before every channel send. */
    private suspend fun sendPreamble() {
        if (preambleSent.value) return
        preambleLock.withLock {
            if (preambleSent.value) return
            framing.preamble().forEach { delegate.broadcast(it) }
            preambleSent.value = true
        }
    }

    /**
     * Returns the [Seam] view for [key], creating it on first request. Idempotent and
     * thread-safe: concurrent calls are serialised by an internal reentrant lock.
     */
    fun channel(key: K): Seam =
        lock.withLock { channels.getOrPut(key) { ChannelView(key, framing.forKey(key), opening = null) } }

    /**
     * [channel], opening a fresh view in place of one that was closed while the base lives on (#4386).
     * A view torn with its base is returned as it is, since a fresh one would be born torn too.
     *
     * The closed view stays closed, and closing it again touches nothing the fresh one holds.
     */
    fun openChannel(key: K): Seam = lock.withLock {
        val held = channels[key]
        if (held != null && (held.state.value !is SeamState.Torn || delegate.state.value is SeamState.Torn)) {
            held
        } else {
            freshView(key)
        }
    }

    /**
     * A fresh view of [key], whatever view held it before. For a caller that knows the old view's holder
     * has closed it, which that view need not show yet: [openChannel] reads its state, and a close that
     * is still under way has not latched it (#3046).
     *
     * The caller answers for the old view being closed. One left open would go on filling a spool nobody
     * reads, and stall every channel.
     */
    fun renewedChannel(key: K): Seam = lock.withLock { freshView(key) }

    /** Open a view of [key] in place of any other, starting with the word [heard] for it. Caller holds [lock]. */
    private fun freshView(key: K): ChannelView =
        ChannelView(key, framing.forKey(key), opening = heard[key]).also { channels[key] = it }

    /**
     * Keep [swatch]'s word on who the far side presents as on a channel, if it is one. The rules are the
     * view's own ([ChannelView.present]): only the base's sole far side is heard, and naming its own id,
     * or this end's, is how it goes back to being listed as itself.
     */
    private fun hear(swatch: Swatch) {
        val (key, id) = framing.presentedAs(swatch) ?: return
        val farSide = delegate.peers.value.singleOrNull { it != delegate.selfId } ?: return
        if (swatch.sender != farSide) return
        lock.withLock {
            when {
                id == farSide || id == delegate.selfId -> heard.remove(key)
                key in channels -> heard[key] = Presented(farSide, id)
            }
        }
    }

    /**
     * [channel], for a session resumed from [previous], a mux over an earlier base (#4179). A view
     * created here opens with the word [previous]'s view of [key] would carry: the id its far side
     * last presented as there. The word is provisional. Its far side is the base peer that said it,
     * so it applies only while this base's sole far side has that id, and the far side's next word
     * replaces it. A view that already exists is returned as it is, as [channel] returns it.
     */
    fun resumedChannel(key: K, previous: MuxBase<K>): Seam {
        val opening = previous.carriedWord(key)
        return lock.withLock { channels.getOrPut(key) { ChannelView(key, framing.forKey(key), opening) } }
    }

    /** The word [key]'s view would carry onto a fresh base, or `null` with no such view or no word. */
    private fun carriedWord(key: K): Presented? = lock.withLock { channels[key] }?.carried()

    /** Closes the underlying [delegate] [Seam]. */
    suspend fun closeBase(reason: CloseReason): Unit = delegate.close(reason)

    /**
     * One logical session's view of the shared fabric.
     *
     * ## A view owns its own lifecycle; the base owns the base's (#2372, #949)
     *
     * [state] and [peers] used to be `get() = delegate.state` / `delegate.peers`, and that single
     * delegation was conflating **two** lifecycles. The base's must survive a per-channel close —
     * leaving one room cannot drop the socket every other room is riding, which is #949 and is not in
     * question. The **view's** is what the caller ends when it calls [close] on this seam, and it is
     * what every `Seam` consumer reads [state] to learn. Delegating both left a closed view reporting
     * the base's `Woven` forever, and advertising a roster of peers it would never deliver to again —
     * the lie [Seam.peers]' KDoc forbids, and a straight contradiction of the core
     * `SeamConformanceSuite.closeDrivesStateTornNormal`.
     *
     * So this view keeps its own [SeamStateGate] and its own roster, mirroring the base until one of
     * two things latches it terminal:
     *  - **its own [close]** — `Torn(reason)` here, base untouched and still `Woven` for its siblings;
     *  - **the base tearing** — `Torn` with the base's *own* reason, since a dead socket is a dead
     *    channel and a consumer waiting on this generation's death (every [MuxClientLoom] resume) must
     *    see it.
     *
     * Everything that is genuinely a property of the fabric rather than of this session —
     * [selfId], [plies], [capability], [maxPayloadBytes] — still reads through to the base.
     *
     * ## Consequence: a torn view refuses sends rather than swallowing them
     *
     * Publishing `Torn` subscribes this view to the rest of what `Torn` means. [Seam]'s contract is
     * explicit — *"Either call when `Torn`: throws [SeamTorn]"* — so [broadcast] and
     * [sendTo] now refuse instead of silently dropping. The old swallow was defensible only while the
     * view also claimed to be `Woven`: a seam that has told its holder it is torn owes that holder the
     * failure rather than the appearance of a delivery.
     *
     * ## Thread safety
     *
     * [torn], the [gate] and [_peers] are written only under [viewLock], so "collapse the roster, then
     * latch `Torn`" is one atomic step — the ordering [Seam.peers] requires, not merely the settled
     * value. The lock is a real mutual-exclusion primitive rather than dispatcher confinement, it is a
     * leaf (nothing suspends inside it, and the gate's own lock composes safely underneath), and
     * [torn] is what lets one critical section cover a write to two different flows.
     */
    private inner class ChannelView(
        /** This channel's key, used only to name its pumps in a coroutine dump (see [pumpIn]). */
        private val key: K,
        private val framing: ChannelFraming,
        /** The word this view opens with, carried from the view it replaces over an earlier base. */
        opening: Presented?,
    ) : Seam {

        /**
         * Per-view delivery spool. Frames are piped from [sharedIncoming] via a
         * background coroutine; closing the spool completes [incoming].
         * Reliable uses [DeliveryPolicy.DEFAULT_CAPACITY] frames and [Overflow.SUSPEND].
         * An unread view retains frames up to that bound, then backpressures the shared
         * collector; it does not drop frames or grow an unbounded per-view queue.
         */
        private val spool = Spool<Swatch>(DeliveryPolicy.Reliable)

        /** Guards [torn], [gate] and [_peers] together. See the class KDoc's thread-safety note. */
        private val viewLock = reentrantLock()

        /** Single-shot terminal marker. Mirrors [gate]'s latch, and additionally guards [_peers]. */
        private var torn = false

        private val gate = SeamStateGate(delegate.state.value)

        /**
         * Parent of this view's reader and pumps, cancelled when the view tears, so a closed view stops
         * reading the shared stream. Without it every view a name ever had would read on, which
         * [openChannel] would make one per sitting.
         */
        private val viewJob = Job(scope.coroutineContext[Job])
        private val viewScope = CoroutineScope(scope.coroutineContext + viewJob)

        /**
         * Who the base's one far side presents as on this channel ([ChannelFraming.presentedAs]).
         * Applied to [peers], to the sender of every frame [incoming] delivers, and to [sendTo]'s
         * target. Guarded by [viewLock], and read only through [livePresented]. `null` for good on
         * every channel but a hub link's, whose framing alone reads the word. A resumed view opens
         * with the word its predecessor carried ([resumedChannel]), and one opened after another
         * closed with the word [heard] for it.
         */
        private var presented: Presented? = opening?.takeUnless { it.id == delegate.selfId }

        /**
         * Whether [presented] is a carried word whose far side this base has not shown yet. A base
         * may publish its far side after it is woven, and a word dropped for that empty roster would
         * be gone before it could apply. Cleared once the base shows any far side, and by the far
         * side's own word. Guarded by [viewLock].
         */
        private var awaitingFarSide: Boolean = presented != null

        /**
         * The word a view over a fresh base opens with ([resumedChannel]): [presented], kept when its
         * far side merely leaves the base, as it does when the base tears, and dropped with it when
         * the base shows a different far side or a second one. Guarded by [viewLock].
         */
        private var carry: Presented? = presented

        /** Opens with the word applied, so a resumed view lists its far side as that id from the start. */
        private val _peers =
            MutableStateFlow(viewLock.withLock { presentedRoster(delegate.peers.value, livePresented()) })

        init {
            // Subscribe before channel() returns: a first send can receive an immediate reply.
            //
            // One collector reads both this channel's frames and the word on who its far side
            // presents as, so the word is applied before any frame the far side sent after it.
            viewScope.launch(start = CoroutineStart.UNDISPATCHED) {
                sharedIncoming.collect { swatch ->
                    val presentedAs = framing.presentedAs(swatch)
                    if (presentedAs != null) {
                        swatch.sender?.let { present(it, presentedAs) }
                    } else if (framing.belongsTo(swatch)) {
                        spool.deliver(relabel(framing.strip(swatch)))
                    }
                }
                spool.close()
            }
            // A view minted over an already-dead base is born torn: `gate` was constructed with the
            // base's value, which publishes `Torn` WITHOUT latching it, so the next mirrored update
            // would overwrite the terminal state. Latch it here, before the pumps can run.
            (delegate.state.value as? SeamState.Torn)?.let { tear(it.reason) }
            // Both pumps answer CONTINUE after tearing: once `torn` is latched every later mirror is a
            // no-op, so carrying on changes nothing a consumer can see.
            delegate.state.pumpIn(
                scope = viewScope,
                onFailure = { _, failure ->
                    tear(CloseReason.Error(failure))
                    PumpVerdict.CONTINUE
                },
                name = "mux-view-state[$key]",
            ) { next -> mirrorState(next) }
            delegate.peers.pumpIn(
                scope = viewScope,
                // A view that can no longer track the base's roster would go on advertising a stale
                // one — the same lie as a closed view's. Latch terminal instead.
                onFailure = { _, failure ->
                    tear(CloseReason.Error(failure))
                    PumpVerdict.CONTINUE
                },
                name = "mux-view-peers[$key]",
            ) { next -> mirrorPeers(next) }
        }

        /** Mirror one base lifecycle value. The base's own `Torn` tears this view, reason and all. */
        private fun mirrorState(next: SeamState) {
            if (next is SeamState.Torn) {
                tear(next.reason)
            } else {
                viewLock.withLock { if (!torn) gate.update(next) }
            }
        }

        /** Mirror the base's roster, but never resurrect one this view has already collapsed. */
        private fun mirrorPeers(next: Set<PeerId>) = viewLock.withLock {
            if (!torn) _peers.value = presentedRoster(next, livePresented())
        }

        /** [roster] with the far side listed as the id it presents as here, if it presents as one. */
        private fun presentedRoster(roster: Set<PeerId>, word: Presented?): Roster =
            Roster(delegate.selfId, if (word == null) roster else roster.mapTo(mutableSetOf()) { if (it == word.farSide) word.id else it })

        /**
         * The base's one far side, or `null` when it has none or several. A hub link has exactly one,
         * the hub, and a word is honoured only over such a base (#3954, ruling 3): over a mesh, any
         * peer could rename itself on a channel.
         */
        private fun soleFarSide(roster: Set<PeerId>): PeerId? =
            roster.singleOrNull { it != delegate.selfId }

        /**
         * [presented], or `null` once the base's roster no longer supports it, dropped for good then:
         * its far side has left, or the base has gained a second far side, which is how an id the
         * word named joining the base shows. A word is checked against the base as it stood when it
         * arrived, and a later roster can undo it, so every read checks it again. Caller holds
         * [viewLock].
         *
         * Read against the base's live roster rather than a value a pump carries, because the check
         * only ever drops the word, and the freshest roster drops it whenever an older one would.
         */
        private fun livePresented(): Presented? {
            val word = presented ?: return null
            val farSides = delegate.peers.value - delegate.selfId
            when {
                farSides.isEmpty() && awaitingFarSide -> Unit
                farSides.singleOrNull() == word.farSide -> awaitingFarSide = false
                else -> {
                    presented = null
                    // Its far side leaving is a tear's shape too, and the word a fresh base resumes
                    // with. Another far side showing is what drops it for good.
                    if (farSides.isNotEmpty()) carry = null
                }
            }
            return presented
        }

        /** [carry], for [resumedChannel]: the word a view over a fresh base opens with. */
        fun carried(): Presented? = viewLock.withLock { livePresented(); carry }

        /**
         * Take [basePeer]'s word that it presents as [id] on this channel, and re-mirror the roster.
         *
         * Honoured only from the base's sole far side; over a base with none or several it is
         * dropped. A word replaces whatever the far side presented as before. Naming its own id is how
         * it says it presents as itself again. A word naming this view's own id is refused, and the
         * far side is then listed under its own id: a peer may choose the id it presents, as it may
         * choose the id it dials as, but not take this end's. With one far side, no other id on the
         * base can be taken.
         */
        private fun present(basePeer: PeerId, id: PeerId) = viewLock.withLock {
            val roster = delegate.peers.value
            if (soleFarSide(roster) != basePeer) return@withLock
            presented = if (id == delegate.selfId || id == basePeer) null else Presented(basePeer, id)
            carry = presented
            awaitingFarSide = false
            if (!torn) _peers.value = presentedRoster(roster, presented)
        }

        /** [swatch], credited to the id its sender presents as on this channel. */
        private fun relabel(swatch: Swatch): Swatch {
            val sender = swatch.sender ?: return swatch
            val word = viewLock.withLock { livePresented() }?.takeIf { it.farSide == sender } ?: return swatch
            return swatch.copy(sender = word.id)
        }

        /** The base peer behind [peer], which is [peer] itself unless the far side presents as it. */
        private fun basePeerOf(peer: PeerId): PeerId = viewLock.withLock {
            livePresented()?.takeIf { it.id == peer }?.farSide ?: peer
        }

        /**
         * The single-shot terminal transition for this view — and only this view: the base is
         * deliberately untouched (#949).
         *
         * The roster collapse is inside the same critical section as the latch, so a consumer woken by
         * `Torn` can never read a roster that still names a peer this view will not deliver to.
         *
         * @return `true` for the one winning caller.
         */
        private fun tear(reason: CloseReason): Boolean {
            val won = viewLock.withLock {
                if (torn) return@withLock false
                torn = true
                _peers.value = Roster(delegate.selfId)
                gate.tear(reason)
                true
            }
            if (won) {
                spool.close()
                viewJob.cancel()
            }
            return won
        }

        override val selfId: PeerId get() = delegate.selfId
        override val peers: StateFlow<Roster> = _peers.asStateFlow()
        override val state: StateFlow<SeamState> = gate.state

        /**
         * The base seam's per-ply breakdown, verbatim (#2393).
         *
         * A pass-through, not a derivation: the plies of the base **are** the transport paths
         * carrying this channel. Multiplexing changes how many logical sessions share a link, not
         * how many links there are — it neither adds nor removes a path — so unlike
         * [maxPayloadBytes] there is nothing here to hold back.
         *
         * Inheriting [Seam]'s default was silent information loss. That default synthesises
         * `{ PlyId.Sole: state }`, so over a multi-ply
         * [us.tractat.kuilt.core.composite.CompositeSeam] a channel view reported a *single* rolled-up
         * entry and a holder could not tell a 3-ply composite from a single-ply fabric. Nothing red
         * on it, because the [Seam.plies] invariant — `state` equals the rollup of `plies.values` —
         * holds **trivially** for a one-entry map whose value *is* `state`; the same shape as the
         * capability defect above (#1546).
         *
         * Delegated by reference, so the breakdown stays live across ply churn under the base rather
         * than freezing at whatever was attached when this view was created.
         */
        override val plies: StateFlow<Map<PlyId, SeamState>> get() = delegate.plies

        /**
         * The base seam's live verdict, verbatim — the per-session counterpart to
         * [MuxClientLoom.capability], which forwards the same way on the pre-connect surface.
         *
         * Multiplexing changes how many logical sessions share a link, not which medium carries it
         * nor whether that medium is usable right now — so the base's capability *is* this view's
         * capability, in both halves. An [FabricAvailability.Unknown] of this view's own
         * would discard a verdict already established one layer down, so a channel over a fabric
         * with a real OS path observer says "cannot tell" while the fabric underneath is answering
         * confidently — including when that answer is [FabricAvailability.Unavailable], which that
         * would turn into silence. The [TransportCapability.roles] half matters just as much: a
         * muxed ply that says `emptySet()` under-reports what a `CompositeSeam` role rollup can do
         * (#1546).
         *
         * Reactive by delegation rather than by snapshot — the base's own [StateFlow] is handed
         * through, so a path change after this view was created is seen by the view's holders.
         */
        override val capability: StateFlow<TransportCapability> get() = delegate.capability

        /**
         * The base's budget less this channel's own header (#2058).
         *
         * Every send from this view is wrapped by [ChannelFraming.wrap] before it reaches the base,
         * so those bytes come out of the caller's allowance rather than being added to the wire.
         * Leaving [Seam]'s `null` in place was safe but lossy — it discarded a bound the fabric
         * underneath does know, and a consumer holding a channel view got no guidance where guidance
         * existed.
         *
         * `null` stays `null`: a base that names no ceiling has told this view nothing, and
         * inventing a number from it would turn "unknown" into a promise. Floored at zero, so a base
         * tighter than this channel's header publishes `0` — nothing fits, which is a legitimate
         * budget — rather than a negative one.
         *
         * Read through per call rather than captured: the base's number moves (a mesh reports the
         * minimum across its live links), so a snapshot taken when the view was created would hand
         * out a bound the fabric has since dropped below.
         */
        override val maxPayloadBytes: Int?
            get() = delegate.maxPayloadBytes?.let { (it - framing.overheadBytes).coerceAtLeast(0) }

        override val incoming: Flow<Swatch> = spool.incoming

        /**
         * The [SeamState.Torn] check comes first, as [Seam] requires it to everywhere: the tear is a
         * fact about *this* seam, and a caller told `PeerNotConnected` (or told nothing at all) would
         * reasonably retry against a channel that can no longer carry anything.
         *
         * The self-send refusal deliberately stays the base's: [selfId] reads through, so the base
         * holds the check against the very id this view publishes.
         */
        private fun checkLive() {
            if (state.value is SeamState.Torn) {
                throw SeamTorn(
                    "this channel view is closed — its own close() latched Torn. The base seam may well " +
                        "still be live for its other channels (per-channel close), but this view cannot " +
                        "deliver: open a fresh channel rather than sending on a closed one.",
                )
            }
        }

        /**
         * Latch the base's `Torn` here without waiting for the state pump, so a view never hands its
         * caller the base's refusal while still reading `Woven`.
         *
         * A pump only mirrors the base once it is next scheduled. Until then a send passes [checkLive]
         * and the base refuses it. [SeamTorn] says that it is a tear, but a base outside kuilt may still throw
         * a plain [IllegalStateException]. Then `SeamRaftTransport` goes by [state], and the wrong answer
         * fails its whole node (#3022). A `finally` rather than a `catch`, because nothing about the
         * outcome changes this: if the base has torn, this view has too.
         */
        private fun latchIfBaseTorn() {
            (delegate.state.value as? SeamState.Torn)?.let { tear(it.reason) }
        }

        override suspend fun broadcast(payload: ByteArray) {
            checkLive()
            try {
                sendPreamble()
                delegate.broadcast(framing.wrap(payload))
            } finally {
                latchIfBaseTorn()
            }
        }

        override suspend fun sendTo(peer: PeerId, payload: ByteArray) {
            checkLive()
            try {
                sendPreamble()
                delegate.sendTo(basePeerOf(peer), framing.wrap(payload))
            } catch (tooLarge: PayloadTooLarge) {
                throw tooLarge.lessFraming(framing.overheadBytes)
            } finally {
                latchIfBaseTorn()
            }
        }

        // The link under every channel is one, so what comes on another channel counts here too.
        override fun arrivedFrom(peer: PeerId): Long? = if (peer in peers.value) delegate.arrivedFrom(basePeerOf(peer)) else null

        /** The base's answer, for everything sent on the base: this view has no queue of its own. */
        override suspend fun flush(timeout: Duration): FlushOutcome = flushBelow(timeout) { delegate.flush(Duration.INFINITE) }

        /**
         * Closes **this view** — its [incoming] completes, its [state] latches `Torn(reason)` and its
         * [peers] collapses to `{ selfId }`. The base [Seam] is untouched and stays live for every
         * other channel; only [closeBase] (or closing the delegate directly) ends that (#949).
         *
         * Idempotent: a second call is a no-op and does **not** rewrite the terminal reason.
         */
        override suspend fun close(reason: CloseReason) {
            tear(reason)
        }
    }
}
