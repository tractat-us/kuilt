package us.tractat.kuilt.nearby

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.reentrantLock
import us.tractat.kuilt.core.FlushOutcome
import kotlin.time.Duration
import kotlinx.atomicfu.locks.withLock as withReentrantLock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import us.tractat.kuilt.core.CloseReason
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.FabricAvailability
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.PeerIdentityRegistry
import us.tractat.kuilt.core.PeerNotConnected
import us.tractat.kuilt.core.PumpFailure
import us.tractat.kuilt.core.PumpVerdict
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.SeamTorn
import us.tractat.kuilt.core.Spool
import us.tractat.kuilt.core.Swatch
import us.tractat.kuilt.core.TransportCapability
import us.tractat.kuilt.core.TransportRole
import us.tractat.kuilt.core.fabric.Claim
import us.tractat.kuilt.core.pumpIn

private val log = KotlinLogging.logger("us.tractat.kuilt.nearby.NearbySeam")

/**
 * [Seam] implementation backed by a Nearby Connections link.
 *
 * Receives data via [NearbyApi.payloadReceived], reassembles chunks with
 * per-endpoint [ChunkCodec.Reassembler]s, stamps each complete [Swatch] with
 * the remote's stable [PeerId] (exchanged during the connect handshake) and a
 * per-endpoint monotonic sequence number, then pushes it to [incoming].
 *
 * [broadcast] and [sendTo] chunk-encode the payload and call
 * [NearbyApi.sendBytesPayload] for each chunk.
 *
 * @param selfId              This peer's stable identity.
 * @param endpointPeers       Mutable map from Nearby endpointId → remote [PeerId]. Empty until
 *                            [NearbyLoom] hands this seam its one completed handshake through
 *                            [admitEndpoint]: a host takes one joiner and a joiner dials one host,
 *                            so it never holds more than one entry.
 * @param endpointPeersMutex  The single [Mutex] that guards [endpointPeers]. Created once
 *                            by [NearbyLoom] and passed here so both sides serialise every
 *                            read and write on the same lock instance.
 * @param registry            The weave's peer-identity authority (#1821), keyed by endpoint ID and
 *                            shared with the [ConnectStateMachine] that admitted each id. It is what
 *                            makes an eviction identity-scoped: [disconnectLoop] evicts a peer from
 *                            [weavePeers] only when the departing endpoint is the one that actually
 *                            holds that id, so a departure can never take a different endpoint's peer
 *                            with it. [endpointPeers] stays as the derived reassembly/send index and
 *                            is only ever written where the registry has already said yes.
 * @param api                 The [NearbyApi] instance.
 * @param weavePeers          The roster of **this weave** — a [MutableStateFlow] created per
 *                            `weave` by [NearbyLoom] and seeded with [selfId], written by the
 *                            handshake as remotes join and by [disconnectLoop] as they leave.
 *                            Scoped to one weave rather than to the loom (#1878): a loom-wide flow
 *                            is never pruned of a finished weave's ids — [close] cannot write it
 *                            (that write was the #1850 cross-peer edit) and [disconnectLoop], the
 *                            only eviction, is cancelled by the very tear that would need it — so
 *                            the residue seeded the *next* weave, whose fresh seam then reported a
 *                            phantom roster and false-latched [SeamState.Woven] with zero
 *                            connections. Per-weave also makes the #1850 hazard unrepresentable
 *                            rather than merely avoided: there is no sibling seam on the other end
 *                            of this flow to edit. [peers] remains a per-seam *mirror* of it, so
 *                            the tear-time collapse stays local (see [collapseRoster]).
 * @param scope               Coroutine scope for the receive loop; cancelled on [close].
 * @param maxChunkPayload     Per-chunk payload cap forwarded to [ChunkCodec].
 * @param msgIdCounter        Shared monotonic counter for message IDs (use one per seam).
 * @param policy              Delivery policy for the inbound [Spool]. Defaults to
 *                            [DeliveryPolicy.Reliable] (bounded, backpressured).
 * @param staticRoles         The roles this seam holds no matter what the radios are doing
 *                            ([NearbyLoom.NEARBY_BASE_ROLES]). The live MEDIUM roles are folded on
 *                            top per reading from [NearbyApi.radioState] — see [radioStateLoop].
 *                            Deliberately carries **no** availability: a role set answers a
 *                            platform-support question, and reusing it as a live verdict is the
 *                            #1712 defect.
 * @param advertiserRetired   Completes once this seam's advertising has stopped — see [close]. Only a
 *                            hosting seam has any; the default is already complete.
 */
