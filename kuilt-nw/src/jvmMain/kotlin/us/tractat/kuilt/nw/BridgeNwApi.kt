package us.tractat.kuilt.nw

import com.sun.jna.Pointer
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import us.tractat.kuilt.core.FabricAvailability
import java.lang.ref.Cleaner
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.CoroutineContext

private val log = KotlinLogging.logger("us.tractat.kuilt.nw.BridgeNwApi")

/**
 * JVM [NwApi] proxying through the macOS K/N Network.framework bridge
 * ([NwNativeLib] over `libkuilt.dylib`). The JVM analogue of the appleMain
 * `RealNwApi`: it forwards the seven suspend ops to the dylib and re-publishes
 * the native callback streams — four event [Flow]s plus the unified [connectionStates]
 * STATE signal — exactly as `NwLoom`/`NwSeam` consume `RealNwApi`.
 *
 * ## JNA-callback → coroutine-flow bridge (the crown jewel)
 * The native callbacks fire on JNA threads and must not suspend. Each of the four event callbacks
 * therefore does the minimum synchronous work — copy the payload out of the raw
 * pointer, wrap it in the event type — then deposits it into a bounded staging
 * [Channel] via [Channel.trySend] (never blocks). A single per-flow drain
 * coroutine forwards from the staging channel to the corresponding
 * [MutableSharedFlow] in FIFO order, so ordering is preserved and no event is
 * ever emitted from a JNA thread. The three **lifecycle** staging channels are
 * [BufferOverflow.DROP_OLDEST] so a burst is lossy at the JNA boundary rather than
 * blocking the native caller — matching `RealNwApi`'s `tryEmit`-drops-when-full
 * backpressure for the same three flows.
 *
 * ## …except [bytesReceived], which SUSPENDS rather than drops (#2134)
 * A byte stream is not drop-tolerant: nothing above reconstructs a gap, and a
 * length-prefixed reader cannot resynchronize after one, so a dropped chunk
 * misparses **every subsequent byte on that connection**. Its staging channel is
 * therefore plain bounded (SUSPEND), and [stageBytesReceived] blocks the JNA thread
 * when it is full. That block is the whole mechanism: the dylib invokes this callback
 * *synchronously* from its `bytesReceived` forwarding collector, so returning from it
 * is the ack the native side's re-arm waits on — no new ABI entry point needed. See
 * [stageBytesReceived].
 *
 * ## Lifecycle is drop-tolerant STATE, sourced from native signals (#1509/#1522/#1539)
 * [connectionStates] mirrors `RealNwApi`'s `MutableStateFlow<Map<NwConnectionId, NwConnState>>`, unifying the
 * former separate viability and closed-markers maps. Four native callbacks write it directly (no drain
 * coroutine, no staging channel — each is an atomic CAS `update{}`, thread-safe from any JNA thread):
 *  - the native viability callback delivers a per-connection `(id, viable)` change → [NwConnState.Viable]/[NwConnState.PathLost],
 *    so the map converges to each connection's LATEST path state even if intermediate transitions coalesce at
 *    the JNA boundary;
 *  - the native `connectionClosedState` callback — the **authoritative drop-tolerant native `connectionClosedState`
 *    signal** — fires once per newly-latched marker in `RealNwApi.connectionStates` (the transport's own
 *    monotone STATE that never drops a close), NOT the droppable per-event stream, and latches
 *    [NwConnState.Closed] SYNCHRONOUSLY via [markClosedFromCallback] (CAS add + FIFO cap under [closedOrderLock]);
 *  - the opened and bytes callbacks add a link the map does not have yet, as [NwConnState.Viable]
 *    ([markUpFromCallback], #4498).
 * Because [setViabilityFromCallback] refuses to overwrite a `Closed` entry (the in-lambda dominance check), a
 * late viability change can never resurrect a closed connection regardless of the order the two callbacks fire
 * from their K/N threads. So a close is reflected in [connectionStates] whether or not the close EVENT survives.
 *
 * ## The callbacks live exactly as long as the runtime (#4192)
 * JNA holds a callback weakly and frees its trampoline once the callback is collected, and the dylib
 * may call any of the seven until `nw_runtime_destroy` returns. Holding them as fields of this bridge was
 * not enough: a bridge dropped without [close] takes its fields with it, and its [Cleaner] runs the
 * destroy only afterwards, so a native callback in between landed on a freed trampoline. They are held
 * by [runtime] instead, from before the dylib sees them until the destroy has returned.
 *
 * **No callback captures this bridge.** Each is built in the companion object, where `this` does not
 * exist, over a [WeakReference] to the bridge. That is what lets [runtime], and the [Cleaner] action
 * that holds it, keep the callbacks alive without rooting the bridge they are waiting to see collected.
 * A callback whose bridge has been collected does nothing; nothing is left to receive its event.
 *
 * ## Native-runtime lifecycle (GC parity with appleMain)
 * `nw_runtime_create` roots the native runtime in a K/N `StableRef`, which — unlike
 * a plain K/N object — is **never** GC-eligible until `nw_runtime_destroy` runs. So,
 * unlike appleMain (where dropping `RealNwApi` lets K/N GC cancel the `NWListener`/
 * `NWBrowser`), a JVM bridge whose consumer simply discards the `Seam` would keep the
 * native advertiser/browser running forever. To restore GC parity a [Cleaner] releases
 * [runtime] when this object becomes unreachable. [close] releases it deterministically, and
 * `NwLoom.close` reaches [close] for a loom `appleNwLoom` built. **The Cleaner action holds only
 * [runtime] — never `this` or [scope]** (rooting `scope` via the Cleaner would transitively root the
 * drain coroutines and hence `this`, defeating collection). [NwNativeRuntime] destroys exactly once
 * whichever path gets there first, and refuses every native call after it, so an operation that comes
 * after [close] cannot reach a destroyed handle (a use-after-free per the bridge ABI).
 *
 * ## availability()
 * Delegates to [NwNativeLib.jvmAvailability]: [FabricAvailability.Available] only
 * on a macOS-arm64 host with the dylib loaded, else [FabricAvailability.Unavailable].
 *
 * @param nativeLib  the loaded JNA façade (real dylib, or a test fake).
 * @param handle     the runtime handle from [NwNativeLib.nw_runtime_create].
 * @param dispatcher scope for the drain coroutines AND the context the suspend
 *   ops call into the dylib on (scheduling only). Production default
 *   [Dispatchers.Default]; tests inject a `StandardTestDispatcher`.
 */
