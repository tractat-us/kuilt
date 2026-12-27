package us.tractat.kuilt.webrtc.internal

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.core.CloseReason
import us.tractat.kuilt.core.FabricAvailability
import us.tractat.kuilt.core.FlushOutcome
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.PeerNotConnected
import us.tractat.kuilt.core.Reach
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.Swatch
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.core.fabric.Claim
import us.tractat.kuilt.core.fabric.LinkFeatures
import us.tractat.kuilt.webrtc.UNOBSERVED_ICE_AVAILABILITY
import us.tractat.kuilt.webrtc.WEBRTC_ROLES
import us.tractat.kuilt.webrtc.toAvailability
import kotlin.time.Duration

private val log = KotlinLogging.logger("us.tractat.kuilt.webrtc.internal.WebRTCPeerLink")

/**
 * [Seam] implementation backed by an open [RtcPeerConnectionFacade] data channel.
 *
 * Stamp each incoming frame with [remoteId] as the sender and
 * a monotonically increasing sequence number. The data channel is point-to-point,
 * so [broadcast] and [sendTo] are equivalent.
 *
 * [userFrames] is the post-ID-exchange byte flow — frames after the peer-identity
 * handshake frame. The factory performs the ID exchange and passes the remaining
 * frames here. Defaults to [facade.incomingBytes] for tests that construct
 * [WebRTCPeerLink] directly.
 *
 * [remoteId] is the remote peer's [PeerId], which its first frame brings. Until then the seam is
 * [SeamState.Weaving] and lists nobody, because [Seam.peers] may name only a peer that [sendTo] can reach.
 * The channel itself is open from the start, so a [broadcast] made before that is still carried.
 *
 * @param idTimeout how long the far end has to say who it is, from construction. After that the seam closes as
 *   [CloseReason.Unreachable]. No bound unless the factory gives one.
 * @param dispatcher Dispatcher for the internal [CoroutineScope]. Production default is
 *   [Dispatchers.Default]; tests inject [kotlinx.coroutines.test.UnconfinedTestDispatcher].
 */