internal class NearbySeam(
    override val selfId: PeerId,
    private val endpointPeers: MutableMap<String, PeerId>,
    private val endpointPeersMutex: Mutex,
    private val registry: PeerIdentityRegistry<String>,
    private val api: NearbyApi,
    private val weavePeers: MutableStateFlow<Set<PeerId>>,
    private val scope: CoroutineScope,
    private val maxChunkPayload: Int = ChunkCodec.MAX_CHUNK_PAYLOAD,
    private val msgIdCounter: MsgIdCounter,
    private val policy: DeliveryPolicy = DeliveryPolicy.Reliable,
    private val staticRoles: Set<TransportRole> = NearbyLoom.NEARBY_BASE_ROLES,
    private val advertiserRetired: Job = NO_ADVERTISER,
) : Seam {

    // Guards the _peers write (roster mirror) against the tear-time collapse, with the collapse
    // marker folded into the same critical section so a post-collapse mirror emission cannot
    // resurrect the roster.
    private val peersLock = reentrantLock()

    // Set by [collapseRoster], read by the mirror — both under [peersLock], never apart. NOT a
    // second lifecycle latch ([closed] is still the single-shot tear gate). It exists because the
    // collapse must be published BEFORE `Torn` becomes observable ([Seam.peers]), so the mirror can
    // no longer key its guard on `state`: in the window between the collapse and the latch this seam
    // is not yet Torn, and a mirror emission landing there would republish the roster. Guarding on a
    // marker set in the same critical section as the collapse makes that window unrepresentable
    // rather than narrow — check-and-write are one atomic step.
    private var collapsed = false

    // This seam's OWN view of the weave roster. NOT [weavePeers] itself: the collapse must be a
    // local edit, so that publishing a tear can never rewrite a roster anyone else reads — the shape
    // of the #1850 bug, in which `close()` dropped `selfId` from the counterparty's view. Since
    // #1878 the flow is per-weave, so there is no sibling reader left to damage; the mirror stays
    // because the collapse is still this seam's own terminal state, not a fact about the weave.
    // Mirrored from [weavePeers] until the collapse, then frozen at { selfId }.
    //
    // `+ selfId` is unconditional because [Seam.peers] is: "always including this peer's own id".
    // [NearbyLoom] seeds [weavePeers] with this seam's id before construction, but a departure
    // handler can still drop an id from the flow, and no such write may be observable as a roster
    // this seam has evicted itself from.
    private val _peers = MutableStateFlow(weavePeers.value + selfId)
    override val peers: StateFlow<Set<PeerId>> = _peers.asStateFlow()

    // Starts Weaving; transitions to Woven when the first remote peer joins.
    // ALLOW-bareSeamState: the promotion is an `update {}` CAS whose lambda re-reads `closed` as well
    // as the state (#1879), so a tear landing in the window fails the CAS and the retry drops the
    // promotion. The flow is itself the mutual exclusion; a gate's lock would be a second one.
    private val _state = MutableStateFlow<SeamState>(SeamState.Weaving)
    override val state: StateFlow<SeamState> = _state.asStateFlow()

    // Live capability (#1543): ROLES seeded from [staticRoles] and thereafter driven by the injected
    // radio observer ([NearbyApi.radioState]). The observer moves [TransportCapability.availability]
    // as Bluetooth/Wi-Fi are toggled or the Play services runtime goes away, AND folds the live media
    // into the ROLES — an on Bluetooth radio adds [TransportRole.Bluetooth], an on Wi-Fi radio adds
    // [TransportRole.WifiDirect], atop the fabric's base Data role. A MutableStateFlow so the write
    // from the single [radioStateLoop] collector is thread-safe (CAS) under any dispatcher.
    //
    // AVAILABILITY starts at [unobservedCapability]'s Unknown and is ONLY ever set from an observed
    // radio reading (#1712): nothing here can report a verdict the observer has not supplied.
    // [staticRoles] carries no availability to fall back on, by construction.
    private val _capability = MutableStateFlow(unobservedCapability)
    override val capability: StateFlow<TransportCapability> = _capability.asStateFlow()

    private val spool = Spool<Swatch>(policy)
    override val incoming: Flow<Swatch> = spool.incoming

    // A single atomic flag, read/written across the receive, disconnect, send and close paths.
    private val closed = atomic(false)

    // Per-endpoint reassemblers and sequence counters — keyed by endpointId.
    // Accessed only within endpointPeersMutex, so no separate guard needed.
    private val reassemblers = mutableMapOf<String, ChunkCodec.Reassembler>()
    private val sequences = mutableMapOf<String, Long>()

    // What the endpoint now shaking hands with this weave has sent, kept until it is a peer (#3072).
    // Its own lock, because [handshakeStarted] is called where nothing may suspend.
    private val earlyLock = reentrantLock()
    private var early: EarlyPayloads? = null

    // Held from taking payloads to delivering their frames, so that two takers cannot swap the order.
    private val deliveryMutex = Mutex()

    // UNDISPATCHED so both loops subscribe to their event flows synchronously at
    // construction — before any handshake/data events can be emitted.
    private val receiveJob: Job = receiveLoop()
    private val disconnectJob: Job = disconnectLoop()

    // UNDISPATCHED for the same reason, plus one specific to a StateFlow: subscribing synchronously
    // means the observer's CURRENT value is folded in before construction returns, so a seam woven
    // onto an already-reporting binding never transiently publishes the unobserved floor.
    private val radioStateJob: Job = scope.launch(start = CoroutineStart.UNDISPATCHED) { radioStateLoop() }

    // Mirror the loom-wide roster into this seam's own [_peers], and transition Weaving → Woven when
    // the first remote peer appears. UNDISPATCHED so the mirror is subscribed (and StateFlow's
    // current value already applied) before construction returns.
    private val rosterWatcher: Job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
        weavePeers.collect { session ->
            peersLock.withReentrantLock { if (!collapsed) _peers.value = session + selfId }
            promoteWovenIfAnyRemoteIn(session)
        }
    }

    /**
     * Pump this radio stream for the seam's life, and tear the seam if either half of the pump fails
     * (#3072). Without its payloads a seam is deaf, and without its disconnects it never learns that
     * its peer has gone, so neither may go on looking `Woven`.
     *
     * The tear runs in a coroutine of its own, because [close] suspends, and shielded, because [close]
     * cancels [scope] before it takes the radio links down.
     */
    private fun <T> Flow<T>.pumpOrTear(stream: String, body: suspend (T) -> Unit): Job =
        pumpIn(
            scope = scope,
            onFailure = { half, failure ->
                log.error(failure) { "nearby.seam.stream-failed stream=$stream half=$half self=${selfId.value} — tearing the seam" }
                val reason = if (half == PumpFailure.UPSTREAM) NearbyEventStreamLostException(stream, failure) else failure
                scope.launch { withContext(NonCancellable) { closeBestEffort(CloseReason.Error(reason)) } }
                PumpVerdict.STOP
            },
            name = "nearby-seam-$stream[${selfId.value}]",
            start = CoroutineStart.UNDISPATCHED,
            body = body,
        )

    /** Runs only inside a shield, so any cancellation here is one the radio minted. */
    private suspend fun closeBestEffort(reason: CloseReason) {
        try {
            close(reason)
        } catch (failure: Throwable) {
            log.debug { "nearby.seam.close-failed self=${selfId.value} failure=$failure" }
        }
    }

    /**
     * Move `Weaving → Woven` if [session] carries anybody but this peer. A no-op from any other
     * state, so it can never revive a seam.
     *
     * **`update`, NOT `if (_state.value is Weaving) _state.value = Woven` (#1879).** The promotion is
     * a read-modify-write, and spelled as a check-then-act it can lose a terminal write: [latchTorn]
     * publishes `Torn` with a plain set, and *cancelling the caller does not stop a promotion already
     * in flight* — cancellation is cooperative and there is no suspension point between the read and
     * the write, so a cancelled-but-not-yet-suspended pump still completes it. The `Woven` would then
     * stand forever over a seam whose spool is closed and whose roster has collapsed, with the
     * watcher gone and no later emission able to correct it, and every consumer waiting on
     * `state.first { it is Torn }` would hang.
     *
     * [MutableStateFlow] is itself the mutual exclusion here, so this needs no lock: `update` retries
     * via `compareAndSet`, so a tear landing inside the window fails the CAS, and the retry re-reads
     * `Torn` and drops the promotion on the `is Weaving` guard. The retry terminates because `Torn`
     * is terminal — nothing ever writes the state back to `Weaving`.
     *
     * **[closed] is read inside the lambda, not just [SeamState.Weaving].** The `is Weaving` guard
     * alone leaves a narrower but real window *inside* [latchTorn]: it CASes [closed] and then
     * *blocks* on [peersLock] in [collapseRoster] before publishing `Torn`, so a promotion running in
     * that gap sees a state that is still `Weaving` and publishes `Woven` while `closed == true`. The
     * terminal `Torn` still lands immediately after — the seam does not wedge — but a consumer woken
     * by `state.first { it is Woven }` would call [broadcast] on a closed seam and get the
     * [checkNotClosed] `SeamTorn`. Keying on the latch as well as the value makes the
     * "never revive a seam" promise true of the *decision* to tear, not merely of the published
     * state, and costs one volatile read. `closed` only ever moves `false → true`, so re-reading it
     * on each CAS retry is monotonic.
     */
    private fun promoteWovenIfAnyRemoteIn(session: Set<PeerId>) {
        _state.update { current ->
            if (!closed.value && current is SeamState.Weaving && session.any { it != selfId }) {
                SeamState.Woven
            } else {
                current
            }
        }
    }

    /**
     * Record a remote the handshake has just admitted — the roster write and this seam's [peers]
     * mirror as **one** step.
     *
     * [rosterWatcher] would reach the same value on its own, but only after a dispatch, and
     * [NearbyLoom.joinSession] returns as soon as the handshake completes: `join` promises a seam
     * that already reflects the connection it just made, so the mirror cannot be left owing a turn.
     * Before #1878 that held by accident — the host wrote the loom-wide flow *before* the joiner's
     * seam was constructed, so the value was folded in by the constructor and no dispatch was
     * needed. A per-weave roster necessarily learns its remote after construction, which is what
     * turns an accident into an obligation worth naming.
     *
     * **The roster mirror write** — and only that write — is guarded by [peersLock] and [collapsed],
     * exactly as [rosterWatcher]'s is, so an admit racing a tear cannot resurrect a collapsed roster
     * (#1816). The other two steps are deliberately outside that critical section: the [weavePeers]
     * write is a separate flow with its own atomicity, and [promoteWovenIfAnyRemoteIn] carries its
     * own latch check, so holding [peersLock] across either would buy nothing and would widen a lock
     * across a `StateFlow` write that can resume consumer code inline.
     *
     * **Callers hold [endpointPeersMutex] across this, which is load-bearing.** [disconnectLoop]
     * makes its last-endpoint tear decision (`endpointPeers.isEmpty() && _state.value is Woven`)
     * under that same mutex, so the promotion published here cannot interleave with it: the
     * "the last endpoint leaves while a promotion is in flight, and the seam is left `Woven` with no
     * endpoints and no tear" ordering is unrepresentable rather than merely unlikely. That is why
     * [admitEndpoint] is the only caller, and why this is private.
     */
    private fun admitRemote(peer: PeerId) {
        weavePeers.update { it + peer }
        peersLock.withReentrantLock { if (!collapsed) _peers.update { it + peer } }
        promoteWovenIfAnyRemoteIn(setOf(peer))
    }

    /**
     * Take a completed handshake's [link] onto this seam, or say why not. Unless the answer is
     * [Admission.Admitted], the link is still the caller's to release.
     *
     * The [closed] read and the map write share [endpointPeersMutex] with [close]'s read of the
     * endpoints it will disconnect, so the two cannot miss each other: a link admitted before the tear
     * is in that read and [close] disconnects it, and a tear first means this refuses and the caller
     * does. A handshake that finishes as the seam closes therefore cannot leave a radio link up with
     * nothing on this side ever to take it down.
     */
    internal suspend fun admitEndpoint(link: ConnectedLink): Admission =
        endpointPeersMutex.withLock {
            if (closed.value) return@withLock Admission.SeamClosed
            refusalOf(link.endpointId)?.let { reason ->
                // The handshake bound the id, and no later attempt could announce it while it is held.
                registry.unbind(link.remotePeerId, link.endpointId)
                return@withLock Admission.Refused(reason)
            }
            endpointPeers[link.endpointId] = link.remotePeerId
            // The joiner records the host from its OWN completed handshake. It used to learn the
            // host's id by reading the loom-wide flow the host had written — which worked only
            // because the fake harness puts both ends in one process, and is the coupling #1878
            // removes. `admitRemote` rather than a bare flow write because `join` returns right
            // after this: the seam it hands back must already carry the peer and already be Woven,
            // and a flow write alone leaves both owing a dispatch.
            admitRemote(link.remotePeerId)
            // Not inline: a full spool suspends, and nobody can read it before `join` has returned.
            // Through the pump's guard, so a frame the policy refuses tears the seam here as it does there.
            flowOf(link.endpointId).pumpOrTear("early-payload") { deliverFrom(it) }
            Admission.Admitted
        }

    private fun refusalOf(endpointId: String): String? =
        earlyLock.withReentrantLock { early?.takeIf { it.endpointId == endpointId }?.refusal }

    /**
     * Keep what [endpointId] sends from here on, until [admitEndpoint] makes it a peer (#3072).
     *
     * The far end is done once it has sent its id and heard ours. This end also waits for the radio to
     * report its own send finished, so the far end's first frames can arrive before this end has
     * resolved. Dropping them would break [DeliveryPolicy.Reliable] with neither side told.
     *
     * Called before this side accepts the connection, so nothing from [endpointId] can come first. What
     * is kept lasts no longer than one handshake, which has a time limit. A new one replaces it.
     *
     * It has a size limit too, [MAX_EARLY_BYTES], because any device may dial a host. Past it nothing
     * more is kept, what was kept is let go, and [admitEndpoint] refuses the link. So the handshake fails
     * and the far end is disconnected: it is never left on a link that has lost some of its frames.
     */
    internal fun handshakeStarted(endpointId: String) {
        earlyLock.withReentrantLock { early = EarlyPayloads(endpointId) }
    }

    /** The handshake failed, so its endpoint was never a peer and what it sent is nobody's. */
    internal fun handshakeFailed() {
        earlyLock.withReentrantLock { early = null }
    }

    /**
     * What an endpoint that is not a peer yet has sent, and whether it may still become one. Its first
     * payload is its id, which is not a frame. Not thread-safe: every use is under [earlyLock].
     */
    private class EarlyPayloads(val endpointId: String) {
        private val kept = mutableListOf<ByteArray>()
        private var heldBytes = 0L

        val frames: List<ByteArray> get() = kept
        var identitySeen = false
            private set

        /** Why this endpoint may no longer become a peer, once there is a reason. */
        var refusal: String? = null
            private set

        fun add(bytes: ByteArray) {
            when {
                !identitySeen -> identitySeen = true
                refusal != null -> Unit
                else -> keep(bytes)
            }
        }

        private fun keep(bytes: ByteArray) {
            heldBytes += bytes.size + PAYLOAD_OVERHEAD_BYTES
            if (heldBytes <= MAX_EARLY_BYTES) {
                kept += bytes
                return
            }
            val reason = "it sent more than $MAX_EARLY_BYTES bytes before its handshake finished"
            log.warn { "nearby.seam.early-payloads-refused endpoint=$endpointId reason=$reason" }
            refuse(reason)
        }

        /** The first [reason] stands. Nothing kept can be delivered now, so it is let go. */
        fun refuse(reason: String) {
            kept.clear()
            if (refusal == null) refusal = reason
        }
    }

    // ── receive ───────────────────────────────────────────────────────────────

    private fun receiveLoop(): Job =
        api.payloadReceived.pumpOrTear("payload") { event -> deliverFrom(event.endpointId, event.bytes) }

    /** Deliver what is ready from [endpointId]: whatever was kept during its handshake, then [arrived]. */
    private suspend fun deliverFrom(endpointId: String, arrived: ByteArray? = null) {
        deliveryMutex.withLock {
            // Snapshot the frames under the lock, then deliver OUTSIDE it so that a
            // SUSPEND-policy backpressure stall never holds endpointPeersMutex.
            val frames = endpointPeersMutex.withLock {
                if (closed.value) return
                val remotePeerId = endpointPeers[endpointId]
                if (remotePeerId == null) {
                    keepIfShakingHands(endpointId, arrived)
                    return
                }
                takeReady(endpointId, arrived).mapNotNull { assembleFrame(endpointId, it, remotePeerId) }
            }
            frames.forEach { spool.deliver(it) }
        }
    }

    /** Payloads from any other unknown endpoint are ignored: this weave never dealt with it. */
    private fun keepIfShakingHands(endpointId: String, arrived: ByteArray?) {
        if (arrived == null) return
        earlyLock.withReentrantLock { early?.takeIf { it.endpointId == endpointId }?.add(arrived) }
    }

    /**
     * What to assemble now that [endpointId] is a peer. The record outlives the admission until the id
     * has been through it, because this loop and the handshake read the radio separately and this one can
     * be behind.
     */
    private fun takeReady(endpointId: String, arrived: ByteArray?): List<ByteArray> =
        earlyLock.withReentrantLock {
            val kept = early?.takeIf { it.endpointId == endpointId } ?: return listOfNotNull(arrived)
            if (kept.identitySeen) {
                early = null
                return kept.frames + listOfNotNull(arrived)
            }
            if (arrived != null) early = null // that was the id
            emptyList()
        }

    /**
     * Reassemble a chunk and build the [Swatch] — called under [endpointPeersMutex].
     * Returns `null` if the chunk is incomplete or malformed.
     */
    private fun assembleFrame(endpointId: String, bytes: ByteArray, remotePeerId: PeerId): Swatch? {
        val chunk = ChunkCodec.decodeChunk(bytes) ?: return null
        val reassembler = reassemblers.getOrPut(endpointId) { ChunkCodec.Reassembler() }
        val payload = reassembler.feed(chunk) ?: return null
        val seq = nextSequence(endpointId)
        return Swatch(payload = payload, sender = remotePeerId, sequence = seq)
    }

    private fun nextSequence(endpointId: String): Long {
        val current = sequences.getOrElse(endpointId) { 0L }
        val next = current + 1
        sequences[endpointId] = next
        return next
    }

    // ── disconnect detection ──────────────────────────────────────────────────

    private fun disconnectLoop(): Job =
        api.endpointDisconnected.pumpOrTear("disconnected") { event ->
            endpointPeersMutex.withLock {
                if (closed.value) return@pumpOrTear
                val peerId = endpointPeers.remove(event.endpointId)
                if (peerId == null) {
                    refuseIfShakingHands(event.endpointId)
                    return@pumpOrTear
                }
                reassemblers.remove(event.endpointId)?.reset()
                sequences.remove(event.endpointId)
                // Identity-scoped: the loom-wide eviction happens only if THIS endpoint is the one
                // holding that id (#1821). `endpointPeers` and the registry agree today — nothing
                // writes the map without a successful bind — so this gates rather than changes the
                // eviction; what it removes is the possibility of them disagreeing later, when a
                // second endpoint on this weave holds an id the departing one merely announced.
                if (registry.unbind(peerId, event.endpointId)) {
                    weavePeers.update { it - peerId }
                }
                // Honour the Seam contract: `incoming` completes on a remote disconnect too.
                // The session is genuinely over only when a peer that had CONNECTED (state Woven)
                // just lost its LAST endpoint — not on a partial drop, and not while still Weaving
                // (never-connected; that terminates via close()). Latch Torn exactly once.
                if (endpointPeers.isEmpty() && _state.value is SeamState.Woven) {
                    latchTorn(CloseReason.RemoteRequested)
                }
            }
        }

    /**
     * [endpointId] has gone before it was a peer, so it must not become one (#3072). The radio says this
     * once, and a handshake that is already complete no longer listens, so without this note
     * [admitEndpoint] would list a peer that nothing could ever remove.
     *
     * Called with [endpointPeersMutex] held, as [admitEndpoint] holds it: a disconnect is seen either
     * before the admission, which then refuses, or after it, when the endpoint is a peer and is evicted.
     */
    private fun refuseIfShakingHands(endpointId: String) {
        earlyLock.withReentrantLock {
            early?.takeIf { it.endpointId == endpointId }?.refuse("it disconnected before its link was on the seam")
        }
    }

    // ── live capability — the #1543 reactive-capability driver ────────────────

    /**
     * Fold the transport's live [NearbyApi.radioState] (the Bluetooth/Wi-Fi state broadcasts on
     * `GmsNearbyApi`) into [capability].
     *
     * A `null` radio state means "unknown" — the binding has wired no observer (or the default
     * fake) — so we publish [unobservedCapability]: the fabric's base role with an honest
     * [FabricAvailability.Unknown], never a guessed verdict (#1712). A non-null state supplies the
     * availability via [NearbyRadioState.toAvailability] AND drives the ROLES: the base role
     * ([staticRoles] = [NearbyLoom.NEARBY_BASE_ROLES] = Data) plus whichever media are actually
     * powered ([NearbyRadioState.radioRoles]). A device with both radios off adds no medium role, so
     * the roles narrow back to the base set. The write goes to the seam-owned [_capability]
     * MutableStateFlow, so this single collector is the sole writer — no lock needed. Terminates
     * with [scope] on close (this loop holds no per-endpoint state).
     */
    private suspend fun radioStateLoop() {
        api.radioState.collect { radios ->
            _capability.value =
                if (radios == null) {
                    unobservedCapability
                } else {
                    nearbyCapability(
                        roles = staticRoles + radios.radioRoles(),
                        availability = radios.toAvailability(),
                        watchesPath = Claim.Yes,
                    )
                }
        }
    }

    /**
     * The capability of a seam with **no live radio reading**: the fabric's base role, but an honest
     * [FabricAvailability.Unknown] availability.
     *
     * A `null` [NearbyApi.radioState] means the binding wired no observer, none has reported yet, or
     * observation has ended.
     * Either way this seam does not know whether its radios are up and must say so. It cannot fall
     * back on [NearbyApi.availability] even by accident: [staticRoles] carries roles only, because
     * that value answers a *platform-support* question ("is there a Nearby runtime here") and
     * reusing it as a live verdict was the #1712 defect. Note the file already answers the
     * equivalent question this way one level down: [NearbyRadioState.toAvailability] maps an
     * unreadable radio to `Unknown`, and a `null` radio state is strictly less informative than
     * that.
     */
    private val unobservedCapability: TransportCapability
        get() = nearbyCapability(
            roles = staticRoles,
            availability = FabricAvailability.Unknown("no radio observer has reported on this binding"),
            watchesPath = Claim.No("no radio observer has reported on this binding"),
        )

    // ── send ──────────────────────────────────────────────────────────────────

    override suspend fun broadcast(payload: ByteArray) {
        checkNotClosed()
        val endpoints = endpointPeersMutex.withLock { endpointPeers.keys.toList() }
        if (endpoints.isEmpty()) {
            log.warn { "nearby.send dropped — no connected peers selfId=${selfId.value} bytes=${payload.size}" }
            return
        }
        sendToEndpoints(endpoints, payload)
    }

    override suspend fun sendTo(peer: PeerId, payload: ByteArray) {
        checkNotClosed()
        require(peer != selfId) { "Cannot send to self — use broadcast if you intend to loop back" }
        val endpointId = endpointPeersMutex.withLock { endpointIdFor(peer) }
            ?: throw PeerNotConnected(peer)
        sendToEndpoints(listOf(endpointId), payload)
    }

    private suspend fun sendToEndpoints(endpoints: List<String>, payload: ByteArray) {
        val msgId = msgIdCounter.next()
        val chunks = ChunkCodec.encode(payload, msgId, maxChunkPayload)
        for (endpointId in endpoints) {
            for (chunk in chunks) {
                api.sendBytesPayload(endpointId, chunk)
            }
        }
    }

    private fun endpointIdFor(peer: PeerId): String? =
        endpointPeers.entries.firstOrNull { it.value == peer }?.key

    // ── close ─────────────────────────────────────────────────────────────────

    override suspend fun close(reason: CloseReason) {
        // Single-shot: if a self-driven Torn (last-peer disconnect) already fired, this no-ops.
        // The roster collapse rides inside latchTorn, ahead of the `Torn` write — see there.
        if (!latchTorn(reason)) return
        // Local close additionally tears the wire down; a remote-driven latch skips this (its
        // endpoints are already gone). Dropping this peer from [weavePeers] is deliberately NOT
        // done, and stays that way now the flow is per-weave (#1878): the counterparty learns of
        // this departure from its own transport — its `endpointDisconnected` fires from the
        // disconnects below and its own [disconnectLoop] evicts us — never from a peer reaching
        // across and editing its membership (#1850). What per-weave changes is that the reaching
        // across is no longer *possible*; what it does not change is that this seam's terminal
        // roster is [collapseRoster]'s local business.
        val endpoints = endpointPeersMutex.withLock { endpointPeers.keys.toList() }
        for (endpointId in endpoints) {
            api.disconnect(endpointId)
        }
        // A closing host is still advertising until its acceptance has unwound, and that unwinding
        // runs on a dispatcher. Waiting for it is what stops `close(); host()` on one radio from having
        // this seam's stop land after the next seam's start, silencing a host that believes it is up.
        advertiserRetired.join()
    }

    /**
     * Collapse [peers] to `{ selfId }` and shut the roster mirror out of it, as one critical section.
     *
     * [Seam.peers] requires a `Torn` seam's roster to be exactly `{ selfId }` — **not** `emptySet()`
     * and not the pre-tear membership: a torn radio reaches nobody, but `peers` always carries this
     * peer's own id.
     *
     * Called from [latchTorn] and nowhere else, *after* its CAS — so it runs exactly once per seam.
     * A second (or concurrent) [close] loses that CAS and returns before reaching here.
     */
    private fun collapseRoster() = peersLock.withReentrantLock {
        collapsed = true
        _peers.value = setOf(selfId)
    }

    /**
     * Terminal teardown, latched exactly once via [closed]. Collapses the roster, publishes
     * [SeamState.Torn], completes [incoming] by closing the [spool], and cancels the whole [scope] —
     * which stops the receive/disconnect loops AND the background accept coroutine
     * [NearbyLoom.openSession] launches into the same scope, preventing coroutine leaks. Returns
     * `false` if teardown already ran.
     *
     * Called from both [close] (local) and [disconnectLoop] (last remote endpoint gone). The collapse
     * lives *here* rather than at each call site precisely because both paths publish the same
     * terminal `Torn` a consumer waits on, and [Seam.peers] makes the collapse ORDERED against it:
     * running it immediately before the `_state` write is what makes "already collapsed when `Torn`
     * becomes observable" true on either path, with no way to add a third that forgets.
     *
     * [collapseRoster] releases [peersLock] before returning, so *this* frame does not hold it across
     * the `_state` write — that write resumes `state` collectors, which can run consumer code inline
     * and re-enter this seam. Not an absolute invariant about the thread: an inline collector resumed
     * by the roster write could itself be inside [peersLock] further up the stack. That is safe rather
     * than accidental — the lock is reentrant, and the CAS above already makes a re-entrant tear a
     * no-op — but the guarantee is "no lock held by this frame", not "no lock held at all".
     */
    private fun latchTorn(reason: CloseReason): Boolean {
        if (!closed.compareAndSet(expect = false, update = true)) return false
        collapseRoster()
        _state.value = SeamState.Torn(reason)
        handshakeFailed() // a torn seam somebody still holds must not go on holding a handshake's payloads
        scope.coroutineContext[Job]?.cancel()
        spool.close()
        return true
    }

    private fun checkNotClosed() {
        if (closed.value) throw SeamTorn("NearbySeam for $selfId is closed")
    }

    // Nearby hands over whole payloads.
    override fun arrivedFrom(peer: PeerId): Long? = null

    // NearbyApi does not say when a payload has left, nor what a disconnect does to it.
    override suspend fun flush(timeout: Duration): FlushOutcome = FlushOutcome.Unsupported
}

