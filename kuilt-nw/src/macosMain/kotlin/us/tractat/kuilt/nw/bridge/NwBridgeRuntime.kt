/*
 * The StableRef-rooted runtime behind a JVM `nw_runtime_*` handle.
 *
 * One [NwBridgeRuntime] owns exactly one [us.tractat.kuilt.nw.RealNwApi] (the real
 * Apple Network.framework binding), a [CoroutineScope] for the flow-forwarding
 * collectors, and a snapshot of the currently-open connection ids (so `destroy`
 * can gracefully disconnect everything). The JVM stores the runtime as an opaque
 * `COpaquePointer` — internally a `StableRef<NwBridgeRuntime>` — that roots the
 * runtime so K/N's GC won't reclaim it while the JVM still holds the pointer.
 *
 * Six of the seven `set*Callback` methods each start ONE collector on [scope] that
 * forwards a `RealNwApi` flow to the registered JVM cdecl callback. Exactly one
 * collector per flow preserves the single-collection contract of `RealNwApi`'s
 * `MutableSharedFlow`s (a second collector would duplicate delivery); two — the
 * `connectionViability` (#1507/#1509) and `connectionClosedState` (#1539) collectors —
 * both observe the ONE unified `connectionStates` `StateFlow<Map>` (a `StateFlow` permits
 * multiple collectors) and forward, respectively, its Viable/PathLost path-state changes
 * and its newly-latched Closed markers. The seventh forwards the outcome of each [NwBridgeRuntime.sendAsync].
 * Collectors start `UNDISPATCHED` so they subscribe synchronously before the
 * registering `nw_set_*` call returns — the JVM registers every callback before
 * it issues any start op, so no hot no-replay event is missed (subscribe-before-start).
 */
package us.tractat.kuilt.nw.bridge

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CFunction
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.cstr
import kotlinx.cinterop.invoke
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pin
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import us.tractat.kuilt.core.PumpVerdict
import us.tractat.kuilt.core.pumpIn
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.nw.CONNECTION_ID_PREFIX
import us.tractat.kuilt.nw.NwConnState
import us.tractat.kuilt.nw.NwConnectionId
import us.tractat.kuilt.nw.NwEndpoint
import us.tractat.kuilt.nw.NwLoopbackConfig
import us.tractat.kuilt.nw.NwPskMaterial
import us.tractat.kuilt.nw.NwSendFailedException
import us.tractat.kuilt.nw.RealNwApi

private val log = KotlinLogging.logger("us.tractat.kuilt.nw.bridge.NwBridgeRuntime")

/**
 * Stands between a forwarder and the JVM callback it calls, with one lock held for the length of each call.
 * So removing the callback waits for a call in flight, and no call can start after it. The lock being
 * reentrant is what makes that usable from inside the callback: on that thread the removal goes straight
 * through, where a join on the forwarder would wait for itself. A callback that hands the call to another
 * thread and blocks on it is not told apart, and hangs.
 */
private class CallbackGate<T>(private var callback: ((T) -> Unit)?) {
    private val lock = reentrantLock()

    fun deliver(item: T) = lock.withLock { callback?.invoke(item) }

    fun remove() = lock.withLock { callback = null }
}

/**
 * `(endpointId: char*, serviceName: char*) -> void` — the C signature of the
 * JNA-side `endpointFound` callback. K/N receives it as this `CPointer<CFunction<…>>`.
 */
@OptIn(ExperimentalForeignApi::class)
internal typealias EndpointFoundCb = CFunction<(CPointer<ByteVar>?, CPointer<ByteVar>?) -> Unit>

/**
 * `(connectionId: char*, endpointId: char*, serviceName: char*) -> void` — the
 * JNA-side `connectionOpened` callback. `endpointId`/`serviceName` are empty
 * strings for an inbound (host-role) connection with no dialled endpoint.
 */
@OptIn(ExperimentalForeignApi::class)
internal typealias ConnectionOpenedCb = CFunction<(CPointer<ByteVar>?, CPointer<ByteVar>?, CPointer<ByteVar>?) -> Unit>

/**
 * `(connectionId: char*, data: char*, len: int) -> void` — the JNA-side
 * `bytesReceived` callback. The data pointer is valid only for the duration of
 * the call; the JVM copies bytes out immediately.
 */
@OptIn(ExperimentalForeignApi::class)
internal typealias BytesReceivedCb = CFunction<(CPointer<ByteVar>?, CPointer<ByteVar>?, Int) -> Unit>