internal class WebRTCPeerLink(
    override val selfId: PeerId,
    private val remoteId: Deferred<PeerId>,
    private val facade: RtcPeerConnectionFacade,
    private val userFrames: Flow<ByteArray> = facade.incomingBytes,
    private val idTimeout: Duration = Duration.INFINITE,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
) : Seam {
    internal val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val sequenceCounter = SequenceCounter()
    private val _peers = MutableStateFlow(setOf(selfId))

    override val peers: StateFlow<Set<PeerId>> get() = _peers

    // Woven once the remote is known.
    // ALLOW-bareSeamState: a single-threaded target (wasmJs). [tear]'s read of `_state` and its write
    // are synchronous with no suspension point between them, so nothing can interleave — see that
    // function's KDoc, which argues the case and says not to copy the shape to a multithreaded fabric.
    private val _state = MutableStateFlow<SeamState>(SeamState.Weaving)
    override val state: StateFlow<SeamState> get() = _state

    // Live capability (#1544): the ROLES are constant (a WebRTC data channel does not stop being
    // one when ICE drops — see [WEBRTC_ROLES]) and the AVAILABILITY is driven by the facade's ICE
    // observer, whose browser binding is `BrowserRtcFacade`'s `oniceconnectionstatechange` handler.
    //
    // The availability is ONLY ever set from an observed ICE reading (#1712): it starts at
    // [UNOBSERVED_ICE_AVAILABILITY] and there is no static value anywhere for it to fall back on,
    // by construction — [WEBRTC_ROLES] carries roles only, and the loom's own
    // `capability()` answers the *platform-support* question rather than a live one.
    //
    // A MutableStateFlow so the write from the single [iceConnectionStateLoop] collector is
    // thread-safe under any dispatcher.
    private val _capability = MutableStateFlow(unobservedCapability)
    override val capability: StateFlow<TransportCapability> = _capability.asStateFlow()

    override val incoming: Flow<Swatch> = channelFlow {
        val frames = launch {
            userFrames.collect { bytes ->
                send(Swatch(payload = bytes, sender = remoteId.await(), sequence = sequenceCounter.next()))
            }
        }
        _state.first { it is SeamState.Torn }
        frames.cancel()
    }

    private var closed = false

    init {
        log.debug { "Seam created self=$selfId" }
        // UNDISPATCHED, so an id that is known already is listed before construction returns. The roster goes first:
        // whoever sees Woven sees the peer. Guarded on state, so that a tear which came first stays.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val resolved = withTimeoutOrNull(idTimeout) { remoteId.await() }
            if (resolved == null) {
                log.warn { "Seam closing self=$selfId: the far end did not say who it is within $idTimeout" }
                close(CloseReason.Unreachable)
                return@launch
            }
            if (_state.value is SeamState.Torn) return@launch
            _peers.value = setOf(selfId, resolved)
            _state.value = SeamState.Woven
            log.debug { "Seam woven self=$selfId remote=$resolved" }
        }
        // Shrink the peer set when the remote closes the channel.
        scope.launch {
            facade.awaitDataChannelClose()
            log.debug { "Seam data channel closed by remote self=$selfId peers=${_peers.value}" }
            tear(CloseReason.RemoteRequested)
        }
        // UNDISPATCHED, and specifically for a StateFlow reason: subscribing synchronously means
        // the observer's CURRENT value is folded in before construction returns, so a seam woven
        // onto a connection that is already up never transiently publishes the unobserved floor.
        scope.launch(start = CoroutineStart.UNDISPATCHED) { iceConnectionStateLoop() }
    }

    /**
     * Fold the connection's live [RtcPeerConnectionFacade.iceConnectionState] into [capability].
     *
     * A `null` reading means "nothing observed" — the binding wired no observer, or the browser
     * reported a state outside the W3C vocabulary — so we publish [unobservedCapability]: the
     * fabric's roles with an honest [us.tractat.kuilt.core.FabricAvailability.Unknown], never a
     * guessed verdict (#1712). A non-null reading supplies the availability via
     * [toAvailability]; the roles are unchanged either way, because ICE failing does not make this
     * a different kind of transport.
     *
     * The write goes to the seam-owned [_capability], so this single collector is the sole writer
     * and no lock is needed. Terminates with [scope] on close — this loop holds no state to unwind.
     */
    private suspend fun iceConnectionStateLoop() {
        facade.iceConnectionState.collect { ice ->
            _capability.value =
                if (ice == null) {
                    unobservedCapability
                } else {
                    webRtcCapability(ice.toAvailability())
                }
        }
    }

    /**
     * The capability of a seam with **no live ICE reading**: the fabric's roles, but an honest
     * `Unknown` availability. See [UNOBSERVED_ICE_AVAILABILITY] for why this cannot fall back on
     * anything stronger.
     */
    private val unobservedCapability: TransportCapability
        get() = webRtcCapability(UNOBSERVED_ICE_AVAILABILITY)

    private val closedMessage get() = "WebRTC seam for $selfId is Torn"

    /**
     * Best-effort. The channel has one far end, so the frame goes to it even before its id is known.
     * Use [sendTo] for addressed delivery that throws [PeerNotConnected] on a missing peer.
     *
     * Throws [IllegalStateException] on a [SeamState.Torn] seam, matching every other fabric.
     */
    override suspend fun broadcast(payload: ByteArray) {
        check(_state.value !is SeamState.Torn) { closedMessage }
        facade.sendBytes(payload)
    }

    override suspend fun sendTo(
        peer: PeerId,
        payload: ByteArray,
    ) {
        check(_state.value !is SeamState.Torn) { closedMessage }
        // The channel has one far end, and `facade.sendBytes` has exactly one addressee,
        // so without this a self-send went down the data channel to the REMOTE and was reported as
        // success — a misdelivery, not merely a permissive no-op (#2428).
        require(peer != selfId) { "Cannot send to self — use broadcast if you intend to loop back" }
        // An id read out of band can be here before the far end's own frame. The wait ends with the seam, too.
        _state.first { it !is SeamState.Weaving }
        check(_state.value !is SeamState.Torn) { closedMessage }
        if (peer !in _peers.value) throw PeerNotConnected(peer)
        facade.sendBytes(payload)
    }

    /**
     * Latch [SeamState.Torn], collapsing the roster to `{ selfId }` **first**.
     *
     * The order is the obligation, not an implementation detail (#1816 / #1853): a torn fabric can
     * reach nobody, and a decorator folding this seam ([us.tractat.kuilt.core.composite.CompositeSeam])
     * reads whatever is left in [peers] as still-reachable until the member is detached — so the
     * remotes must be gone by the instant [state] latches Torn, not one write later.
     *
     * **Both** tear paths go through here: the remote data-channel close and the local [close].
     * Only the remote one used to collapse, so a locally-closed link advertised its pre-close
     * roster forever (#1853).
     *
     * **Single-shot: the first tear's [CloseReason] wins** (#2427). [SeamState.Torn] is documented
     * terminal, and the reason is what a consumer branches on to tell "we shut this down" from
     * "the peer vanished" — the reconnect decision. Both directions of overwrite were reachable
     * before this guard, and the two callers cannot fix it between them: [close] guards on its own
     * `closed` flag, which the remote path never sets, and the remote path fires *inside*
     * `facade.close()` (`dataChannel.close()` → `onclose` → the deferred this seam's `init` is
     * parked on) — that is, before `close`'s `finally { scope.cancel() }` can shut the window.
     * The guard has to live here, on the one write both paths share.
     *
     * **This is a check-then-act, and its soundness is a property of the TARGET, not of this code.**
     * `wasmJsMain` is single-threaded, and the two writes below are synchronous with no suspension
     * point between them, so nothing can interleave between the read of [_state] and the write to
     * it. **Do not copy this shape to a multithreaded fabric** — there it needs a lock or a CAS.
     * `:kuilt-core`'s `SeamStateGate` is the lock-guarded equivalent `TieredSeam` and `CompositeSeam`
     * use, and it is `public` since #1803 precisely so a fabric outside that module can reach for it
     * instead of hand-rolling one (#1879 is the same shape on a target where it *is* a live bug).
     * This site stays as it is on purpose: the gate's own KDoc names a single-threaded target as one
     * of the two shapes that do not need it, so migrating here would add a lock to buy nothing.
     */
    private fun tear(reason: CloseReason) {
        if (_state.value is SeamState.Torn) return
        _peers.value = setOf(selfId)
        _state.value = SeamState.Torn(reason)
    }

    override suspend fun close(reason: CloseReason) {
        if (closed) return
        closed = true
        log.debug { "Seam closing self=$selfId peers=${_peers.value} reason=$reason" }
        tear(reason)
        try {
            facade.close()
        } finally {
            scope.cancel()
        }
    }

    // The data channel is given the frame and is not asked when it has gone.
    override suspend fun flush(timeout: Duration): FlushOutcome = FlushOutcome.Unsupported
}

private class SequenceCounter {
    private var next: Long = 0L

    fun next(): Long = next++
}

/** What the loom and every seam of this fabric say. */
internal fun webRtcCapability(availability: FabricAvailability): TransportCapability = TransportCapability(
    roles = WEBRTC_ROLES,
    availability = availability,
    // A data channel always runs over DTLS.
    encrypted = Claim.Yes,
    confirmsFlush = Claim.No("this seam does not ask the data channel what it still holds"),
    watchesPath = Claim.Yes,
    reach = Reach.DIRECT,
    features = LinkFeatures.none("this fabric does not open its links with the shared layer (#4572)"),
)