/** [NearbySeam.admitEndpoint]'s answer. */
internal sealed interface Admission {
    data object Admitted : Admission

    /** There is no seam to be on any more. */
    data object SeamClosed : Admission

    /** The seam is up, but this link must not be on it: [reason], in words of ours and never the peer's. */
    data class Refused(val reason: String) : Admission
}

/**
 * The most a seam keeps from an endpoint that is still shaking hands: 16 MiB, each payload counted with
 * [PAYLOAD_OVERHEAD_BYTES] so that empty ones are not free.
 *
 * It is above what the default settings hold for a peer once it is linked and nobody is reading: 256
 * buffered frames and the binding's 64 waiting events, at most 32 KiB each, are 10 MiB. The gap this
 * covers lasts as long as one short send takes to be reported.
 */
internal const val MAX_EARLY_BYTES: Long = 16L * 1024 * 1024

/** Roughly what holding one more array costs, on top of its contents. */
private const val PAYLOAD_OVERHEAD_BYTES: Long = 32

/** What a seam with no advertising of its own waits for on [NearbySeam.close]: nothing. */
private val NO_ADVERTISER: Job = Job().apply { complete() }

/** Monotonically increasing message ID counter. Not thread-safe; callers must synchronise. */
internal class MsgIdCounter {
    private var value = 0
    fun next(): Int = ++value
}