public class BridgeNwApi internal constructor(
    nativeLib: NwNativeLib,
    handle: Pointer,
    private val dispatcher: CoroutineContext = Dispatchers.Default,
) : NwApi, AutoCloseable {

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)

    // The handle, the seven callbacks and the exactly-once destroy, owned together (see class KDoc).
    private val runtime = NwNativeRuntime(nativeLib, handle)

    // GC-parity finalizer: releases the runtime when this bridge is unreachable, so a discarded Seam
    // doesn't leave the native advertiser/browser running (see class KDoc). The action holds only
    // [runtime], never `this`/`scope`, so registering it does not pin this object.
    private val cleanable: Cleaner.Cleanable = CLEANER.register(this, ReleaseRuntime(runtime))

    private val _endpointFound = MutableSharedFlow<NwEndpoint>(extraBufferCapacity = EVENT_BUFFER)
    private val _connectionOpened = MutableSharedFlow<NwConnectionOpened>(extraBufferCapacity = EVENT_BUFFER)
    private val _bytesReceived = MutableSharedFlow<NwBytesReceived>(extraBufferCapacity = BYTES_BUFFER)
    private val _connectionClosed = MutableSharedFlow<NwConnectionClosed>(extraBufferCapacity = EVENT_BUFFER)

    // Per-connection LATEST lifecycle state as the ONE drop-tolerant STATE signal (#1539), the JVM analogue of
    // RealNwApi's MutableStateFlow, unifying the former separate viability (#1509) and closed-markers (#1522)
    // maps. JNA callbacks write it, all via atomic CAS `update{}` (thread-safe from any JNA thread):
    // the viability callback sets Viable/PathLost (refusing to overwrite a Closed entry — dominance), the
    // `connectionClosedState` callback latches Closed (monotone, drop-tolerant) via [markClosedFromCallback], and
    // the opened and bytes callbacks add a link that is not there yet ([markUpFromCallback]).
    private val _connectionStates = MutableStateFlow<Map<NwConnectionId, NwConnState>>(emptyMap())
    private val closedOrderLock = Any()

    // Every [send] the dylib has not reported on, by the id it was given. Held here and not by [runtime]: a waiting
    // caller leads back to this bridge, and the runtime must not (see class KDoc).
    private val sendsInFlight = ConcurrentHashMap<Long, CompletableDeferred<Int>>()
    private val sendCounter = AtomicLong(0)
    private val closedOrder = ArrayDeque<NwConnectionId>()

    override val endpointFound: Flow<NwEndpoint> = _endpointFound.asSharedFlow()
    override val connectionOpened: Flow<NwConnectionOpened> = _connectionOpened.asSharedFlow()
    override val bytesReceived: Flow<NwBytesReceived> = _bytesReceived.asSharedFlow()
    override val connectionClosed: Flow<NwConnectionClosed> = _connectionClosed.asSharedFlow()
    override val connectionStates: StateFlow<Map<NwConnectionId, NwConnState>> = _connectionStates.asStateFlow()

    // The ABI carries no path, listener or advertised-name signal, so these hold the same never-updated
    // values as [NwApi]'s defaults: path unknown, no listener signal, advertised name unknown. They are this
    // bridge's own rather than those defaults because a woven seam parks a collector on each for its whole
    // life, and a defaulted flow is one shared top-level object. A collector parked there is rooted by it,
    // and through the collector the seam and this bridge, so a seam dropped unclosed could never be
    // collected and the [Cleaner] never ran (#4192). Parked on a flow of this bridge's own, the collector is
    // reachable only through the bridge.
    override val pathState: StateFlow<NwPathState?> = MutableStateFlow<NwPathState?>(null).asStateFlow()
    override val listenerState: StateFlow<NwListenerState> =
        MutableStateFlow<NwListenerState>(NwListenerState.Unknown).asStateFlow()
    override val advertisedName: StateFlow<String?> = MutableStateFlow<String?>(null).asStateFlow()

    /**
     * Latch [id]'s closure into [connectionStates] as [NwConnState.Closed] (#1522/#1539) — terminal, monotone
     * and dominant. Called directly from the drop-tolerant JNA `connectionClosedState` callback thread: the map
     * publish is a CAS `update{}` (thread-safe), and the FIFO order tracking (for the [CLOSED_RETENTION_CAP]
     * prune) is guarded by the small [closedOrderLock]. Because [setViabilityFromCallback] refuses to overwrite
     * a `Closed` entry, this latch dominates — a late `ready`/`waiting` for a closed id cannot revert it.
     *
     * **Cap-prune caveat (bounded, seam-harmless).** Once an id's `Closed` entry has been FIFO-pruned past
     * [CLOSED_RETENTION_CAP], a *very*-late [setViabilityFromCallback] for that id would find no `Closed` guard and
     * could write a `Viable` entry that nothing later removes — the same class as the existing pruned-before-observed
     * cap risk. It is harmless to the seam: by then the connection is long torn and tombstoned (not in `conns`), so a
     * spurious `Viable` never arms a grace timer nor resurrects a peer. The cap is sized far above the in-flight
     * reorder window so this cannot happen in practice.
     */
    private fun markClosedFromCallback(id: NwConnectionId, reason: String?) {
        synchronized(closedOrderLock) {
            closedOrder.addLast(id)
            if (closedOrder.size > CLOSED_RETENTION_CAP) {
                // Hoist the FIFO mutation OUT of the CAS lambda (see RealNwApi.markClosed): `update{}` may
                // re-run its lambda on contention, so a `removeFirst()` inside it would pop twice.
                val evicted = closedOrder.removeFirst()
                _connectionStates.update { it - evicted }
            }
            _connectionStates.update { it + (id to NwConnState.Closed(reason)) }
        }
    }

    /**
     * Publish [id]'s LATEST path state (#1509/#1539): `viable` ⇒ [NwConnState.Viable], else [NwConnState.PathLost].
     * **Closed-dominance:** a no-op if the entry is already [NwConnState.Closed] — a late viability change for a
     * terminally-closed id must never revert it (the terminal-closed-wins-over-late-viability latch, #1522). The
     * `is Closed` check runs INSIDE the CAS `update{}` lambda, so it re-evaluates on retry: a [markClosedFromCallback]
     * that lands mid-CAS still wins, regardless of the order the two JNA callbacks fire from their K/N threads.
     */
    private fun setViabilityFromCallback(id: NwConnectionId, viable: Boolean) {
        _connectionStates.update { cur ->
            if (cur[id] is NwConnState.Closed) cur // terminal Closed dominates — never revert to a live state
            else cur + (id to if (viable) NwConnState.Viable else NwConnState.PathLost)
        }
    }

    /**
     * Publish [id] as up if [connectionStates] has nothing on it yet (#4498). Its opened event or its first bytes
     * are here, and the native viability callback may still be on its way: the dylib runs a forwarder for each, and
     * nothing orders them. Called before either is staged, so the state names every link that [NwSeam] can hear of.
     * When the seam loses a peer it refuses the links named there, and one that is missing would bring the peer
     * back for a moment.
     *
     * **It does not cover a link the dylib has said nothing about.** If the loss of a peer's other link overtakes
     * everything about this one, this one looks like a redial. Only the dylib could order those.
     */
    private fun markUpFromCallback(id: NwConnectionId) {
        _connectionStates.update { if (id in it) it else it + (id to NwConnState.Viable) }
    }

    // Bounded staging channels: the JNA callbacks deposit here non-suspendingly; per-flow drains
    // forward to the SharedFlows in FIFO order. DROP_OLDEST so the JNA thread never blocks.
    private val endpointFoundStaging = Channel<NwEndpoint>(EVENT_BUFFER, BufferOverflow.DROP_OLDEST)
    private val connectionOpenedStaging = Channel<NwConnectionOpened>(EVENT_BUFFER, BufferOverflow.DROP_OLDEST)
    private val connectionClosedStaging = Channel<NwConnectionClosed>(EVENT_BUFFER, BufferOverflow.DROP_OLDEST)

    // …except the byte stream, which SUSPENDS rather than drops (#2134). See [stageBytesReceived].
    private val bytesReceivedStaging = Channel<NwBytesReceived>(BYTES_BUFFER)

    // The seven native callbacks land in the `on…`/`…FromCallback` functions below, through the weak sinks
    // [installCallbacks] builds in the companion object (see class KDoc).

    private fun onEndpointFound(endpointId: String, serviceName: String) {
        // The ABI marshals only (id, serviceName), so [NwEndpoint.identityResolved] cannot cross it and
        // takes its default `true` here — the bridge asserts every discovered id is a real identity. On
        // the bridge that is the safe default rather than a lie of consequence: the JVM side reaches
        // this fabric via Rendezvous.Existing, where the #1709 deferral is inert anyway (an endpoint
        // under our own advertised name is the self case the pre-dial filter already catches). That
        // argument covers only the #1709 consumer, though: since #2417 the flag has a second one —
        // NwSeam's dialled-mismatch settle rule, where this default is a known false positive that
        // line carries in its own message rather than suppressing.
        //
        // Outstanding under #2419: widening this callback signature to marshal `identityResolved`. The
        // id half no longer needs the ABI: since #3954 the dylib's RealNwApi publishes the name the
        // loom advertises, which is the loom's own id, so the endpoint-id space and the PeerId space
        // agree here as they do on the Apple path. (This deferral is the ONLY #1539 citation in this file that was wrong; the others
        // are provenance for the drop-tolerant lifecycle state, which is what #1539 actually was.)
        endpointFoundStaging.trySend(NwEndpoint(id = endpointId, serviceName = serviceName))
    }

    private fun onConnectionOpened(connectionId: String, endpointId: String, serviceName: String) {
        // Empty endpointId ⇒ inbound/host connection with no dialled endpoint.
        val endpoint = if (endpointId.isEmpty()) null else NwEndpoint(id = endpointId, serviceName = serviceName)
        val id = NwConnectionId(connectionId)
        markUpFromCallback(id)
        connectionOpenedStaging.trySend(NwConnectionOpened(id, endpoint))
    }

    private fun onBytesReceived(connectionId: String, data: Pointer, len: Int) {
        // Copy out of the raw pointer immediately — it is valid only for this call.
        val bytes = if (len > 0) data.getByteArray(0, len) else ByteArray(0)
        val id = NwConnectionId(connectionId)
        markUpFromCallback(id)
        stageBytesReceived(NwBytesReceived(id, bytes))
    }

    /**
     * Stage one received chunk, **blocking this JNA thread until the drain accepts it** (#2134).
     *
     * This is the JVM half of the receive backpressure, and it needs no new ABI entry point: the callback
     * is invoked *synchronously* by the dylib's `bytesReceived` forwarding collector, so **returning from
     * it IS the ack**. Block here and that collector cannot take the next chunk; the native
     * `RealNwApi.bytesReceived` drain therefore cannot complete its own suspending `emit`, so it never
     * re-arms `nw_connection_receive`, and the queue that fills is the peer's NW/TCP send window. Return
     * eagerly (the old `DROP_OLDEST` `trySend`) and the whole native-side chain is defeated — the drop just
     * relocates to this channel, which is exactly where a 16 MiB frame lost its chunks.
     *
     * [Channel.trySend] first, so the common case (room in the buffer) costs no [runBlocking]. Blocking is
     * confined to the burst case, and is why this channel alone is not `DROP_OLDEST`: a byte stream cannot
     * resynchronize after a gap, so a dropped chunk misparses every subsequent byte on the connection.
     *
     * A throw is possible only once [close] has cancelled the staging channel, at which point there is no
     * drain left and dropping the chunk is the correct outcome — so it is caught rather than allowed to
     * unwind across the JNA boundary into native code. That is also why this is a plain `catch (Throwable)`
     * with no cancellation rethrow: this is a foreign callback thread, not a coroutine, and the
     * [runBlocking] job it wraps is the only thing a `CancellationException` here could refer to.
     */
    private fun stageBytesReceived(event: NwBytesReceived) {
        if (bytesReceivedStaging.trySend(event).isSuccess) return
        try {
            runBlocking { bytesReceivedStaging.send(event) }
        } catch (failure: Throwable) {
            log.debug { "nw.bridge.bytes-staged-after-close id=${event.connectionId.value}: $failure" }
        }
    }

    // The lossy per-EVENT close stream — the fast, reason-carrying path (NwSeam loop 3). It ONLY forwards
    // the event to the staging channel; the drop-tolerant [connectionStates] `Closed` STATE is sourced from
    // the separate native `connectionClosedState` callback (#1539), NOT this droppable event.
    private fun onConnectionClosed(connectionId: String, reason: String) {
        connectionClosedStaging.trySend(NwConnectionClosed(NwConnectionId(connectionId), reason.ifEmpty { null }))
    }

    init {
        // Register all seven callbacks BEFORE any start op (subscribe-before-start): the K/N side
        // subscribes its forwarding collectors here, so no hot no-replay event is missed.
        installCallbacks(runtime, WeakReference(this))

        // One drain per flow: forwards staged events to the SharedFlow in FIFO order. Running a
        // single coroutine (not one per event) preserves delivery ordering.
        scope.launch { for (event in endpointFoundStaging) _endpointFound.emit(event) }
        scope.launch { for (event in connectionOpenedStaging) _connectionOpened.emit(event) }
        scope.launch { for (event in bytesReceivedStaging) _bytesReceived.emit(event) }
        scope.launch { for (event in connectionClosedStaging) _connectionClosed.emit(event) }

        // NB: [connectionStates] needs no drain coroutine — the viability and closed-state callbacks write it
        // directly via atomic CAS `update{}` (thread-safe from any JNA thread), and Closed-dominance is enforced
        // in-lambda by [setViabilityFromCallback], so a late viability Set can never resurrect a closed
        // connection regardless of the order the two callbacks fire.
    }

    override fun availability(): FabricAvailability = NwNativeLib.jvmAvailability()

    /**
     * Test-only: how many collectors are currently attached to [bytesReceived]. `bytesReceived` is a
     * no-replay [MutableSharedFlow], so a chunk published before the first subscriber attaches is simply
     * gone — a burst test must therefore wait for its collector to be *subscribed*, not merely launched,
     * or it measures the wrong drop. Not part of the fabric contract — do not build behaviour on it.
     */
    internal fun bytesSubscriberCountForTest(): Int = _bytesReceived.subscriptionCount.value

    override suspend fun startListening(serviceName: String, serviceType: String) {
        withContext(dispatcher) { runtime.call(::refuseReleased) { nw_start_listening(it, serviceName, serviceType) } }
    }

    override suspend fun stopListening() {
        // Nothing to stop once released: the destroy stopped the listener.
        withContext(dispatcher) { runtime.call({ ALREADY_STOPPED }) { nw_stop_listening(it) } }
    }

    override suspend fun startBrowsing(serviceType: String) {
        withContext(dispatcher) { runtime.call(::refuseReleased) { nw_start_browsing(it, serviceType) } }
    }

    override suspend fun stopBrowsing() {
        // Nothing to stop once released: the destroy stopped the browser.
        withContext(dispatcher) { runtime.call({ ALREADY_STOPPED }) { nw_stop_browsing(it) } }
    }

    override suspend fun connect(endpoint: NwEndpoint) {
        withContext(dispatcher) {
            // connect uses only the endpoint id (RealNwApi resolves it in its own registry).
            val dial = runtime.call(::refuseReleased) { nw_connect(it, endpoint.id) }
            if (dial < 0) throw NwConnectFailedException("nothing was dialled for endpoint '${endpoint.id}'")
            // In the same block: a caller cancelled in between would lose the number, and with it the way to give the dial up.
            awaitDialled(NwConnectionId("$CONNECTION_ID_PREFIX$dial"))
        }
    }

    override suspend fun disconnect(connectionId: NwConnectionId) {
        // Nothing to disconnect once released: the destroy disconnected every open connection.
        withContext(dispatcher) { runtime.call({ ALREADY_STOPPED }) { nw_disconnect(it, connectionId.value) } }
    }

    /**
     * Gives [bytes] to the dylib and suspends until its completion callback says the transport has them (#4368).
     * No thread waits: a room with as many stalled links as [Dispatchers.Default] has threads would otherwise stop
     * everything on it.
     *
     * A cancelled caller stops waiting. The transport keeps the bytes and may deliver them, and the completion
     * that comes for them later finds nobody.
     */
    override suspend fun send(connectionId: NwConnectionId, bytes: ByteArray) {
        val sendId = sendCounter.incrementAndGet()
        val completed = CompletableDeferred<Int>()
        // Before the native call, because the callback may come before it returns, and because a [close] that this
        // call gets in ahead of must find it here to fail it.
        sendsInFlight[sendId] = completed
        val result = try {
            withContext(dispatcher) {
                val started = runtime.call({ throw NwSendFailedException("send for ${connectionId.value}: $RELEASED") }) {
                    nw_send_async(it, connectionId.value, bytes, bytes.size, sendId)
                }
                if (started < 0) started else completed.await()
            }
        } finally {
            sendsInFlight.remove(sendId)
        }
        // Negative means that `RealNwApi.send` behind it failed: at once, or while the bytes waited, or because
        // this bridge closed. It is NwSeam's cue to evict the connection. Typed as [NwSendFailedException] so all
        // three bindings speak one failure vocabulary (#2455).
        if (result < 0) {
            throw NwSendFailedException("send failed for ${connectionId.value} (result=$result)")
        }
    }

    private fun onSendCompleted(sendId: Long, result: Int) {
        sendsInFlight[sendId]?.complete(result)
    }

    /** Test-only: how many sends are waiting for the transport. */
    internal fun sendsInFlightForTest(): Int = sendsInFlight.size

    /**
     * Releases the native runtime deterministically and cancels the drain [scope] (#4192).
     *
     * `NwLoom.close` calls this for a loom `appleNwLoom` built; without it the [Cleaner] registered at
     * construction still releases the runtime once the bridge is unreachable (GC parity with appleMain).
     * Idempotent, and safe to interleave with the Cleaner: [runtime] destroys exactly once.
     *
     * After it, no operation reaches the handle: a start or a connect throws [IllegalStateException], a
     * send throws [NwSendFailedException], as does one still waiting for the transport, and a stop or a disconnect returns, since the destroy already
     * did what it asks. An operation already in the dylib when this runs is not raced: the destroy waits
     * for it to return, without this call waiting too.
     */
    override fun close() {
        scope.cancel()
        // Cancelling the byte staging is what releases a JNA callback thread parked in
        // [stageBytesReceived] (#2134): with the drain gone, its blocking `send` would otherwise wait for a
        // consumer that is never coming back. `cancel()` fails both the parked send and every later one, so
        // a post-close callback drops its chunk instead of hanging a dylib forwarding collector forever.
        // Ahead of the clean() below because `nw_runtime_destroy` waits for callbacks in flight (#3071),
        // and a callback parked here would never finish.
        bytesReceivedStaging.cancel()
        cleanable.clean()
        // After the release, which admits no new send, so none can be missed. The destroy ends the callbacks, so
        // nothing else would end these.
        sendsInFlight.values.forEach { it.complete(RELEASED_DURING_SEND) }
    }

    /**
     * The Cleaner-registered teardown action. A `private` nested class (NOT a lambda over `BridgeNwApi`)
     * so it provably captures only the [NwNativeRuntime] it is given, and therefore never roots the
     * enclosing bridge. Holding the runtime is what holds the callbacks until the destroy has returned.
     */
    private class ReleaseRuntime(private val runtime: NwNativeRuntime) : Runnable {
        override fun run() = runtime.release()
    }

    private companion object {
        private const val EVENT_BUFFER = 16
        private const val BYTES_BUFFER = 64

        // FIFO retention bound on the [connectionStates] `Closed` markers (#1522): the newest N close markers
        // are retained, the oldest pruned — bounding the map on a long-lived, high-churn session. Matched to
        // NwSeam.TOMBSTONE_CAP (1024): a pruned-before-observed marker recreates the permanent zombie.
        private const val CLOSED_RETENTION_CAP = 1024

        // One shared Cleaner (its own daemon thread) for all bridge instances.
        private val CLEANER: Cleaner = Cleaner.create()

        private const val RELEASED = "the bridge's native runtime has been released (BridgeNwApi.close)"

        /** What a stop or a disconnect returns after release: the destroy already did it. */
        private const val ALREADY_STOPPED = 0

        /** The result a [send] gets if [close] comes while it waits. Negative, as every failure is. */
        private const val RELEASED_DURING_SEND = -2

        private fun refuseReleased(): Nothing = throw IllegalStateException("nw bridge: $RELEASED")

        /**
         * Build the seven callbacks over [sink] and install them on [runtime], which holds them until its
         * destroy has returned (#4192).
         *
         * Here rather than in the class body so that no callback can capture the bridge: there is no `this`
         * to capture in a companion object, and [sink] is weak. A callback that held the bridge strongly would
         * be held by [runtime], which the [CLEANER] action holds, so the bridge would never be collected and
         * its runtime never released. A callback whose bridge is gone does nothing, which for the byte stream
         * is also the ack the dylib's forwarding collector waits on.
         */
        private fun installCallbacks(runtime: NwNativeRuntime, sink: WeakReference<BridgeNwApi>) {
            runtime.install(
                NwNativeLib.EndpointFoundCallback { endpointId, serviceName ->
                    sink.get()?.onEndpointFound(endpointId, serviceName)
                },
                NwNativeLib::nw_set_endpoint_found_callback,
            )
            runtime.install(
                NwNativeLib.ConnectionOpenedCallback { connectionId, endpointId, serviceName ->
                    sink.get()?.onConnectionOpened(connectionId, endpointId, serviceName)
                },
                NwNativeLib::nw_set_connection_opened_callback,
            )
            runtime.install(
                NwNativeLib.BytesReceivedCallback { connectionId, data, len ->
                    sink.get()?.onBytesReceived(connectionId, data, len)
                },
                NwNativeLib::nw_set_bytes_received_callback,
            )
            runtime.install(
                NwNativeLib.ConnectionClosedCallback { connectionId, reason ->
                    sink.get()?.onConnectionClosed(connectionId, reason)
                },
                NwNativeLib::nw_set_connection_closed_callback,
            )
            // #1539: the drop-tolerant native `connectionClosedState` STATE signal. Fires once per newly-latched
            // close marker in RealNwApi.connectionStates (the transport's authoritative monotone map), so — unlike
            // the droppable `connectionClosed` event above — a close it delivers can never be lost. This is where
            // the JVM bridge learns "closed": it latches [NwConnState.Closed] into its own [connectionStates]
            // STATE SYNCHRONOUSLY (monotone map add — safe from this JNA thread, never through the DROP_OLDEST
            // staging), so a dropped close EVENT can no longer strand a zombie. Closed supersedes any prior
            // Viable/PathLost entry, so there is no separate viability prune — the [setViabilityFromCallback]
            // dominance check keeps a late Set out.
            runtime.install(
                NwNativeLib.ConnectionClosedStateCallback { connectionId, reason ->
                    sink.get()?.markClosedFromCallback(NwConnectionId(connectionId), reason.ifEmpty { null })
                },
                NwNativeLib::nw_set_connection_closed_state_callback,
            )
            runtime.install(
                NwNativeLib.ViabilityCallback { connectionId, viable ->
                    sink.get()?.setViabilityFromCallback(NwConnectionId(connectionId), viable != 0)
                },
                NwNativeLib::nw_set_connection_viability_callback,
            )
            runtime.install(
                NwNativeLib.SendCompletedCallback { sendId, result -> sink.get()?.onSendCompleted(sendId, result) },
                NwNativeLib::nw_set_send_completed_callback,
            )
        }
    }
}