/**
 * `(connectionId: char*, reason: char*) -> void` — the JNA-side
 * `connectionClosed` callback. `reason` is empty when the close reason is `null`
 * (graceful); the JVM maps empty back to `null`.
 */
@OptIn(ExperimentalForeignApi::class)
internal typealias ConnectionClosedCb = CFunction<(CPointer<ByteVar>?, CPointer<ByteVar>?) -> Unit>

/**
 * `(connectionId: char*, reason: char*) -> void` — the JNA-side `connectionClosedState` callback (#1539).
 * The drop-tolerant native close STATE signal: fires once per newly-latched [NwConnState.Closed] entry in
 * [RealNwApi.connectionStates] (the unified monotone map). `reason` is empty for a graceful/`null` close
 * (the JVM maps empty back to `null`, as for [ConnectionClosedCb]). Unlike the lossy [ConnectionClosedCb]
 * event, the marker is sourced from the transport's authoritative monotone STATE, so it cannot be dropped.
 */
@OptIn(ExperimentalForeignApi::class)
internal typealias ConnectionClosedStateCb = CFunction<(CPointer<ByteVar>?, CPointer<ByteVar>?) -> Unit>

/**
 * `(connectionId: char*, viable: int) -> void` — the JNA-side `connectionViability` callback (#1507).
 * `viable` is `1` when the connection's path is up ([NwConnState.Viable]/`ready`) and `0` when it is lost
 * ([NwConnState.PathLost]/`ready → waiting`). Fires once per **per-connection path-state change** in
 * [RealNwApi.connectionStates]; the JVM applies each as a latest-wins delta into its own drop-tolerant map.
 * [NwConnState.Closed] entries are NOT signalled here — the JVM learns "closed" from [ConnectionClosedStateCb].
 */
@OptIn(ExperimentalForeignApi::class)
internal typealias ConnectionViabilityCb = CFunction<(CPointer<ByteVar>?, Int) -> Unit>

/**
 * `(sendId: long, result: int) -> void` — the JNA-side `sendCompleted` callback (#4368). It ends the
 * [NwBridgeRuntime.sendAsync] that was given `sendId`: `0` once the transport has taken the bytes, `<0` if it
 * did not.
 */
@OptIn(ExperimentalForeignApi::class)
internal typealias SendCompletedCb = CFunction<(Long, Int) -> Unit>

@OptIn(ExperimentalForeignApi::class)
internal class NwBridgeRuntime(private val api: RealNwApi) {

    /** P2P/Bonjour runtime — the default `nw_runtime_create` path. */
    constructor(psk: ByteArray, identity: ByteArray) : this(RealNwApi(NwPskMaterial(psk = psk, identity = identity)))

    /**
     * Direct-loopback runtime — the `nw_runtime_create_loopback` path. Binds an ephemeral
     * `127.0.0.1` listener and (as joiner) dials the host's real bound port over the shared
     * [loopback] rendezvous instead of discovering over Bonjour. This is the JVM↔JVM
     * `SeamConformanceSuite` path that proves the TLS-PSK link end-to-end through the real dylib.
     */
    constructor(psk: ByteArray, identity: ByteArray, loopback: NwLoopbackConfig)
        : this(RealNwApi(NwPskMaterial(psk = psk, identity = identity), loopback))

    internal val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())

    // Snapshot of the connections currently open, maintained by the connectionOpened/closed
    // forwarding collectors so [destroy] can gracefully disconnect all of them. Guarded by an
    // explicit lock — the forwarding collectors run on a real multi-threaded dispatcher.
    private val lock = reentrantLock()
    private val openConnections = mutableSetOf<NwConnectionId>()
    private val gates = mutableListOf<CallbackGate<*>>()

    // How each [sendAsync] ended, on its way to the callback. It holds at most one entry per send in flight.
    private val sendOutcomes = Channel<SendOutcome>(Channel.UNLIMITED)

    private class SendOutcome(val sendId: Long, val result: Int)

    /**
     * Starts one forwarder. `UNDISPATCHED` so it subscribes before the registering call returns. A failure
     * reaches only the log line, since no call is left to report it through; the one known to happen is a
     * second `bytesReceived` collector being refused, and without [pumpIn] that aborts the process.
     *
     * [body] makes at most one call into the JVM, since the gate is passed once per item. A snapshot of
     * [RealNwApi.connectionStates] can name several connections, so [closedChanges] and [viabilityChanges]
     * split it first: a destroy from inside the first call ends the rest.
     */
    private fun <T> forward(name: String, items: Flow<T>, body: (T) -> Unit) {
        val gate = CallbackGate(body)
        lock.withLock { gates += gate }
        items.pumpIn(
            scope = scope,
            onFailure = { phase, failure ->
                log.error(failure) { "nw.bridge.forwarder.failed forwarder=$name phase=$phase" }
                PumpVerdict.CONTINUE
            },
            name = "nw-bridge-$name",
            start = CoroutineStart.UNDISPATCHED,
        ) { item -> gate.deliver(item) }
    }

    fun setEndpointFoundCallback(cb: CPointer<EndpointFoundCb>) {
        forward("endpoint-found", api.endpointFound) { endpoint ->
            memScoped { cb.invoke(endpoint.id.cstr.ptr, endpoint.serviceName.cstr.ptr) }
        }
    }

    fun setConnectionOpenedCallback(cb: CPointer<ConnectionOpenedCb>) {
        forward("connection-opened", api.connectionOpened) { event ->
            lock.withLock { openConnections.add(event.connectionId) }
            // Empty strings for the inbound/host case (endpoint == null).
            val endpointId = event.endpoint?.id ?: ""
            val serviceName = event.endpoint?.serviceName ?: ""
            memScoped {
                cb.invoke(event.connectionId.value.cstr.ptr, endpointId.cstr.ptr, serviceName.cstr.ptr)
            }
        }
    }

    fun setBytesReceivedCallback(cb: CPointer<BytesReceivedCb>) {
        forward("bytes-received", api.bytesReceived) { event ->
            val bytes = event.bytes
            memScoped {
                if (bytes.isEmpty()) {
                    val empty = ByteArray(1).pin()
                    try {
                        cb.invoke(event.connectionId.value.cstr.ptr, empty.addressOf(0), 0)
                    } finally {
                        empty.unpin()
                    }
                } else {
                    bytes.usePinned { pinned ->
                        cb.invoke(event.connectionId.value.cstr.ptr, pinned.addressOf(0), bytes.size)
                    }
                }
            }
        }
    }

    fun setConnectionClosedCallback(cb: CPointer<ConnectionClosedCb>) {
        forward("connection-closed", api.connectionClosed) { event ->
            lock.withLock { openConnections.remove(event.connectionId) }
            val reason = event.reason ?: "" // empty ⇒ graceful/null on the JVM side
            memScoped { cb.invoke(event.connectionId.value.cstr.ptr, reason.cstr.ptr) }
        }
    }

    /**
     * Forwards the [NwConnState.Closed] entries of the unified [RealNwApi.connectionStates] STATE (#1522/#1539)
     * to the JVM as per-connection `(id, reason)` callbacks. [closedChanges] diffs each new map snapshot against
     * the previous one and fires the callback only for connections that became **newly [NwConnState.Closed]**
     * (Closed is monotone+dominant — once latched it never reverts — so a first-time Closed IS a new close).
     * Because it observes the transport's authoritative STATE rather than the lossy `connectionClosed` event, a
     * close can never be dropped in transit: the JVM bridge inherits the transport's own close set and uses it
     * as the drop-tolerant teardown authority, instead of re-deriving it from the droppable event. `reason` is
     * empty for a graceful/`null` close. FIFO-cap prunes of an old marker are NOT forwarded — closure is
     * terminal for the seam, so only a marker's *appearance* matters. Two collectors observe the one
     * [RealNwApi.connectionStates] `StateFlow` (permitted — a `StateFlow` supports multiple collectors, unlike
     * the single-collection event `SharedFlow`s); this one forwards Closed, [setConnectionViabilityCallback]
     * forwards Viable/PathLost.
     */
    fun setConnectionClosedStateCallback(cb: CPointer<ConnectionClosedStateCb>) {
        forward("connection-closed-state", closedChanges()) { (id, closed) ->
            val r = closed.reason ?: "" // empty ⇒ graceful/null on the JVM side
            memScoped { cb.invoke(id.value.cstr.ptr, r.cstr.ptr) }
        }
    }

    private fun closedChanges(): Flow<Pair<NwConnectionId, NwConnState.Closed>> = flow {
        var previous = emptyMap<NwConnectionId, NwConnState>()
        api.connectionStates.collect { current ->
            for ((id, st) in current) {
                if (st is NwConnState.Closed && previous[id] !is NwConnState.Closed) emit(id to st)
            }
            previous = current
        }
    }

    /**
     * Forwards the [NwConnState.Viable]/[NwConnState.PathLost] entries of the unified [RealNwApi.connectionStates]
     * STATE (#1509/#1539) to the JVM as per-connection `(id, viable)` callbacks (`1` = Viable, `0` = PathLost).
     * [viabilityChanges] diffs each new map snapshot against the previous one and fires only for connections whose
     * path state *changed* (a new key or a Viable↔PathLost flip). Because it observes the STATE flow,
     * intermediate transitions may coalesce under backpressure, but the LATEST value per connection is never
     * lost. [NwConnState.Closed] entries are NOT forwarded here — those are the teardown authority forwarded by
     * [setConnectionClosedStateCallback]; the JVM learns "closed" from that drop-tolerant path.
     */
    fun setConnectionViabilityCallback(cb: CPointer<ConnectionViabilityCb>) {
        forward("connection-viability", viabilityChanges()) { (id, viable) ->
            memScoped { cb.invoke(id.value.cstr.ptr, if (viable) 1 else 0) }
        }
    }

    fun setSendCompletedCallback(cb: CPointer<SendCompletedCb>) {
        forward("send-completed", sendOutcomes.receiveAsFlow()) { cb.invoke(it.sendId, it.result) }
    }

    private fun viabilityChanges(): Flow<Pair<NwConnectionId, Boolean>> = flow {
        var previous = emptyMap<NwConnectionId, NwConnState>()
        api.connectionStates.collect { current ->
            for ((id, st) in current) {
                if (previous[id] == st) continue
                when (st) {
                    NwConnState.Viable -> emit(id to true)
                    NwConnState.PathLost -> emit(id to false)
                    is NwConnState.Closed -> Unit // closure is forwarded by setConnectionClosedStateCallback
                }
            }
            previous = current
        }
    }

    suspend fun startListening(serviceName: String, serviceType: String): Unit =
        api.startListening(serviceName, serviceType)

    suspend fun stopListening(): Unit = api.stopListening()

    suspend fun startBrowsing(serviceType: String): Unit = api.startBrowsing(serviceType)

    suspend fun stopBrowsing(): Unit = api.stopBrowsing()

    // connect() uses only the endpoint id (RealNwApi looks it up in its own registry), so the
    // serviceName is irrelevant here — reconstruct the endpoint with an empty name.
    /** Returns the number of the dial, without waiting for it to open. */
    fun startConnect(endpointId: String): Int =
        api.startConnect(NwEndpoint(id = endpointId, serviceName = "")).value.removePrefix(CONNECTION_ID_PREFIX).toInt()

    suspend fun disconnect(connectionId: String): Unit = api.disconnect(NwConnectionId(connectionId))

    suspend fun send(connectionId: String, bytes: ByteArray): Unit = api.send(NwConnectionId(connectionId), bytes)

    /**
     * Give [bytes] to the transport and return without waiting for it to take them. The send-completed callback
     * is then called with [sendId], once, unless [destroy] comes first: it ends every callback, so the JVM must
     * end what is still waiting by itself.
     *
     * The bytes are handed over before this returns, on the caller's thread, so sends made in turn go out in turn.
     *
     * @throws NwSendFailedException if the connection is unknown or closed. No callback follows.
     */
    fun sendAsync(connectionId: String, bytes: ByteArray, sendId: Long) {
        val sending = api.startSend(NwConnectionId(connectionId), bytes)
        scope.launch {
            val result = try {
                sending.await()
                0
            } catch (_: NwSendFailedException) {
                -1
            }
            sendOutcomes.trySend(SendOutcome(sendId, result))
        }
    }

    /**
     * Graceful teardown: stop advertising/browsing, disconnect every still-open connection, cancel the
     * forwarding scope, then remove each callback, which waits for it if it is in flight. On return no
     * callback of this runtime is running or will run, so the JVM may release them. Runs on the caller's
     * (JNA) thread via [runBlocking]; each step is best-effort so a single failure never leaks the rest.
     *
     * The wait lasts as long as a callback in flight, and one can block: `BridgeNwApi`'s bytes callback
     * parks on a full staging channel, so its `close` cancels that channel before it destroys this runtime.
     *
     * A call from inside one of this runtime's callbacks cannot wait for that callback, so it waits only
     * for the rest, and that callback's own frames are still running when it returns. This is why it is a
     * gate and not the join `mc_browser_stop` uses.
     */
    fun destroy() {
        runBlocking {
            runCatchingCancellable { api.stopListening() }
            runCatchingCancellable { api.stopBrowsing() }
            val targets = lock.withLock { openConnections.toList() }
            for (id in targets) {
                runCatchingCancellable { api.disconnect(NwConnectionId(id.value)) }
            }
        }
        scope.cancel()
        lock.withLock { gates.toList() }.forEach { it.remove() }
    }
}
