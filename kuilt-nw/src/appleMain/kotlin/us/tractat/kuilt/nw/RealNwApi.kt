@file:OptIn(ExperimentalForeignApi::class)

package us.tractat.kuilt.nw

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.StableRef
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.asStableRef
import kotlinx.cinterop.convert
import kotlinx.cinterop.readBytes
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import platform.Network.NW_PARAMETERS_DEFAULT_CONFIGURATION
import platform.Network.nw_advertise_descriptor_create_bonjour_service
import platform.Network.nw_advertise_descriptor_set_txt_record_object
import platform.Network.nw_advertise_descriptor_t
import platform.Network.nw_browse_descriptor_create_bonjour_service
import platform.Network.nw_browse_descriptor_set_include_txt_record
import platform.Network.nw_browse_result_copy_endpoint
import platform.Network.nw_browse_result_copy_txt_record_object
import platform.Network.nw_browse_result_t
import platform.Network.nw_txt_record_access_key
import platform.Network.nw_txt_record_create_dictionary
import platform.Network.nw_txt_record_find_key_non_empty_value
import platform.Network.nw_txt_record_set_key
import platform.Network.nw_browser_cancel
import platform.Network.nw_browser_create
import platform.Network.nw_browser_set_browse_results_changed_handler
import platform.Network.nw_browser_set_queue
import platform.Network.nw_browser_start
import platform.Network.nw_browser_t
import platform.Network.nw_connection_cancel
import platform.Network.nw_connection_create
import platform.Network.nw_connection_receive
import platform.Network.nw_connection_send
import platform.Network.nw_connection_set_queue
import platform.Network.nw_connection_set_state_changed_handler
import platform.Network.nw_connection_start
import platform.Network.nw_connection_state_cancelled
import platform.Network.nw_connection_state_failed
import platform.Network.nw_connection_state_preparing
import platform.Network.nw_connection_state_ready
import platform.Network.nw_connection_state_t
import platform.Network.nw_connection_state_waiting
import platform.Network.nw_connection_t
import platform.Network.nw_content_context_create
import platform.Network.nw_endpoint_create_host
import platform.Network.nw_endpoint_get_bonjour_service_name
import platform.Network.nw_endpoint_t
import platform.Network.nw_error_get_error_code
import platform.Network.nw_error_get_error_domain
import platform.Network.nw_error_t
import platform.Network.nw_listener_cancel
import platform.Network.nw_listener_create
import platform.Network.nw_listener_get_port
import platform.Network.nw_listener_set_advertise_descriptor
import platform.Network.nw_listener_set_advertised_endpoint_changed_handler
import platform.Network.nw_listener_set_new_connection_handler
import platform.Network.nw_listener_set_queue
import platform.Network.nw_listener_set_state_changed_handler
import platform.Network.nw_listener_start
import platform.Network.nw_listener_state_cancelled
import platform.Network.nw_listener_state_failed
import platform.Network.nw_listener_state_ready
import platform.Network.nw_listener_state_waiting
import platform.Network.nw_listener_t
import platform.Network.nw_interface_get_name
import platform.Network.nw_interface_get_type
import platform.Network.nw_interface_type_cellular
import platform.Network.nw_interface_type_loopback
import platform.Network.nw_interface_type_other
import platform.Network.nw_interface_type_wifi
import platform.Network.nw_interface_type_wired
import platform.Network.nw_path_enumerate_interfaces
import platform.Network.nw_parameters_create_secure_tcp
import platform.Network.nw_parameters_set_include_peer_to_peer
import platform.Network.nw_parameters_t
import platform.Network.nw_path_get_status
import platform.Network.nw_path_get_unsatisfied_reason
import platform.Network.nw_path_is_constrained
import platform.Network.nw_path_is_expensive
import platform.Network.nw_path_monitor_cancel
import platform.Network.nw_path_monitor_create
import platform.Network.nw_path_monitor_set_queue
import platform.Network.nw_path_monitor_set_update_handler
import platform.Network.nw_path_monitor_start
import platform.Network.nw_path_monitor_t
import platform.Network.nw_path_status_satisfiable
import platform.Network.nw_path_status_satisfied
import platform.Network.nw_path_status_unsatisfied
import platform.Network.nw_path_t
import platform.Network.nw_path_unsatisfied_reason_cellular_denied
import platform.Network.nw_path_unsatisfied_reason_local_network_denied
import platform.Network.nw_path_unsatisfied_reason_not_available
import platform.Network.nw_path_unsatisfied_reason_vpn_inactive
import platform.Network.nw_path_unsatisfied_reason_wifi_denied
import platform.Network.nw_path_uses_interface_type
import platform.Network.nw_protocol_options_t
import platform.Network.nw_tls_copy_sec_protocol_options
import platform.Security.sec_protocol_options_add_pre_shared_key
import platform.darwin.DISPATCH_TIME_NOW
import platform.darwin.dispatch_after
import platform.darwin.dispatch_data_create
import platform.darwin.dispatch_data_t
import platform.darwin.dispatch_queue_create
import platform.darwin.dispatch_time
import us.tractat.kuilt.core.FabricAvailability
import us.tractat.kuilt.nw.cinterop.kuilt_nw_connection_receive

private val log = KotlinLogging.logger("us.tractat.kuilt.nw.RealNwApi")

/**
 * The Bonjour TXT-record key this fabric publishes its stable [PeerId] under (Option A, #1502). A
 * wire identifier shared only between kuilt peers — kept short (TXT keys are length-bounded). A
 * browser reads it back to key the discovered [NwEndpoint.id].
 */
internal const val TXT_KEY_PEER_ID: String = "pid"

/**
 * Milliseconds since this file was first touched — a **monotonic** process-local stamp for the
 * `at=` field on `nw.api.advertised-name` (#2420).
 *
 * A log record's own timestamp in the offline-first buffer is its *write* time, and writes happen on a
 * fixed cadence, so two events seconds apart can carry the same one. Ordering "was I renamed before or
 * after that dial?" therefore needs a stamp taken *at the event*. Monotonic rather than wall-clock
 * because the question is only ever about intervals within one process's trail, and a wall clock can
 * step backwards mid-session. Mirrors `NwSeam`'s `seamMonotonicMillis`; not injected because nothing
 * branches on it — it is printed and nothing more.
 */
private val apiMonotonicMillis: () -> Long = kotlin.time.TimeSource.Monotonic.markNow().let { origin ->
    { origin.elapsedNow().inWholeMilliseconds }
}

/**
 * In-process port rendezvous shared by a loopback host/joiner [RealNwApi] pair.
 *
 * The host binds an **ephemeral** listener (OS-assigned port) and, once that listener reaches
 * `ready`, publishes its REAL bound port into [hostPort]. The joiner `await`s [hostPort] before
 * synthesizing the `127.0.0.1:port` endpoint it dials. Because the listener owns its port
 * continuously — there is no pre-allocated number and no probe socket that is closed and rebound —
 * there is no TOCTOU window: the joiner always dials a port that is genuinely bound.
 */
internal class NwLoopbackRendezvous {
    /** Completed with the host listener's real bound port (host byte order) once it is `ready`. */
    val hostPort: CompletableDeferred<Int> = CompletableDeferred()
}

/**
 * Direct-loopback configuration for [RealNwApi] — the CI conformance path that bypasses Bonjour.
 *
 * Both sides bind an ephemeral `127.0.0.1` listener with no Bonjour advertise and share one
 * [rendezvous]. The HOST ([dial]` == false`) publishes its real bound port into the rendezvous on
 * listener `ready` and never dials. The JOINER ([dial]` == true`) `await`s the rendezvous, then
 * synthesizes and dials the host endpoint — the SAME [connect] path as a Bonjour-discovered peer.
 * This yields exactly one host↔joiner link over TLS-PSK on the loopback interface, driven by
 * `NwLoopbackConformanceTest`.
 */
internal class NwLoopbackConfig(
    val dial: Boolean,
    val rendezvous: NwLoopbackRendezvous,
)

/**
 * A decoded `nw_error` observed on a connection's FAILED (or path-lost WAITING) transition (#1560).
 *
 * [domain] is the raw `nw_error_domain_t` value (invalid=0/posix=1/dns=2/tls=3, matching the commonMain
 * `NW_ERROR_DOMAIN_*` numbering); [code] is the domain-specific error code — for a TLS-domain failure the
 * TLS alert / OSStatus that names WHY a handshake failed. Observability only, surfaced via
 * [RealNwApi.lastConnectionFailure]; it is not part of the [NwApi] fabric contract.
 */
internal data class NwConnectionFailure(
    val id: NwConnectionId,
    val domain: Int,
    val code: Int,
)

/**
 * The real Apple Network.framework binding behind [NwApi] — the appleMain (iOS/macOS)
 * counterpart of the JVM `FakeNwApi`. Advertises + browses over Bonjour and dials
 * discovered peers over `includePeerToPeer` (AWDL), securing every link with the
 * out-of-band-derived TLS-PSK ([NwPskMaterial]). Raw byte movement only — framing,
 * handshake, and mesh dedup live in `NwSeam`/`NwLoom` above.
 *
 * ## Two modes — peer-to-peer (default) and direct loopback
 * The default mode is P2P (Bonjour advertise + browse + `includePeerToPeer` over AWDL). A
 * second **loopback** mode ([NwLoopbackConfig], non-null [loopback]) binds a direct **ephemeral**
 * `127.0.0.1` listener and dials the host's REAL bound port (discovered via an in-process
 * [NwLoopbackRendezvous]) instead of discovering over Bonjour — the CI-runnable path that lets
 * `NwLoopbackConformanceTest` prove the TLS-PSK link on the macOS runner. Only [secureParams],
 * [startListening], and [startBrowsing] branch on the mode; the connection lifecycle
 * ([connect]/[retainAndStart]/[onState]/…) is shared verbatim — loopback just stores a host
 * endpoint in [endpointsById] and emits the matching [NwEndpoint], so [connect] dials it
 * through the identical path. The TLS-PSK block in [secureParams] is byte-for-byte identical in
 * both modes — securing the loopback link is the whole point of the CI proof. Loopback sets
 * `includePeerToPeer(false)` (it is exempt from Local Network Privacy and must not raise AWDL).
 *
 * ## The connection registry — the load-bearing part
 * Network.framework cancels any `nw_connection_t` whose last reference drops, so every live
 * connection is held by a **strong ref** in [connections], keyed by a minted [NwConnectionId].
 * The registry (plus the browse-result endpoint map and the listener/browser handles) is
 * guarded by a single [lock]. **No `nw_*` call is ever made while holding [lock]:** the NW
 * state/receive/new-connection handlers re-enter on the shared dispatch [queue], so calling
 * `nw_connection_*` under the lock would self-deadlock. Every operation takes the ref it needs
 * out of the map under the lock, releases the lock, and only then touches Network.framework.
 *
 * ## Close reasons via the `closing` flag
 * When *we* initiate a connection teardown ([disconnect]) we set the entry's
 * [ConnectionEntry.closing] flag before cancelling. The subsequent `cancelled` state then maps
 * to a graceful close (`NwConnectionClosed.reason == null`); a `failed` state, or a `cancelled`
 * we did not initiate, carries a non-null reason.
 *
 * ## Single-collection event flows — lossy for lifecycle, LOSSLESS for bytes
 * The four *event* flows ([endpointFound]/[connectionOpened]/[bytesReceived]/[connectionClosed]) are
 * each fed by exactly ONE callback source, so each is **single-collection**.
 *
 * The three **lifecycle** flows are lossy by design: the GCD handlers run off the dispatch queue (not a
 * coroutine), so they publish via [MutableSharedFlow.tryEmit] onto a buffered, no-replay flow, and a full
 * buffer DROPS the event (bounded backpressure — the known head-of-line concern for these event streams).
 * For [connectionClosed] a dropped event would strand a zombie peer, so it is backstopped by the
 * drop-tolerant [connectionStates] `Closed` STATE (see below); [endpointFound]/[connectionOpened] have no
 * such backstop, and are reconstructible by re-discovery.
 *
 * [bytesReceived] is **not** one of them (#2134). A byte stream is not drop-tolerant and nothing above
 * reconstructs it, so it is published losslessly by a cold drain that re-arms the transport only after the
 * chunk has been taken — see its KDoc. Two collectors there would *split* rather than duplicate the
 * stream, so single-collection is enforced with a check instead of left to convention.
 *
 * ## Lifecycle is drop-tolerant STATE, not just an event (#1509/#1522/#1539)
 * [connectionStates] is the ONE drop-tolerant per-connection [NwConnState] signal, unifying the former
 * separate viability and closed-markers maps. It is a [MutableStateFlow] keyed by [NwConnectionId]:
 *  - each `ready`/`waiting` transition atomically updates the entry to [NwConnState.Viable]/[NwConnState.PathLost]
 *    via [setViability] (a CAS `update{}`, safe from the GCD queue); a connection's path is a *level*, so
 *    intermediate transitions may coalesce under backpressure but the LATEST value is never lost — a dropped
 *    recovery can never strand the seam's grace timer (a spurious tear) and a dropped loss can never leave a
 *    zombie peer;
 *  - a close latches [NwConnState.Closed] via [markClosed] (a MONOTONE, terminal marker: id → reason) BEFORE
 *    the lossy `connectionClosed` tryEmit, so the seam reconciles the closure whether or not the event
 *    survives. Closed is **dominant** — [setViability] refuses to overwrite it — so a late `ready`/`waiting`
 *    for a closed id cannot revert it and a closure can never be conflated away (the failure mode a boolean
 *    live-set would recreate under the same starvation that drops the event). Closed entries only appear until
 *    the FIFO cap ([CLOSED_RETENTION_CAP]) prunes the oldest.
 */
internal class RealNwApi(
    private val pskMaterial: NwPskMaterial,
    private val loopback: NwLoopbackConfig? = null,
) : NwBrowseApi {

    /**
     * The service name the latest [startListening] asked to advertise, or `null` before the first. `NwLoom`
     * advertises the peer id its session presents as that name (ADR-005), so this is the peer id this api
     * publishes in its TXT record, and the `self=` its log lines carry.
     *
     * It is taken per listen rather than fixed at construction because the id belongs to the session, not
     * the device: a loom weaving a session as a chosen id (#3954) must not publish its own id beside it.
     */
    private val advertising = atomic<String?>(null)

    private val queue = dispatch_queue_create("us.tractat.kuilt.nw", null)

    private val _endpointFound = MutableSharedFlow<NwEndpoint>(extraBufferCapacity = EVENT_BUFFER)
    private val _endpointLost = MutableSharedFlow<NwEndpoint>(extraBufferCapacity = EVENT_BUFFER)
    private val _endpointChanges = MutableSharedFlow<NwEndpointChange>(extraBufferCapacity = ENDPOINT_CHANGE_BUFFER)
    private val _connectionOpened = MutableSharedFlow<NwConnectionOpened>(extraBufferCapacity = EVENT_BUFFER)
    private val _connectionClosed = MutableSharedFlow<NwConnectionClosed>(extraBufferCapacity = EVENT_BUFFER)

    // The receive hand-off (#2134). [onReceiveComplete] runs on a serial GCD queue from a pure-C block and
    // cannot suspend, so it deposits the completion here and RETURNS WITHOUT RE-ARMING; the [bytesReceived]
    // drain does the suspending publish and only then calls [receiveLoop]. UNLIMITED is bounded by the
    // TRANSPORT, not by hope: at most one `nw_connection_receive` is outstanding per connection (the only
    // arming sites are the first `ready`, a `waiting → ready` restart of a loop that had stopped, the
    // transient backoff, and the drain), so this holds at most one entry per live connection — and, while
    // nothing is collecting, exactly one, because nothing re-arms.
    private val receiveCompletions = Channel<ReceiveCompletion>(Channel.UNLIMITED)

    // Single-collection latch for [bytesReceived] (see its KDoc): the drain consumes [receiveCompletions],
    // so a second concurrent collector would SPLIT the byte stream between the two — silently interleaving
    // one connection's chunks across two framers. Fail loudly instead.
    private val bytesCollected = atomic(false)

    // Per-connection LATEST lifecycle state, as the ONE drop-tolerant STATE signal (#1539) unifying the former
    // separate viability (#1509) and closed-markers (#1522) maps. A `ready`/`waiting` transition atomically
    // updates the entry to [NwConnState.Viable]/[NwConnState.PathLost] via [MutableStateFlow.update] (a CAS,
    // safe from the GCD queue); a close latches [NwConnState.Closed] (monotone + dominant). The seam reconciles
    // the latest map value. Because the latest value per connection is never lost (only intermediate viability
    // transitions coalesce) and Closed is dominant, a recovery can never strand the seam's grace timer, a loss
    // can never leave a zombie peer, and a close can never be conflated away — the failure modes of a lossy event.
    private val _connectionStates = MutableStateFlow<Map<NwConnectionId, NwConnState>>(emptyMap())

    // FIFO of connIds latched Closed in [_connectionStates], guarded by [lock], for the [CLOSED_RETENTION_CAP] prune.
    private val closedOrder = ArrayDeque<NwConnectionId>()

    // Live device network path (#1541), driven by an `nw_path_monitor` started lazily on first [pathState] read.
    // Latest-value STATE (not a lossy event) so a late subscriber always sees the current path; `null` until the
    // monitor delivers its first update. The seam folds this into its live capability.
    private val _pathState = MutableStateFlow<NwPathState?>(null)

    // The inbound listener's LATEST state (#2449). Before this, a listener that failed had NO surface at
    // all: startListening returns Unit, the verdict arrives later on [queue], and the discarded `nw_error_t`
    // meant even the log could only GUESS at the cause. Latest-value STATE, like _pathState — "is my
    // listener up?" is a level, and a late subscriber must see the current answer rather than miss the edge.
    private val _listenerState = MutableStateFlow<NwListenerState>(NwListenerState.Unknown)

    // What this device is ACTUALLY advertising over Bonjour (#2420), as reported by
    // `nw_listener_set_advertised_endpoint_changed_handler`. `null` until the OS reports one.
    //
    // This is not the name [startListening] was asked for. mDNS resolves an instance-name collision by
    // renaming the later advertiser — `alice` → `alice (2)` — and reports it here, asynchronously, after the
    // listener is up. Nothing was wired to this handler at all before #2420, so a device NEVER logged its
    // own rename: in the 2026-08-15 two-phone session the rename landed 6 s after the fatal dial and was
    // recoverable only from the OTHER handset's capture. Latest-value STATE, guarded by the same
    // [listenGeneration] filter as [_listenerState] so a superseded listener's late callback cannot publish
    // over its successor's name.
    private val _advertisedName = MutableStateFlow<String?>(null)

    // Which listener generation may publish into [_listenerState] — GUARDED BY [lock], along with every
    // read and write of [_listenerState] itself.
    //
    // A superseded listener can still deliver a queued `failed` after the swap, and the start→swap window
    // leaves a live listener able to report before it is recorded; without a generation filter either would
    // publish the DEAD listener's failure over the successor's state, and the supervisor would chase a
    // failure that had already been fixed. A monotone counter rather than comparing `nw_listener_t` refs:
    // identity of an ObjC handle across two Kotlin/Native wrappers is not something to bet a retry loop on.
    //
    // Why [lock] and not an atomic: the filter is a CHECK-THEN-ACT (compare the generation, then publish),
    // and an atomic counter makes only the counter safe, not the pair. Split, the GCD queue can pass the
    // check with generation N, [startListening] can then bump to N+1 and publish `Starting`, and the stale
    // write lands afterwards — publishing exactly what the guard exists to prevent. The two steps must be
    // one critical section. Same discipline as [markClosed]: a plain publish under the lock, no `nw_*` call
    // and no suspend inside it.
    private var listenGeneration: Long = 0L

    // The single lazily-started `nw_path_monitor`, guarded by [lock] (its `nw_*` calls run OUTSIDE the lock, like
    // the listener/browser handles). `null` until [ensurePathMonitor] starts it; nulled by [cancelPathMonitor].
    private var pathMonitor: nw_path_monitor_t? = null

    // Start-once latch for the path monitor: the CAS winner creates+starts it exactly once, so no `nw_*` call is
    // needed under [lock] to serialize starts (the repo's no-nw_*-under-lock discipline).
    private val pathMonitorStarted = atomic(false)

    // #1618 Track A device-path self-loss edge state (guarded by [lock]): whether the LAST device path update was
    // `unsatisfied`, and the connIds we demoted to PathLost on that down-edge — so the matching recovery restores
    // exactly those (and only those) to Viable, never reverting a connection lost by its own `waiting` transition.
    private var devicePathUnsatisfied = false
    private val devicePathLostConns = mutableSetOf<NwConnectionId>()

    override val endpointFound: Flow<NwEndpoint> = _endpointFound.asSharedFlow()
    override val endpointLost: Flow<NwEndpoint> = _endpointLost.asSharedFlow()

    /** In browser order: every browse callback runs on the serial [queue], and publishes before it returns. */
    override val endpointChanges: Flow<NwEndpointChange> = _endpointChanges.asSharedFlow()
    override val connectionOpened: Flow<NwConnectionOpened> = _connectionOpened.asSharedFlow()
    override val connectionClosed: Flow<NwConnectionClosed> = _connectionClosed.asSharedFlow()

    /**
     * The inbound byte stream — **lossless, and the flow-control valve for the whole receive path** (#2134).
     *
     * Unlike the three lifecycle event flows beside it, this is a byte stream: nothing above reconstructs a
     * gap, and a length-prefixed reader cannot resynchronize after one, so a single dropped chunk misparses
     * **every subsequent byte on that connection**. It is therefore the one flow that is not published with a
     * lossy [MutableSharedFlow.tryEmit]. Instead it is a **cold drain** of [receiveCompletions]:
     *
     *  1. the GCD/C completion ([onReceiveComplete]) copies the chunk out, stages it, and returns —
     *     **it does not re-arm**;
     *  2. this drain publishes the chunk with a *suspending* `emit`, and only once that returns does it call
     *     [receiveLoop] to arm the next receive.
     *
     * So the thing that fills when a consumer falls behind is the peer's own NW/TCP send window — where
     * backpressure belongs — rather than a buffer of ours that silently discards. [buffer] keeps
     * [BYTES_BUFFER] chunks of pipelining slack (the same slack the old `MutableSharedFlow` had, minus the
     * drops): the drain runs ahead of the collector up to that depth and then suspends.
     *
     * **Single-collection, enforced.** The drain *consumes* the completion channel, so a second concurrent
     * collector would split the stream rather than duplicate it — one connection's chunks interleaved across
     * two framers. A second collection therefore throws rather than corrupting silently.
     *
     * **Cold on purpose.** Nothing is armed and no coroutine is rooted until someone collects, so
     * `RealNwApi` stays GC-collectable when its seam is dropped (the appleMain half of the GC-parity
     * contract the JVM bridge reproduces with a `Cleaner`). While nobody collects, at most one completion
     * per connection is staged and the transport is simply never asked for more.
     */
    override val bytesReceived: Flow<NwBytesReceived> = flow {
        check(bytesCollected.compareAndSet(expect = false, update = true)) {
            "NwApi.bytesReceived is single-collection: a second collector would SPLIT the byte stream, " +
                "interleaving one connection's chunks across two framers. Fan out with shareIn instead."
        }
        try {
            for (completion in receiveCompletions) {
                completion.bytes?.let { emit(NwBytesReceived(completion.id, it)) }
                resumeReceiving(completion)
            }
        } finally {
            bytesCollected.value = false
        }
    }.buffer(BYTES_BUFFER)
    override val connectionStates: StateFlow<Map<NwConnectionId, NwConnState>> = _connectionStates.asStateFlow()

    override val listenerState: StateFlow<NwListenerState> = _listenerState.asStateFlow()

    override val advertisedName: StateFlow<String?> = _advertisedName.asStateFlow()

    private val pathStateFlow: StateFlow<NwPathState?> = _pathState.asStateFlow()

    /**
     * The device's live network path (#1541). Starts the `nw_path_monitor` lazily on first read (so a binding
     * that never reports capability — e.g. an inert-connection unit test — spins up no OS monitor), then reports
     * every `nw_path_monitor` update as latest-value STATE. Cancel via [cancelPathMonitor] at teardown so the
     * monitor's queue callback does not outlive the binding (tests MUST cancel it; production holds it for the
     * fabric's lifetime, there being no `NwApi` close hook).
     */
    override val pathState: StateFlow<NwPathState?>
        get() {
            ensurePathMonitor()
            return pathStateFlow
        }

    /**
     * Latch [id]'s close into [connectionStates] as [NwConnState.Closed] with [reason] (`null` = graceful) —
     * the drop-tolerant, terminal, monotone+dominant close STATE (#1522/#1539). Under [lock] (no `nw_*`/suspend
     * call — matches the seam-wide discipline; the caller [closeConnection] already released the connection
     * ref): append to the FIFO, prune the oldest past [CLOSED_RETENTION_CAP], then publish the latest map via a
     * CAS `update{}`. Bypasses the lossy `connectionClosed` tryEmit entirely. Because [setViability] refuses to
     * overwrite a `Closed` entry, this latch is dominant: a late `ready`/`waiting` for a closed id is ignored.
     *
     * **Cap-prune caveat (bounded, seam-harmless).** Once an id's `Closed` entry has been FIFO-pruned past
     * [CLOSED_RETENTION_CAP], a *very*-late [setViability] for that same id would find no `Closed` guard and
     * could write a `Viable` entry that nothing later removes. This is the same class as the existing
     * pruned-before-observed cap risk, and it is harmless to the seam: by the time an id is that stale the
     * connection is long torn and tombstoned (not in `conns`), so a spurious `Viable` never arms a grace timer
     * nor resurrects a peer. The cap is sized far above the in-flight reorder window so this cannot happen in practice.
     */
    private fun markClosed(id: NwConnectionId, reason: String?) {
        lock.withLock {
            closedOrder.addLast(id)
            if (closedOrder.size > CLOSED_RETENTION_CAP) {
                // Hoist the FIFO mutation OUT of the CAS lambda: `update{}` may re-run its lambda on
                // contention, and a `removeFirst()` inside it would pop twice while removing one — the
                // correctness must be local, not emergent from the surrounding lock (repo policy).
                val evicted = closedOrder.removeFirst()
                _connectionStates.update { it - evicted }
            }
            _connectionStates.update { it + (id to NwConnState.Closed(reason)) }
        }
    }

    /**
     * Publish [id]'s LATEST path state (#1509/#1539): `ready` ⇒ [NwConnState.Viable], `waiting` ⇒
     * [NwConnState.PathLost]. **Closed-dominance:** if the entry is already [NwConnState.Closed] this is a
     * no-op — a late viability change for a terminally-closed connection must never revert it to a live state
     * (the terminal-closed-wins-over-late-viability latch, #1522). The `is Closed` check runs INSIDE the CAS
     * `update{}` lambda, so it re-evaluates on retry: a [markClosed] that lands mid-CAS still wins.
     */
    private fun setViability(id: NwConnectionId, viable: Boolean) {
        _connectionStates.update { cur ->
            if (cur[id] is NwConnState.Closed) cur // terminal Closed dominates — never revert to a live state
            else cur + (id to if (viable) NwConnState.Viable else NwConnState.PathLost)
        }
    }

    // The LATEST decoded nw_error observed on a FAILED (or path-lost WAITING) transition (#1560). Kept as
    // drop-tolerant STATE so a test — or a diagnostic reader — can inspect the last handshake/link failure's
    // domain+code without racing the info-level log. Null until the first error-bearing transition.
    private val _lastConnectionFailure = MutableStateFlow<NwConnectionFailure?>(null)

    /**
     * Test/diagnostic window onto the last decoded connection failure (#1560): the [NwConnectionId], the raw
     * `nw_error_domain_t` (invalid=0/posix=1/dns=2/tls=3, mirroring [NW_ERROR_DOMAIN_TLS] et al.) and the
     * domain-specific `code` — for a TLS-domain failure the TLS alert / OSStatus. Not part of the fabric
     * contract — for observability only; do not build behaviour on it.
     */
    internal val lastConnectionFailure: StateFlow<NwConnectionFailure?> = _lastConnectionFailure.asStateFlow()

    /**
     * Decode [error] (if present) into its (domain, code) primitives and record it via [captureFailure].
     * Mirrors the receive-path shim's numbering (nwshim.def: invalid=0/posix=1/dns=2/tls=3) so a FAILED /
     * path-lost WAITING transition is logged with the SAME vocabulary as [handleReceiveError] (#1560). No-op
     * when [error] is null (a graceful/quiet transition), so the close semantics are behaviorally unchanged.
     */
    private fun recordFailure(id: NwConnectionId, error: nw_error_t?, phase: String) {
        if (error == null) return
        val domain = nw_error_get_error_domain(error).toInt()
        val code = nw_error_get_error_code(error)
        captureFailure(id, domain, code, phase)
    }

    /**
     * Log (info) and record the decoded connection-failure [domain]/[code] for [id] observed in [phase]
     * (`FAILED`/`WAITING`). Split from [recordFailure] so the capture+log plumbing is unit-testable with
     * injected primitives (no synthesizable real `nw_error_t`) via [driveFailureForTest] (#1560).
     */
    private fun captureFailure(id: NwConnectionId, domain: Int, code: Int, phase: String) {
        log.info { "nw.api.state.error id=${id.value} $phase nw_error domain=${nwErrorDomainName(domain)}($domain) code=$code" }
        _lastConnectionFailure.value = NwConnectionFailure(id, domain, code)
    }

    /**
     * Start the single `nw_path_monitor` exactly once (#1541). The [pathMonitorStarted] CAS elects one starter,
     * so no `nw_*` call runs under [lock] to serialize starts. The update handler fires on the shared [queue] and
     * publishes the latest [NwPathState] (a thread-safe `MutableStateFlow.value` write, like the viability path).
     * The handle is stashed under [lock] (a plain store, no `nw_*` under the lock) for [cancelPathMonitor]; start
     * runs OUTSIDE the lock, mirroring the listener/browser swap discipline.
     */
    private fun ensurePathMonitor() {
        if (!pathMonitorStarted.compareAndSet(expect = false, update = true)) return
        val monitor = nw_path_monitor_create()
        if (monitor == null) {
            // Could not create — let a later reader retry rather than latch a dead "started" state.
            pathMonitorStarted.value = false
            log.debug { "nw.path.monitor.create-failed" }
            return
        }
        nw_path_monitor_set_queue(monitor, queue)
        nw_path_monitor_set_update_handler(monitor) { path ->
            val state = readPath(path)
            // #1618 Commit 1 (instrumentation): log EVERY device-path update — status, interface types, and the
            // unsatisfied reason — at info so the morning airplane-toggle can measure the path-unsatisfied latency
            // (identities+state, never sizes). Previously this handler logged nothing, silently discarding the one
            // fast local signal a radios-off drop produces.
            log.info {
                "nw.path.update status=${state.status} interfaces=${state.interfaces} " +
                    "reason=${state.unsatisfiedReason} expensive=${state.isExpensive} constrained=${state.isConstrained}"
            }
            _pathState.value = state
            onDevicePathState(state)
        }
        lock.withLock { pathMonitor = monitor }
        nw_path_monitor_start(monitor)
        log.debug { "nw.path.monitor.started" }
    }

    /**
     * Cancel the `nw_path_monitor` and drop the handle (#1541). Idempotent. The `nw_path_monitor_cancel` call runs
     * OUTSIDE [lock] (no `nw_*` under the lock). Tests MUST call this at teardown so the monitor's queue callback
     * does not outlive the shared K/N test process; production has no `NwApi` close hook, so the monitor lives for
     * the binding's lifetime (a single, cheap device-path observer).
     */
    internal fun cancelPathMonitor() {
        val doomed = lock.withLock { pathMonitor.also { pathMonitor = null } } ?: return
        nw_path_monitor_cancel(doomed)
        log.debug { "nw.path.monitor.cancelled" }
    }

    /**
     * #1618 Track A — fast self-detection of a radios-off drop. When the device's `NWPathMonitor` reports the
     * path is **unsatisfied** (airplane mode / all radios off), drive EVERY live connection to
     * [NwConnState.PathLost] via [setViability]`(false)`, so the seam self-observes the loss near its #1478
     * grace window instead of only inferring it from the peer's 15 s silence 15–75 s later.
     *
     * ## Reuses the #1478 grace — deliberately NOT an immediate tear
     * `NWPathMonitor` fires `unsatisfied` on every transient path reshuffle (a brief total-loss blip). Marking a
     * connection [NwConnState.PathLost] arms the seam's existing `wovenPathGrace` timer, NOT an eviction: a device
     * path that returns to satisfied within the grace restores viability (below) and the tear never fires —
     * false-positive-safe by construction. Detection latency ≈ the grace (tunable), not ~1 s.
     *
     * ## Down-edge / up-edge, restoring only what we demoted
     * On the satisfied→unsatisfied EDGE we snapshot the live connIds and demote them, remembering the set in
     * [devicePathLostConns]. On the unsatisfied→satisfied EDGE we restore exactly those to [NwConnState.Viable]
     * (the [setViability] Closed-dominance guard leaves any that closed meanwhile terminal), so a device-path blip
     * is a net no-op and we never revert a connection that lost its OWN path via `waiting`. Reads `connections`
     * under [lock]; [setViability] (a [MutableStateFlow] CAS, no `nw_*` call) runs OUTSIDE it.
     *
     * ## Coverage limit
     * This catches **airplane mode / all radios off**, where the whole device path goes unsatisfied. It does NOT
     * catch walking a single peer out of AWDL range while another interface stays up (e.g. cellular): the device
     * path stays *satisfied*, so no unsatisfied edge fires. That case is still governed by the connection's own
     * `ready→waiting` (#1478) or the peer-silence timeout above the seam.
     */
    private fun onDevicePathState(state: NwPathState) {
        val unsatisfied = state.status == NwPathStatus.Unsatisfied
        var demote: List<NwConnectionId> = emptyList()
        var restore: List<NwConnectionId> = emptyList()
        lock.withLock {
            when {
                unsatisfied && !devicePathUnsatisfied -> {
                    devicePathUnsatisfied = true
                    demote = connections.keys.toList()
                    devicePathLostConns.clear()
                    devicePathLostConns.addAll(demote)
                }
                !unsatisfied && devicePathUnsatisfied -> {
                    devicePathUnsatisfied = false
                    restore = devicePathLostConns.toList()
                    devicePathLostConns.clear()
                }
            }
        }
        for (id in demote) setViability(id, viable = false)
        for (id in restore) setViability(id, viable = true)
        if (demote.isNotEmpty()) {
            log.info {
                "nw.path.self-loss device-path unsatisfied → setViability(false) for ${demote.size} live conn(s) " +
                    "${demote.map { it.value }} (#1478 grace governs the tear)"
            }
        }
        if (restore.isNotEmpty()) {
            log.info {
                "nw.path.self-recover device-path satisfied → setViability(true) restoring ${restore.size} conn(s) " +
                    "${restore.map { it.value }}"
            }
        }
    }

    /** Read an `nw_path_t` snapshot into a platform-neutral [NwPathState] (#1541). Pure — no `nw_*` mutation. */
    private fun readPath(path: nw_path_t?): NwPathState {
        if (path == null) {
            return NwPathState(NwPathStatus.Invalid, emptySet(), isExpensive = false, isConstrained = false, unsatisfiedReason = null)
        }
        val status = when (nw_path_get_status(path)) {
            nw_path_status_satisfied -> NwPathStatus.Satisfied
            nw_path_status_satisfiable -> NwPathStatus.Satisfiable
            nw_path_status_unsatisfied -> NwPathStatus.Unsatisfied
            else -> NwPathStatus.Invalid
        }
        val interfaces = buildSet {
            if (nw_path_uses_interface_type(path, nw_interface_type_cellular)) add(NwInterfaceType.Cellular)
            if (nw_path_uses_interface_type(path, nw_interface_type_wired)) add(NwInterfaceType.Wired)
            if (nw_path_uses_interface_type(path, nw_interface_type_loopback)) add(NwInterfaceType.Loopback)
            if (nw_path_uses_interface_type(path, nw_interface_type_other)) add(NwInterfaceType.Other)
            // Wi-Fi (#1554): nw_path_uses_interface_type collapses infra Wi-Fi and AWDL into one `wifi` type, so
            // enumerate the path's interfaces and split each Wi-Fi one by BSD name (classifyWifiInterface). This
            // recovers WifiLan vs WifiDirect, which then drives the seam's live capability roles.
            if (nw_path_uses_interface_type(path, nw_interface_type_wifi)) addAll(wifiInterfaceTypes(path))
        }
        val reason = if (status == NwPathStatus.Unsatisfied) {
            when (nw_path_get_unsatisfied_reason(path)) {
                nw_path_unsatisfied_reason_cellular_denied -> NwUnsatisfiedReason.CellularDenied
                nw_path_unsatisfied_reason_wifi_denied -> NwUnsatisfiedReason.WifiDenied
                nw_path_unsatisfied_reason_local_network_denied -> NwUnsatisfiedReason.LocalNetworkDenied
                nw_path_unsatisfied_reason_vpn_inactive -> NwUnsatisfiedReason.VpnInactive
                nw_path_unsatisfied_reason_not_available -> NwUnsatisfiedReason.NotAvailable
                else -> NwUnsatisfiedReason.Unknown
            }
        } else {
            null
        }
        return NwPathState(status, interfaces, nw_path_is_expensive(path), nw_path_is_constrained(path), reason)
    }

    /**
     * The Wi-Fi [NwInterfaceType]s present on [path] (#1554), split infra vs peer-to-peer by BSD interface name.
     * `nw_path_enumerate_interfaces` invokes its block SYNCHRONOUSLY for each interface (it returns before the
     * enumerate call completes — no async callback outliving this frame, unlike the receive hot path, so no
     * StableRef/shim is needed). Each Wi-Fi-type interface is classified by [classifyWifiInterface] over its
     * `nw_interface_get_name` (`en0` ⇒ WifiLan, `awdl0`/`llw0` ⇒ WifiDirect). A path may carry both at once, so
     * the result is a set. Fallback: if the path reports Wi-Fi usage but enumeration surfaces no Wi-Fi interface
     * (a name we cannot classify), conservatively return [NwInterfaceType.WifiLan] — never over-claim AWDL.
     */
    private fun wifiInterfaceTypes(path: nw_path_t): Set<NwInterfaceType> {
        val types = mutableSetOf<NwInterfaceType>()
        nw_path_enumerate_interfaces(path) { iface ->
            if (nw_interface_get_type(iface) == nw_interface_type_wifi) {
                types.add(classifyWifiInterface(nw_interface_get_name(iface)?.toKString()))
            }
            true
        }
        return types.ifEmpty { setOf(NwInterfaceType.WifiLan) }
    }

    /**
     * One live connection: its strong-ref'd handle, the dialled endpoint (null inbound), the
     * local-close flag, and [wasReady] — set the first time the connection reaches `ready`.
     * [wasReady] gates two things (#1478): (1) a `ready → waiting` transition emits a viability-lost
     * signal only if the connection HAD been ready (excludes normal initial-dial `preparing → waiting`
     * churn); (2) `connectionOpened` + the receive loop are started only on the FIRST `ready`, so a
     * `waiting → ready` recovery does not double-arm a second receive loop / duplicate the handshake.
     *
     * The receive-error split (#1479) adds four more fields:
     *  - [viable] — is the path CURRENTLY up (`ready`, not path-lost `waiting`)? Set `true` on every
     *    `ready`, `false` on a `ready → waiting` loss. A transient receive error re-arms only while
     *    [viable]; while not viable it stops and lets #1478's grace timer govern.
     *  - [receiveRetries] — transient-retry budget consumed since the last healthy receive (reset to 0
     *    on any successful chunk). Exhausting it WHILE viable escalates to a terminal close.
     *  - [receiveStoppedForRecovery] — a transient error stopped the loop while the path was down; the
     *    `waiting → ready` recovery re-arms the loop iff this is set (never double-arming a live loop).
     *  - [failedEscalation]/[failReason] — set by [escalateClose] before it cancels, so the resulting
     *    `cancelled` handler maps to `closeConnection(failed = true)` with [failReason] — preserving
     *    "`onState` is the sole ref-drop site" while surfacing a non-graceful `receive:<code>` reason.
     */
    private class ConnectionEntry(
        val connection: nw_connection_t,
        val endpoint: NwEndpoint?,
        var closing: Boolean = false,
        var wasReady: Boolean = false,
        var viable: Boolean = false,
        var receiveRetries: Int = 0,
        var receiveStoppedForRecovery: Boolean = false,
        var failedEscalation: Boolean = false,
        var failReason: String? = null,
    ) {
        /** Handed to `nw_connection_send`, and neither taken nor refused yet. */
        val sends = mutableSetOf<NwSendInFlight>()

        /** Take every send in flight out, for the caller to fail OUTSIDE [lock]: resuming a sender can run its code. */
        fun takeSends(): List<NwSendInFlight> = sends.toList().also { sends.clear() }
    }

    /** The action a transient receive error resolves to (decided under [lock], acted on outside it). */
    private enum class TransientAction { Gone, StopUntilRecovery, Escalate, Retry }

    // Guards [connections], [endpointsById], [listener], and [browser]. NO nw_* call runs under it.
    private val lock = reentrantLock()
    private val connections = mutableMapOf<NwConnectionId, ConnectionEntry>()
    private val endpointsById = mutableMapOf<String, nw_endpoint_t>()
    private var listener: nw_listener_t? = null
    private var browser: nw_browser_t? = null

    // Which of the two roles have been started and not stopped. Guarded by [lock].
    private var listening = false
    private var browsing = false

    private val connectionCounter = atomic(0L)

    override fun availability(): FabricAvailability = FabricAvailability.Available

    /**
     * Test-only window into the strong-ref connection registry: how many `nw_connection_t` handles
     * this binding is currently holding alive. Reads only [connections] (the sole leak surface — the
     * single ref-drop site is [closeConnection]); the listener/browser handles are separate. Used by
     * `NwConnectionDrainTest` to prove the registry drains to empty on seam close (no leaked
     * connection). Not part of the fabric contract — do not build behaviour on it.
     */
    internal fun liveConnectionCount(): Int = lock.withLock { connections.size }

    /** Test-only: how many sends Network.framework has been given and has not yet taken or refused. */
    internal fun sendsInFlight(): Int = lock.withLock { connections.values.sumOf { it.sends.size } }

    /**
     * Test-only: register an INERT connection entry ([endpoint], `wasReady=false`) and return its id.
     * The `nw_connection` is created but **never started, never queued, and never receives** — it is a
     * pure registry token, so nothing arms an async GCD callback that could outlive the test (an armed
     * `receiveLoop` on a started connection leaks a completion that fires later and aborts the shared
     * K/N test process). `NwConnectionViabilityTest` drives the observable `ready`/`waiting` emission
     * logic via [driveReadyTransitionForTest]/[driveWaitingForTest] — neither touches the connection —
     * to prove the #1478 viability mapping and the first-ready double-arm guard with no live socket.
     * Not part of the fabric contract — do not build behaviour on it.
     */
    internal fun registerInertConnectionForTest(endpoint: NwEndpoint?): NwConnectionId {
        val ep = nw_endpoint_create_host(LOOPBACK_HOST, "1")
        val connection = nw_connection_create(ep, secureParams()) ?: error("test connection create failed")
        val id = NwConnectionId("nw-test-${connectionCounter.incrementAndGet()}")
        lock.withLock { connections[id] = ConnectionEntry(connection, endpoint) }
        return id
    }

    /** Test-only: drive the observable half of a synthetic `ready` for [id]; returns whether it was the FIRST ready. */
    internal fun driveReadyTransitionForTest(id: NwConnectionId): Boolean = emitReadyTransition(id)

    /** Test-only: drive a synthetic `waiting` for [id] ([onWaiting]'s viability mapping — no `nw_*` call). */
    internal fun driveWaitingForTest(id: NwConnectionId) = onWaiting(id)

    /**
     * Test-only (#1539): drive a LATE [setViability] for [id] directly, bypassing the `connections`-entry
     * gate that [driveReadyTransitionForTest]/[driveWaitingForTest] require — so a test can prove the
     * Closed-dominance latch: a viability update for a connection already latched [NwConnState.Closed] must be
     * ignored (terminal-closed-wins-over-late-viability). Not part of the fabric contract.
     */
    internal fun driveSetViabilityForTest(id: NwConnectionId, viable: Boolean) = setViability(id, viable)

    /**
     * Test-only: drive the failure-capture path for [id] with injected [domain]/[code], exercising the exact
     * production [captureFailure] plumbing a FAILED/WAITING transition runs — but bypassing the real
     * `nw_error_t` decode (no `nw_error_t` is synthesizable in a unit test). Asserts the (domain, code) is
     * logged and exposed via [lastConnectionFailure] (#1560). Not part of the fabric contract.
     */
    internal fun driveFailureForTest(id: NwConnectionId, domain: Int, code: Int, phase: String = "FAILED") =
        captureFailure(id, domain, code, phase)

    /**
     * Test-only (#1522): drive [id]'s close on an INERT connection — the SAME [closeConnection] path the
     * `cancelled`/`failed` state handlers use, with NO `nw_*` call — so appleTest can unit-prove that the
     * closure is latched into [connectionStates] (as [NwConnState.Closed]) with the correctly-mapped reason. [failed] mirrors
     * [onState]'s `failed`/escalation argument. Pair with [markClosingForTest]/[markEscalationForTest] to
     * exercise the graceful-null and `receive:<code>` reason branches. Not part of the fabric contract.
     */
    internal fun driveCloseForTest(id: NwConnectionId, failed: Boolean) = closeConnection(id, failed)

    /** Test-only: set [id]'s entry to gracefully-closing (as [disconnect] would), no `nw_*` call — for the reason proof. */
    internal fun markClosingForTest(id: NwConnectionId) {
        lock.withLock { connections[id]?.closing = true }
    }

    /** Test-only: set [id]'s entry to a terminal receive escalation carrying [reason] (as [escalateClose] would), no `nw_*` call. */
    internal fun markEscalationForTest(id: NwConnectionId, reason: String) {
        lock.withLock {
            connections[id]?.let { entry ->
                entry.failedEscalation = true
                entry.failReason = reason
            }
        }
    }

    // ── host role ────────────────────────────────────────────────────────────

    override suspend fun startListening(serviceName: String, serviceType: String) {
        // Claim a fresh generation and reset the published state BEFORE anything can call back (#2449), the
        // two as ONE critical section so a stale publish cannot interleave between them. Both halves matter:
        // the bump silences a superseded listener's still-queued FAILED, and the Starting reset stops a
        // watcher reading the PREVIOUS attempt's terminal Failed as this attempt's verdict (without it a
        // retry loop would see a stale Failed the instant it looked, and spin).
        advertising.value = serviceName
        val generation = lock.withLock {
            listening = true
            listenGeneration += 1
            _listenerState.value = NwListenerState.Starting
            listenGeneration
        }
        // Both modes bind an OS-assigned ephemeral port (nw_listener_create; no fixed port). Loopback
        // omits the Bonjour advertise and, once ready, publishes its REAL bound port to the rendezvous
        // so the joiner dials a port that is genuinely bound — no pre-allocated number, no TOCTOU.
        val newListener = nw_listener_create(secureParams())
        nw_listener_set_queue(newListener, queue)
        if (loopback == null) {
            val descriptor = nw_advertise_descriptor_create_bonjour_service(serviceName, serviceType, null)
            // Publish this peer's id in the Bonjour TXT record so a browser recovers it as the discovered
            // [NwEndpoint.id] (Option A, #1502) — a per-peer identity that survives mDNS renaming the
            // instance name on a collision, which the name itself does not. The id IS the requested
            // serviceName: ADR-005 (#2416) has `NwLoom` advertise its session's peer id as the name, so the
            // record repeats the name as it was asked for, before any rename. Taken from the listen rather
            // than the device so a session woven as a chosen id (#3954) publishes that id alone. A null
            // descriptor (create failed) simply advertises nothing here.
            if (descriptor != null) advertisePeerIdInTxt(descriptor, peerId = serviceName)
            nw_listener_set_advertise_descriptor(newListener, descriptor)
            // #2420: the ONLY signal that says what this device is really called on the network. Per
            // `listener.h` the handler fires for listeners that set an advertise descriptor, once per
            // advertised endpoint added or removed — which is where an mDNS `… (2)` conflict rename shows
            // up, asynchronously, after the listener is already up. It was never wired, so the rename that
            // decided the 2026-08-15 session was observable only from the other phone.
            nw_listener_set_advertised_endpoint_changed_handler(newListener) { advertised, added ->
                onAdvertisedEndpointChanged(generation, serviceName, serviceType, advertised, added)
            }
        }
        // The `nw_error_t` this handler is handed used to be the discarded `_` — which is precisely why
        // the failure line could only ever GUESS at a cause (#2449). Both branches now publish, so a
        // listener's verdict is observable state and not just a log line nobody can act on.
        nw_listener_set_state_changed_handler(newListener) { state, error ->
            when (state) {
                nw_listener_state_ready -> {
                    publishListenerState(generation, NwListenerState.Ready)
                    // Host loopback side only: publish the OS-assigned bound port (nw_listener_get_port
                    // returns host byte order — no hand swap) so the joiner's await unblocks. The
                    // joiner's own (unused) listener does NOT publish.
                    if (loopback != null && !loopback.dial) {
                        val port = nw_listener_get_port(newListener).toInt()
                        loopback.rendezvous.hostPort.complete(port)
                        log.debug { "nw.listen loopback host ready on 127.0.0.1:$port (TLS-PSK)" }
                    }
                }
                // `waiting` is NOT a failure and NOT a verdict: "waiting for a usable network before being
                // able to receive connections" (`listener.h`). It is where a phone resuming from suspend
                // sits, so it is modelled — with its own decoded error, since discarding THAT one would
                // repeat the exact mistake this change exists to fix. `NwLoom` bounds how long it will sit
                // here; publishing it is what lets the bound be about a real state rather than silence.
                nw_listener_state_waiting -> onListenerWaiting(generation, error)
                nw_listener_state_failed -> onListenerFailed(generation, error)
                // A cancel we asked for. Per `listener.h`, `cancelled` is delivered LAST, so this is the
                // handle going away — `stopListening`/the swap has already retired its generation and any
                // publish here would be dropped anyway. Named rather than left to `else` so all five
                // `nw_listener_state_t` values are visibly accounted for.
                nw_listener_state_cancelled -> Unit
                // `nw_listener_state_invalid` only: the listener has no meaningful state to report.
                else -> Unit
            }
        }
        nw_listener_set_new_connection_handler(newListener) { connection ->
            // Inbound accept: no dialled endpoint.
            connection?.let { retainAndStart(it, endpoint = null) }
        }
        // Swap in the new handle and cancel any superseded one OUTSIDE the lock (no nw_* under it):
        // a re-start would otherwise leave the previous listener advertising over Bonjour forever.
        //
        // ⚠ #2449 RECOVERY DEPENDS ON THIS BEING A RE-CREATION, NOT A RESTART. What dies on app suspend is
        // the ADVERTISER's channel to mDNSResponder (`Error advertising bonjour service: DNS Error:
        // DefunctConnection`) — the TCP inboxes were starting fine milliseconds earlier. Re-starting the
        // SAME `nw_listener_t` would re-arm a listener whose advertiser channel is the defunct thing, and
        // would not recover. Every call above therefore builds a fresh `nw_listener_t` AND a fresh
        // `nw_advertise_descriptor_create_bonjour_service` — a new registration — and retires the old one
        // here. `ListenSupervisor` re-listens by calling this function, so it inherits that guarantee;
        // do not "optimise" this into reusing the existing handle.
        val superseded = lock.withLock { listener.also { listener = newListener } }
        superseded?.let { nw_listener_cancel(it) }
        nw_listener_start(newListener)
        if (loopback != null) {
            log.debug { "nw.listen loopback ephemeral 127.0.0.1 (no Bonjour, TLS-PSK)" }
        } else {
            log.debug { "nw.listen advertising name=$serviceName type=$serviceType (P2P, TLS-PSK)" }
        }
    }

    override suspend fun stopListening() {
        // Retire the generation and clear the state in the SAME critical section that drops the handle, so a
        // publish already in flight from the outgoing listener cannot land after the clear (#2449).
        val (doomed, abandoned) = lock.withLock {
            listening = false
            val current = listener
            if (current != null) {
                listener = null
                listenGeneration += 1
                _listenerState.value = NwListenerState.Unknown
                // Nothing is advertised any more, and "unknown" is the honest answer — retaining the last name
                // would let a formation dump claim this peer is still discoverable under it (#2420).
                _advertisedName.value = null
            }
            current to abandonedLocked()
        }
        doomed?.let { nw_listener_cancel(it) }
        abandoned.forEach { it.hangUp() }
    }

    /**
     * Every connection, if neither role is running any more, for the caller to cancel OUTSIDE [lock]; else none.
     *
     * Stopping both is how a session ends ([NwApi.stopListening]), and nobody else can hang these up: the seam
     * cannot name a dial that has not opened, or a link that opened too late for it to hear of (#4367). The
     * bridge's dylib runs this same code, so the JVM is covered by it too.
     */
    private fun abandonedLocked(): List<HangUp> {
        if (listening || browsing) return emptyList()
        return connections.map { (id, entry) ->
            log.debug { "nw.api.abandoned id=${id.value} opened=${entry.wasReady} (neither listening nor browsing) → cancel" }
            entry.closing = true
            HangUp(entry.connection, entry.takeSends())
        }
    }

    /**
     * A connection this side has decided to close, and the sends that were waiting on it. Taken under [lock], and
     * run outside it.
     *
     * The sends are failed here and not left to Network.framework, which fails them in its own time: a cancel is
     * graceful, and the peer they are waiting on may be one that reads nothing.
     */
    private class HangUp(private val connection: nw_connection_t, private val sends: List<NwSendInFlight>) {
        fun hangUp() {
            nw_connection_cancel(connection)
            sends.forEach { it.failed("closed during a send") }
        }
    }

    /**
     * Report — and record — what this device is ACTUALLY advertising over Bonjour (#2420).
     *
     * ## Why this line exists
     * The name a peer *dials* is a Bonjour instance name that mDNS re-resolves at connect time; the identity
     * it *means* is the `PeerId` in the TXT record. Those come apart when two advertisers hold one name, and
     * mDNS's own resolution of that — renaming the later advertiser to `… (2)` — is delivered **here** and
     * nowhere else on the renamed device. Before this handler was wired, a device could learn of its own
     * rename only by being told by another device: in the 2026-08-15 session the rename landed 6 s *after*
     * the dial that failed, and reconstructing "was I renamed, and was it before or after?" needed both
     * handsets' captures side by side. With this line it is one `grep` on one device.
     *
     * ## Level, and why there are two
     * A rename is a **condition** — this peer is no longer reachable under the name any already-armed dial
     * is holding — so it is WARN. An uncontested add/remove is routine bookkeeping and is INFO. Both are
     * retained by a release device's store, which DEBUG is not; the split is what lets a reader `grep` for
     * the interesting half.
     *
     * `at=` is a **monotonic** millisecond stamp taken in this process, not a wall clock: a record's own
     * timestamp in the offline-first buffer is its *write* time, and fixed-cadence writes make those useless
     * for ordering two events seconds apart. This field is what makes "before or after the dial" answerable.
     *
     * A stale generation is dropped for the same reason [publishListenerState] drops one — a superseded
     * listener's queued callback must not publish over its successor's name — but it is still LOGGED, since
     * a late callback from a listener we have already replaced is itself worth seeing in a capture.
     */
    private fun onAdvertisedEndpointChanged(
        generation: Long,
        requested: String,
        serviceType: String,
        advertised: nw_endpoint_t?,
        added: Boolean,
    ) {
        val effective = advertised?.let { nw_endpoint_get_bonjour_service_name(it)?.toKString() }
        val current = lock.withLock {
            if (generation != listenGeneration) return@withLock false
            when {
                added && effective != null -> _advertisedName.value = effective
                // A removal only clears the published name if it is the one we are still claiming; mDNS
                // re-advertises under the new name around a rename, and the two callbacks may arrive in
                // either order.
                !added && effective != null && _advertisedName.value == effective -> _advertisedName.value = null
                else -> Unit
            }
            true
        }
        val renamed = added && effective != null && effective != requested
        val body = "requested=$requested advertised=${effective ?: "?"} added=$added renamed=$renamed " +
            "generation=$generation current=$current at=${apiMonotonicMillis()}ms " +
            "self=${advertising.value} serviceType=$serviceType"
        if (renamed) {
            log.warn {
                "nw.api.advertised-name $body — mDNS RENAMED this device's advertisement to resolve a " +
                    "Bonjour instance-name collision, so a peer dialling '$requested' now reaches whoever " +
                    "else holds it, not us (#2416)"
            }
        } else {
            log.info { "nw.api.advertised-name $body" }
        }
    }

    /**
     * Decode the `nw_error_t` a `nw_listener` FAILED transition hands us, log it, and publish it as
     * [NwListenerState.Failed] (#2449).
     *
     * This error used to be discarded, and the line read `nw.listen FAILED (bind unavailable?)`. That
     * parenthetical named **the wrong layer**, not merely a vague cause: Apple's own
     * `com.apple.network:listener` log for the same millisecond on both field devices reads
     * `Error advertising bonjour service: DNS Error: DefunctConnection` — `dns(2)/-65569`. What died is the
     * **Bonjour advertiser's channel to mDNSResponder**; the listener's TCP inboxes were starting fine on
     * every interface milliseconds earlier, and there is no bind or address conflict anywhere in it. A
     * wrong guess in a log line is worse than none: it sent the first analysis of that session hunting an
     * `EADDRINUSE` that never existed. So the guess is gone and what the OS actually said takes its place,
     * in the SAME domain/code vocabulary [captureFailure] has used for connections since #1560.
     *
     * Stays at `error` deliberately: a peer whose listener is down is unreachable inbound while looking
     * perfectly healthy on its existing links, and this is the one kuilt line that survived the field
     * session's log retention.
     */
    private fun onListenerFailed(generation: Long, error: nw_error_t?) {
        val (domain, code) = decodeListenerError(error)
        captureListenerFailure(generation, domain, code)
    }

    /**
     * Publish a `waiting` transition — "waiting for a usable network before being able to receive
     * connections" (`listener.h`) — with its decoded reason (#2449).
     *
     * Logged at `info`, not `error`: unlike a `failed` this is not a verdict and often resolves on its own
     * when a usable path appears. It is published because a state nobody can observe is one that can park a
     * watcher forever with nothing in the capture to say why — the same silent-stall shape as the discarded
     * `nw_error_t` this change removes. Its error is decoded for exactly that reason: discarding *this*
     * error would repeat the mistake one state over.
     */
    private fun onListenerWaiting(generation: Long, error: nw_error_t?) {
        val (domain, code) = decodeListenerError(error)
        log.info {
            "nw.listen waiting loopback=${loopback != null} nw_error domain=${nwErrorDomainName(domain)}($domain) code=$code"
        }
        publishListenerState(generation, NwListenerState.Waiting(domain, code))
    }

    /**
     * Decode a listener transition's `nw_error_t` into `(domain, code)`. A transition carrying no error is
     * reported as the INVALID domain with code 0 rather than an invented one, so a reader can tell "nothing
     * to decode" from a real verdict.
     */
    private fun decodeListenerError(error: nw_error_t?): Pair<Int, Int> =
        if (error == null) NW_ERROR_DOMAIN_INVALID to 0
        else nw_error_get_error_domain(error).toInt() to nw_error_get_error_code(error)

    /**
     * Log and publish the decoded listener-failure [domain]/[code]. Split from [onListenerFailed] for the
     * same reason [captureFailure] is split from [recordFailure]: it is the half a unit test can drive with
     * injected primitives, so [driveListenerFailureForTest] exercises the REAL log+publish plumbing rather
     * than a copy of it that could drift from production without anything going red.
     */
    private fun captureListenerFailure(generation: Long, domain: Int, code: Int) {
        log.error {
            "nw.listen FAILED loopback=${loopback != null} nw_error domain=${nwErrorDomainName(domain)}($domain) code=$code"
        }
        publishListenerState(generation, NwListenerState.Failed(domain, code))
    }

    /**
     * Publish [state] only while [generation] is still the current listener's, with the check and the write
     * as ONE critical section under [lock] — split, they are a check-then-act that admits precisely the
     * stale publish the generation exists to stop (see [listenGeneration]).
     *
     * ## What a stale callback actually is
     * NOT a cancel. `listener.h` is explicit that cancellation's final delivered update is
     * `nw_listener_state_cancelled`, which the handler drops by name — so a cancel never produces a
     * `failed`. The guard covers the two cases that remain: a **spontaneous `failed` already queued** on the
     * shared dispatch queue before [startListening] swapped the handle, and the window between
     * `nw_listener_start` and that swap, where a live listener can report against a generation that is about
     * to be superseded. Stated precisely because a plausible-but-wrong mechanism in a comment is the exact
     * failure this whole change is about — `(bind unavailable?)` cost a session by naming the wrong layer.
     */
    private fun publishListenerState(generation: Long, state: NwListenerState) {
        lock.withLock {
            if (listenGeneration != generation) return
            _listenerState.value = state
        }
    }

    /**
     * Test-only (#2449): drive the listener-failure publish path with injected primitives, exercising the
     * exact [publishListenerState] plumbing a real FAILED transition runs but bypassing the `nw_error_t`
     * decode (no `nw_error_t` is synthesizable in a unit test — the same constraint [driveFailureForTest]
     * documents for connections). Uses the CURRENT generation, so it models the live listener failing.
     * Not part of the fabric contract.
     */
    internal fun driveListenerFailureForTest(domain: Int, code: Int) =
        captureListenerFailure(lock.withLock { listenGeneration }, domain, code)

    /** Test-only (#2449): drive a `waiting` transition's publish path with injected primitives. */
    internal fun driveListenerWaitingForTest(domain: Int, code: Int) =
        publishListenerState(lock.withLock { listenGeneration }, NwListenerState.Waiting(domain, code))

    /**
     * Test-only (#2449): retire the current listener generation WITHOUT touching `nw_*`, so a test can prove
     * a superseded listener's still-queued FAILED is dropped rather than overwriting a healthy successor's
     * state. Returns the generation that was just retired — the one such a callback would still be carrying.
     */
    internal fun supersedeListenerForTest(): Long = lock.withLock { listenGeneration.also { listenGeneration += 1 } }

    /** Test-only (#2449): drive a listener failure tagged with an already-retired [generation]. */
    internal fun driveStaleListenerFailureForTest(generation: Long, domain: Int, code: Int) =
        captureListenerFailure(generation, domain, code)

    // ── join role ────────────────────────────────────────────────────────────

    override suspend fun startBrowsing(serviceType: String) {
        lock.withLock { browsing = true }
        if (loopback != null) {
            // No nw_browser: synthesize the single peer endpoint directly. A host side (dial == false)
            // discovers nothing; a joiner awaits the host's real bound port from the rendezvous, then
            // emits the endpoint so NwLoom auto-dials it through the SAME connect() path as a Bonjour
            // peer. The await is a suspend call — it MUST run OUTSIDE `lock` (no nw_* under the lock).
            if (loopback.dial) {
                val port = loopback.rendezvous.hostPort.await()
                val ep = nw_endpoint_create_host(LOOPBACK_HOST, port.toString())
                if (ep != null) {
                    lock.withLock { endpointsById[LOOPBACK_PEER_ID] = ep }
                    publishFound(NwEndpoint(id = LOOPBACK_PEER_ID, serviceName = LOOPBACK_PEER_ID))
                }
                log.debug { "nw.browse loopback dial 127.0.0.1:$port" }
            } else {
                log.debug { "nw.browse loopback host (no dial)" }
            }
            return
        }
        val descriptor = nw_browse_descriptor_create_bonjour_service(serviceType, null)
        // Opt in to TXT records. Network.framework's default is NOT to query them
        // ("by default, the browser will not automatically query for TXT records" —
        // browse_descriptor.h), so without this the per-peer PeerId we advertise is
        // never delivered on browse: readPeerId() returns null and every endpoint falls
        // back to `id = serviceName`. That was the #1660 root-1 self-dial while
        // Rendezvous.New put one shared session serviceName on every peer, so the
        // pre-dial self-filter could never fire. ADR-005 (#2416) makes the name per-peer,
        // which removes that particular consequence — but the opt-in stays load-bearing:
        // the backstop id is a NAME, and mDNS renames a colliding name to "… (2)", so
        // without TXT a renamed peer reads as a second peer rather than the same one.
        nw_browse_descriptor_set_include_txt_record(descriptor, true)
        val newBrowser = nw_browser_create(descriptor, secureParams())
        nw_browser_set_queue(newBrowser, queue)
        nw_browser_set_browse_results_changed_handler(newBrowser) { oldResult, newResult, _ ->
            // Network.framework delivers a browse change as (old, new): an ADD carries new (old is nil), an
            // UPDATE carries both, a REMOVAL carries only old (new is nil). Treat a present `new` as
            // add/update (existing onBrowseResult path) and an old-only change as a removal so a departed
            // endpoint is pruned from a discovery roster (#1447 item 2).
            when {
                newResult != null -> onBrowseResult(newResult)
                oldResult != null -> onBrowseResultRemoved(oldResult)
            }
        }
        // Swap in the new handle and cancel any superseded one OUTSIDE the lock (no nw_* under it):
        // a re-start would otherwise leave the previous browser holding AWDL up forever.
        val superseded = lock.withLock { browser.also { browser = newBrowser } }
        superseded?.let { nw_browser_cancel(it) }
        nw_browser_start(newBrowser)
        log.debug { "nw.browse type=$serviceType over P2P (activates AWDL)" }
    }

    override suspend fun stopBrowsing() {
        val (doomed, abandoned) = lock.withLock {
            browsing = false
            browser.also { browser = null } to abandonedLocked()
        }
        doomed?.let { nw_browser_cancel(it) }
        abandoned.forEach { it.hangUp() }
    }

    override suspend fun connect(endpoint: NwEndpoint) = awaitDialled(startConnect(endpoint))

    /**
     * The first half of [connect], which does not wait. Apart from it so that the bridge can dial on the JVM's thread and hold none.
     *
     * @throws NwConnectFailedException if nothing was dialled.
     */
    internal fun startConnect(endpoint: NwEndpoint): NwConnectionId {
        val ep = lock.withLock { endpointsById[endpoint.id] }
        if (ep == null) {
            log.debug { "nw.api.connect.unknown-endpoint id=${endpoint.id}" }
            throw NwConnectFailedException("no endpoint '${endpoint.id}' has been sighted here")
        }
        val connection = nw_connection_create(ep, secureParams())
        if (connection == null) {
            log.debug { "nw.api.connect.create-failed endpoint id=${endpoint.id}" }
            throw NwConnectFailedException("no connection could be made for endpoint '${endpoint.id}'")
        }
        log.debug { "nw.api.connect.dial endpoint=${endpoint.id} (outbound)" }
        return retainAndStart(connection, endpoint = endpoint)
            ?: throw NwConnectFailedException("no session is running, so endpoint '${endpoint.id}' was not dialled")
    }

    override suspend fun disconnect(connectionId: NwConnectionId) {
        // Mark our intent (graceful close), take the ref OUT under the lock, then cancel OUTSIDE it.
        // The ref is dropped by the resulting `cancelled` state handler (cancel-first-then-drop):
        // the entry lives until cancel lands so its `closing` flag maps the close to reason=null.
        val hangUp = lock.withLock {
            val entry = connections[connectionId] ?: return
            entry.closing = true
            HangUp(entry.connection, entry.takeSends())
        }
        log.debug { "nw.api.disconnect id=${connectionId.value} (local graceful cancel)" }
        hangUp.hangUp()
    }

    // ── data ─────────────────────────────────────────────────────────────────

    /**
     * Give [bytes] to Network.framework on [connectionId], and wait until it has taken them (#4368).
     *
     * "Taken" is `nw_connection_send`'s completion. Toward a peer that has stopped reading it stops coming once
     * the buffers between the two are full, which was 832 KiB on loopback, and it comes again when the peer reads.
     * Before this method waited, Network.framework accumulated everything it was given, without limit.
     *
     * It throws [NwSendFailedException] if [connectionId] is unknown, closed or closing (#2455), if the completion
     * reports an error, or if the connection closes first, at either end. An error also closes the connection, by
     * [onSendCompletionError].
     *
     * Cancelling the caller stops the wait and nothing else: Network.framework has the bytes and may deliver them.
     */
    override suspend fun send(connectionId: NwConnectionId, bytes: ByteArray) = startSend(connectionId, bytes).await()

    /**
     * The first half of [send], which does not wait. The bytes take their place in the order of sends before this
     * returns. Apart from [send] so that the bridge can hand them over on the JVM's thread and wait on none.
     *
     * @throws NwSendFailedException if [connectionId] is unknown, closed or closing.
     */
    internal fun startSend(connectionId: NwConnectionId, bytes: ByteArray): NwSendInFlight {
        val sending = NwSendInFlight(connectionId)
        val connection = lock.withLock {
            connections[connectionId]?.takeUnless { it.closing || it.failedEscalation }?.let {
                it.sends += sending
                it.connection
            }
        }
        if (connection == null) {
            // INFO, not debug: this is a LOST FRAME, and on a device capture only INFO+ survives. Carries the
            // byte count so a two-sided ledger (the #2425 analysis) can see which write went nowhere.
            log.info { "nw.send.no-connection id=${connectionId.value} bytes=${bytes.size} → throw (unknown/closed)" }
            throw NwSendFailedException(
                "no live connection '${connectionId.value}' — unknown or already closed",
            )
        }
        // Read the size before arming: the completion block outlives this frame, and capturing the count
        // rather than the array keeps a held send from pinning the payload until the queue drains.
        val byteCount = bytes.size
        // Explicit content context — the NW_CONNECTION_*_CONTEXT constants mis-bridge under K/N.
        val context = nw_content_context_create("kuilt")
        nw_connection_send(connection, toDispatchData(bytes), context, true) { error ->
            lock.withLock { connections[connectionId]?.sends?.remove(sending) }
            if (error == null) {
                sending.taken()
            } else {
                val code = nw_error_get_error_code(error)
                onSendCompletionError(connectionId, nw_error_get_error_domain(error).toInt(), code, byteCount)
                sending.failed("send error $code")
            }
        }
        return sending
    }

    /**
     * A `nw_connection_send` completion that came back with an error (#2455) — decoded to its (domain, code)
     * primitives, recorded, and escalated into a close.
     *
     * Escalating rather than merely logging is the point. On a connection-oriented `nw_connection` a send
     * error is terminal — the link is not usable afterwards — so leaving it at debug meant the seam kept a
     * dead connection in `registry` and kept writing to it until some *other* signal noticed. [escalateClose]
     * routes it through the one path the seam already treats as authoritative, and is idempotent and
     * self-guarding: a connection already gracefully cancelling ([ConnectionEntry.closing]) is never
     * escalated, so the `ECANCELED` our OWN [disconnect] provokes cannot turn a graceful `reason = null`
     * close into a spurious failed one; an already-escalating or already-dropped entry is a no-op.
     *
     * Split from the completion block so it is unit-testable with injected primitives — no `nw_error_t` is
     * synthesizable in a test — exactly as [captureFailure] is split from [recordFailure].
     */
    private fun onSendCompletionError(id: NwConnectionId, domain: Int, code: Int, byteCount: Int) {
        log.info { "nw.send.failed id=${id.value} bytes=$byteCount → escalateClose(send:$code)" }
        captureFailure(id, domain, code, "SEND")
        escalateClose(id, "send:$code")
    }

    /**
     * Test-only (#2455): drive the send-completion failure path for [id] with injected [domain]/[code],
     * running the exact production [onSendCompletionError] plumbing an errored `nw_connection_send`
     * completion runs — but bypassing the un-synthesizable `nw_error_t` decode (the same constraint
     * [driveFailureForTest] works around). Not part of the fabric contract.
     */
    internal fun driveSendCompletionErrorForTest(id: NwConnectionId, domain: Int, code: Int, byteCount: Int) =
        onSendCompletionError(id, domain, code, byteCount)

    // ── connection lifecycle ───────────────────────────────────────────────────

    /**
     * Register [connection] (strong ref) and start it. Called from BOTH the listener's
     * new-connection handler (inbound, [endpoint] == null) and [connect] (outbound). The strong
     * ref is taken here (under the lock) and dropped exactly once, in [onState] on
     * `failed`/`cancelled` — the sole ref-drop site, which guarantees cancel always precedes drop.
     *
     * Refused once neither role is running (#4367): a redial or an accept can already be on its way when the
     * session ends. The queue and handler are set before the ref is taken, because from then on a stop on
     * another thread may cancel this connection, and its `cancelled` must be delivered even if it is never started.
     *
     * @return what the connection is called, or `null` if it was refused.
     */
    private fun retainAndStart(connection: nw_connection_t, endpoint: NwEndpoint?): NwConnectionId? {
        val id = NwConnectionId("$CONNECTION_ID_PREFIX${connectionCounter.incrementAndGet()}")
        nw_connection_set_queue(connection, queue)
        // Thread the second block param — the nw_error_t — into onState (previously dropped as `_`), so a
        // FAILED handshake's actual reason (TLS alert / OSStatus) is captured instead of thrown away (#1560).
        nw_connection_set_state_changed_handler(connection) { state, error -> onState(id, connection, state, error) }
        val retained = lock.withLock {
            (listening || browsing).also { if (it) connections[id] = ConnectionEntry(connection, endpoint) } // strong ref
        }
        if (!retained) {
            log.debug { "nw.api.refused id=${id.value} dialled=${endpoint?.id ?: "<inbound>"} (neither listening nor browsing)" }
            nw_connection_cancel(connection)
            return null
        }
        // INFO, like `nw.api.browse-result` and for the same reason: this is the ONLY line that binds a
        // dial to the connection id every later line is keyed on, and only INFO+ survives a device
        // capture. At debug, diagnosing #2416 meant inferring which endpoint `nw-1`/`nw-2` had been armed
        // for from the fact that they were the first ids the process ever minted — a manual step that is
        // simply a missing log field. Carries the dialled endpoint's full identity (id, Bonjour name, and
        // whether the id came from TXT or is the name backstop) so the dial's TARGET is on the record
        // before mDNS re-resolves that name at connect time. One line per connection.
        log.info {
            "nw.api.retain-start id=${id.value} dir=${if (endpoint == null) "inbound" else "outbound"} " +
                "dialled=${endpoint?.id ?: "<inbound>"} name=${endpoint?.serviceName ?: "-"} " +
                "resolved=${endpoint?.identityResolved} self=${advertising.value}"
        }
        nw_connection_start(connection)
        return id
    }

    private fun onState(id: NwConnectionId, connection: nw_connection_t, state: nw_connection_state_t?, error: nw_error_t?) {
        when (state) {
            nw_connection_state_ready -> onReady(id, connection)
            // WAITING is the path-lost limbo (unsatisfied route) that fires NO close — the #1478 wedge.
            // NW attaches an nw_error explaining WHY the path is unsatisfied; capture it if present (#1560).
            nw_connection_state_waiting -> { recordFailure(id, error, "WAITING"); onWaiting(id) }
            nw_connection_state_preparing -> log.debug { "nw.api.state id=${id.value} PREPARING" }
            // FAILED carries the terminal nw_error — for a TLS handshake failure its code is the TLS alert /
            // OSStatus. Decode+log it BEFORE closing so the reason is observable, not thrown away (#1560).
            nw_connection_state_failed -> {
                recordFailure(id, error, "FAILED")
                log.info { "nw.api.state id=${id.value} FAILED → closeConnection(failed=true)" }
                closeConnection(id, failed = true)
            }
            nw_connection_state_cancelled -> {
                // A cancel we escalated for a terminal receive error (#1479) maps to a FAILED close so
                // the reason is non-graceful (receive:<code>); a plain local/remote cancel stays failed=false.
                val escalated = lock.withLock { connections[id]?.failedEscalation == true }
                log.debug { "nw.api.state id=${id.value} CANCELLED escalated=$escalated → closeConnection(failed=$escalated)" }
                closeConnection(id, failed = escalated)
            }
            else -> log.debug { "nw.api.state id=${id.value} other=$state" }
        }
    }

    /**
     * A `ready` transition. On the FIRST ready [emitReadyTransition] emits `connectionOpened` and
     * returns `true`, so we start the receive loop (identical to pre-#1478 behavior). On a LATER
     * ready — a `waiting → ready` recovery (#1478) — the connection is already open and receiving, so
     * re-emitting `connectionOpened` / re-arming `receiveLoop` would double-arm (duplicate NwHello + a
     * second concurrent receive loop); [emitReadyTransition] emits viability recovery and returns
     * `false`, so `receiveLoop` is NOT re-armed. (NW may redeliver `ready`; this makes every ready
     * after the first idempotent.)
     */
    private fun onReady(id: NwConnectionId, connection: nw_connection_t) {
        if (emitReadyTransition(id)) {
            receiveLoop(id, connection) // FIRST ready: arm the loop
        } else {
            // A `waiting → ready` recovery (#1478). If a transient receive error had stopped the loop
            // while the path was down (#1479), re-arm it now — but ONLY then, so a plain redelivered
            // `ready` never double-arms a loop that is still running. Reset the retry budget on restart.
            val restart = lock.withLock {
                val entry = connections[id] ?: return@withLock false
                if (entry.receiveStoppedForRecovery) {
                    entry.receiveStoppedForRecovery = false
                    entry.receiveRetries = 0
                    true
                } else {
                    false
                }
            }
            if (restart) {
                log.info { "nw.api.receive-restart id=${id.value} (waiting→ready recovery) → re-arm receiveLoop" }
                receiveLoop(id, connection)
            }
        }
    }

    /**
     * The observable half of a `ready` transition — pure registry bookkeeping + state/flow update, with NO
     * `nw_*` call (arming the receive loop is [onReady]'s job). Marks [ConnectionEntry.wasReady], sets this
     * connection's [connectionStates] latest value to [NwConnState.Viable] (path up), and — on the FIRST ready —
     * emits `connectionOpened` and returns `true` (caller must arm the receive loop); on a `waiting →
     * ready` recovery returns `false`; if the entry is already gone, returns `false`. Split out so the
     * ready/viability mapping and the first-ready double-arm guard are unit-testable without a live
     * `nw_connection`.
     */
    private fun emitReadyTransition(id: NwConnectionId): Boolean {
        val outcome = lock.withLock {
            val entry = connections[id] ?: return@withLock null
            val firstReady = !entry.wasReady
            entry.wasReady = true
            entry.viable = true // ready ⇒ path is currently up (gates the #1479 transient re-arm)
            entry.endpoint to firstReady
        }
        if (outcome == null) {
            log.debug { "nw.api.state id=${id.value} READY but entry already dropped (ignored)" }
            return false
        }
        val (endpoint, firstReady) = outcome
        // Ready ⇒ this connection's path is up. Publish the LATEST viability state either way (#1509) —
        // idempotent for the seam (a `true` with no armed timer is a no-op), and it makes the viability
        // map a faithful per-connection latest-state from the first `ready` onward.
        setViability(id, viable = true)
        return if (firstReady) {
            log.debug { "nw.api.state id=${id.value} READY endpoint=${endpoint?.id ?: "<inbound>"} → emit connectionOpened + start receiveLoop" }
            _connectionOpened.tryEmit(NwConnectionOpened(id, endpoint))
            true
        } else {
            log.info { "nw.api.state id=${id.value} READY again (waiting→ready recovery) → viability(viable=true)" }
            false
        }
    }

    /**
     * A `waiting` transition. On an ESTABLISHED connection (it HAD been ready) this is a path loss
     * (#1478) that fires NO close — signal `viable=false` so `NwSeam` arms its grace tear. An
     * initial-dial `preparing → waiting` (never been ready) is normal churn and is NOT reported.
     */
    private fun onWaiting(id: NwConnectionId) {
        val wasReady = lock.withLock {
            val entry = connections[id] ?: return@withLock false
            entry.viable = false // path is down ⇒ a transient receive error must NOT re-arm (#1479)
            entry.wasReady
        }
        if (wasReady) {
            log.info { "nw.api.state id=${id.value} WAITING after ready (path lost — no close will fire) → viability(viable=false)" }
            setViability(id, viable = false)
        } else {
            log.debug { "nw.api.state id=${id.value} WAITING (initial dial, not yet ready — no viability signal)" }
        }
    }

    /**
     * Drop the strong ref for [id] and emit `connectionClosed`. Reason mapping: a locally-initiated
     * cancel ([ConnectionEntry.closing] set by [disconnect]/[abandonedLocked]) is graceful (reason
     * null); a `failed`, or a `cancelled` we did not initiate, carries a non-null reason.
     */
    private fun closeConnection(id: NwConnectionId, failed: Boolean) {
        val removed = lock.withLock { connections.remove(id)?.let { it to it.takeSends() } }
        if (removed == null) {
            log.debug { "nw.api.close id=${id.value} already-dropped (idempotent)" }
            return // already dropped — idempotent
        }
        val (entry, sends) = removed
        val reason = when {
            entry.failedEscalation -> entry.failReason ?: "receive error (terminal)" // #1479 escalation
            failed -> "connection failed"
            entry.closing -> null // our own graceful cancel
            else -> "connection cancelled remotely"
        }
        // #1522/#1539: latch the closure into the drop-tolerant [connectionStates] as [NwConnState.Closed] —
        // the authoritative teardown signal the seam reconciles even when the `connectionClosed` tryEmit below
        // is DROPPED under buffer pressure (the fixed zombie: a dropped close used to strand a peer forever).
        // Closed supersedes any prior Viable/PathLost entry for this id, so there is no separate viability-clear.
        markClosed(id, reason)
        log.info { "nw.api.close id=${id.value} failed=$failed closing=${entry.closing} → mark closed STATE + emit connectionClosed(reason=${reason ?: "null/graceful"})" }
        _connectionClosed.tryEmit(NwConnectionClosed(id, reason))
        // Last, so that a sender this resumes finds the close already published.
        sends.forEach { it.failed("closed during a send") }
    }

    /**
     * The inbound receive loop, self-re-arming while healthy. A receive error is no longer a
     * permanent give-up (#1479): it is classified ([classifyReceiveError]) into
     *  - **Terminal** — the peer/link is gone; [escalateClose] cancels the connection so the resulting
     *    `cancelled` funnels through `closeConnection → connectionClosed → NwSeam` (the SAME evict+tear
     *    path as every other close — the receive loop never independently tears);
     *  - **Transient** — a bounded [onTransientReceiveError] retry (short backoff, [RECEIVE_RETRY_BUDGET]),
     *    unless the path has left `ready`, in which case the loop stops and #1478's grace timer governs
     *    (a `waiting → ready` recovery re-arms it via [onReady]).
     * A healthy chunk resets the retry budget, so intermittent transients never accumulate to escalation.
     */
    private fun receiveLoop(id: NwConnectionId, connection: nw_connection_t) {
        // #1516: arm the receive through the C shim (nwshim.def), NOT via a Kotlin lambda bridged to an
        // Obj-C block. Under load, Kotlin/Native's block trampoline (blockToKotlinImp →
        // Kotlin_Interop_refFromObjC) intermittently threw an uncaught NSException when NW invoked the
        // completion on the serial GCD queue — most reliably the final ECANCELED receive on the close
        // path — aborting the process. The shim installs a pure C block and calls back through a plain C
        // function pointer ([receiveCompletion]), so that trampoline is never on the receive hot path.
        //
        // Each receive fires its completion exactly once, so a fresh StableRef per arming is disposed by
        // the callback (no leak). The strong ref to [connection] in [connections] outlives this — the
        // StableRef only carries the context needed to route the one completion.
        val ctx = StableRef.create(ReceiveContext(this, id, connection))
        kuilt_nw_connection_receive(
            connection,
            RECEIVE_MIN_LENGTH,
            RECEIVE_MAX_LENGTH,
            ctx.asCPointer(),
            receiveCompletion,
        )
    }

    /**
     * Handle one receive completion, unpacked to primitives by the C shim (#1516). [bytes] points into a
     * mapped dispatch_data region that ARC keeps alive until strictly after this returns, so the
     * [readBytes] copy is safe.
     *
     * **This runs on a serial GCD queue from a pure-C block and cannot suspend, so it does exactly two
     * things: copy the chunk out, and stage it (#2134).** It deliberately does NOT publish and does NOT
     * re-arm. Re-arming here is what made the receive path lossy: it invited the transport to deliver the
     * next chunk whether or not anyone had consumed the last one, leaving a bounded buffer as the only
     * thing between the radio and a silent drop. [bytesReceived]'s drain now owns both — it publishes with
     * a suspending `emit` and re-arms only afterwards, so the re-arm works as the flow-control valve it
     * always was.
     */
    private fun onReceiveComplete(
        id: NwConnectionId,
        connection: nw_connection_t,
        bytes: COpaquePointer?,
        len: Int,
        hasError: Boolean,
        errDomain: Int,
        errCode: Int,
    ) {
        receiveCompletions.trySend(
            ReceiveCompletion(
                id = id,
                connection = connection,
                bytes = if (bytes != null && len > 0) bytes.readBytes(len) else null,
                hasError = hasError,
                errDomain = errDomain,
                errCode = errCode,
            ),
        )
    }

    /**
     * The second half of a receive completion, run by the [bytesReceived] drain *after* the chunk has been
     * published (#2134): re-arm on success (resetting the retry budget) or route the error through
     * [handleReceiveError]. This is the moment the transport is invited to deliver more, which is why it
     * sits downstream of a suspending `emit` rather than in the GCD callback.
     *
     * A completion whose connection has since left [connections] is dropped without re-arming — the same
     * "entry already gone" outcome [onTransientReceiveError] reaches under [TransientAction.Gone]. That
     * covers the widened window this split introduces: a close can now land between the completion and its
     * drain, and arming a receive on a cancelled connection would only produce another ECANCELED.
     */
    private fun resumeReceiving(completion: ReceiveCompletion) {
        val id = completion.id
        val live = lock.withLock { connections[id] != null }
        if (!live) {
            log.debug { "nw.api.receive-drain id=${id.value} entry already dropped → no re-arm" }
            return
        }
        if (!completion.hasError) {
            lock.withLock { connections[id]?.receiveRetries = 0 } // healthy ⇒ any transient blip cleared
            receiveLoop(id, completion.connection) // re-arm only while healthy
        } else {
            handleReceiveError(id, completion.connection, completion.errDomain, completion.errCode)
        }
    }

    /**
     * Classify a receive error and route it to escalate (Terminal) or bounded retry (Transient). #1479.
     * [domain] is the raw `nw_error_domain_t` value the shim read (invalid=0/posix=1/dns=2/tls=3), which
     * is byte-for-byte the commonMain `NW_ERROR_DOMAIN_*` numbering — passed straight to [classifyReceiveError].
     */
    private fun handleReceiveError(id: NwConnectionId, connection: nw_connection_t, domain: Int, code: Int) {
        when (classifyReceiveError(domain, code)) {
            ReceiveErrorClass.ExpectedCancel ->
                // Our own nw_connection_cancel failed the pending receive (ECANCELED). The `cancelled`
                // state handler already drives the (graceful) close — ignore this, do NOT escalate
                // (escalating would clobber `closing` and turn a reason=null close into a failed one).
                log.debug { "nw.api.receive-cancel id=${id.value} code=$code (self-cancel; cancelled handler will close) → ignored" }
            ReceiveErrorClass.Terminal -> {
                log.info { "nw.api.receive-terminal id=${id.value} domain=$domain code=$code → escalateClose (→ connectionClosed → NwSeam tear)" }
                escalateClose(id, "receive:$code")
            }
            ReceiveErrorClass.Transient -> onTransientReceiveError(id, connection, domain, code)
        }
    }

    /**
     * A transient receive error (#1479). Decide under [lock] (then act outside it):
     *  - the entry is gone → nothing to do;
     *  - the path is down (`!viable`, i.e. `ready → waiting`) → STOP and mark [receiveStoppedForRecovery];
     *    #1478's grace timer governs and [onReady] re-arms on recovery;
     *  - the retry budget is exhausted WHILE still `ready` → treat as Terminal ([escalateClose]);
     *  - otherwise consume one retry and re-arm after a short backoff.
     */
    private fun onTransientReceiveError(id: NwConnectionId, connection: nw_connection_t, domain: Int, code: Int) {
        var retry = 0
        val action = lock.withLock {
            val entry = connections[id] ?: return@withLock TransientAction.Gone
            when {
                !entry.viable -> { entry.receiveStoppedForRecovery = true; TransientAction.StopUntilRecovery }
                entry.receiveRetries >= RECEIVE_RETRY_BUDGET -> TransientAction.Escalate
                else -> { entry.receiveRetries += 1; retry = entry.receiveRetries; TransientAction.Retry }
            }
        }
        when (action) {
            TransientAction.Gone ->
                log.debug { "nw.api.receive-transient id=${id.value} domain=$domain code=$code but entry already dropped (ignored)" }
            TransientAction.StopUntilRecovery ->
                log.info { "nw.api.receive-transient id=${id.value} domain=$domain code=$code — path not ready → stop; #1478 grace timer governs, re-arm on recovery" }
            // A dialled endpoint is not redialled for the seam's life (see #1513), so an escalate→evict
            // here is permanent — hence the wide, ~${RECEIVE_RETRY_MAX_MS}ms transient window before we give up.
            TransientAction.Escalate -> {
                log.info { "nw.api.receive-transient id=${id.value} domain=$domain code=$code — retry budget ($RECEIVE_RETRY_BUDGET, ~${RECEIVE_RETRY_MAX_MS}ms) exhausted while ready → escalateClose" }
                escalateClose(id, "receive:$code")
            }
            TransientAction.Retry -> {
                val backoffMs = backoffMsFor(retry)
                log.debug { "nw.api.receive-transient id=${id.value} domain=$domain code=$code → retry $retry/$RECEIVE_RETRY_BUDGET re-arm after ${backoffMs}ms" }
                rearmAfterBackoff(id, connection, backoffMs)
            }
        }
    }

    /**
     * Exponential backoff for transient-receive retry [retry] (1-based): `BASE_MS * 2^(retry-1)`, capped
     * at [RECEIVE_RETRY_CAP_MS]. Widening from a flat delay to exponential (#1479 review): an escalate
     * was permanent when this was written, so the budget must tolerate a real transient storm
     * (~${RECEIVE_RETRY_MAX_MS}ms total while `ready`) rather than the old ~250ms.
     *
     * #1513 has since added the per-seam redial, so an escalate is no longer *permanent* — but it is
     * still expensive: it evicts the peer, re-forms the seam Woven→Weaving, and tears any lobby round
     * in flight before the redial recovers. The wide budget therefore stays justified.
     */
    private fun backoffMsFor(retry: Int): Int {
        val shift = (retry - 1).coerceIn(0, RECEIVE_RETRY_MAX_SHIFT)
        return (RECEIVE_RETRY_BASE_MS shl shift).coerceAtMost(RECEIVE_RETRY_CAP_MS)
    }

    /** Re-arm the receive loop after [backoffMs] on the shared [queue] (transient exponential backoff). */
    private fun rearmAfterBackoff(id: NwConnectionId, connection: nw_connection_t, backoffMs: Int) {
        dispatch_after(dispatch_time(DISPATCH_TIME_NOW, backoffMs.toLong() * NANOS_PER_MS), queue) {
            receiveLoop(id, connection)
        }
    }

    /**
     * Escalate a terminal receive error (or an exhausted transient budget) into a connection close
     * (#1479). Sets [ConnectionEntry.failedEscalation] + a non-graceful [ConnectionEntry.failReason],
     * then cancels — so the resulting `cancelled` handler ([onState]) maps to `closeConnection(failed =
     * true)` and emits `connectionClosed(reason = "receive:<code>")`. This preserves the "`onState` is the
     * SOLE ref-drop site" invariant (the receive loop never removes the entry itself) and funnels through
     * the SAME `connectionClosed → NwSeam` evict+tear path as every other close. Idempotent — a second
     * escalation on an already-escalating entry is a no-op.
     *
     * A connection ALREADY gracefully cancelling ([ConnectionEntry.closing] set by
     * [disconnect]/[stopListening]) is NEVER escalated: the `ECANCELED` it raises is [ExpectedCancel] and
     * already ignored upstream, but this guard is belt-and-suspenders — escalating would clobber `closing`
     * and turn the contractual `reason = null` graceful close into a spurious `failed` one (#1479 review).
     */
    private fun escalateClose(id: NwConnectionId, reason: String) {
        val hangUp = lock.withLock {
            val entry = connections[id] ?: return
            if (entry.closing) return // already gracefully cancelling — never escalate/clobber the reason
            if (entry.failedEscalation) return // already escalating — idempotent
            entry.failedEscalation = true
            entry.failReason = reason
            HangUp(entry.connection, entry.takeSends())
        }
        log.info { "nw.api.escalate-close id=${id.value} reason=$reason → cancel (cancelled handler maps → closeConnection failed=true)" }
        hangUp.hangUp()
    }

    private fun onBrowseResult(result: nw_browse_result_t) {
        val ep = nw_browse_result_copy_endpoint(result) ?: return
        val name = nw_endpoint_get_bonjour_service_name(ep)?.toKString()
            ?: "nw-ep-${connectionCounter.incrementAndGet()}"
        // Prefer the stable PeerId from the Bonjour TXT record (Option A, #1502) as the endpoint id, so
        // self and a real peer sharing one service name (Rendezvous.New) get DISTINCT ids and the loom's
        // pre-dial self-filter can drop self. Backstop: when the TXT record is absent/malformed/missing the
        // key, fall back to the service name (today's behaviour) — the post-connect NwSeam self-guard, which
        // resolves the PeerId from the NwHello handshake, stays the correctness backstop for that case.
        val txtPeerId = readPeerIdFromTxt(result)
        val id = txtPeerId ?: name
        // INFO (not debug) on purpose: this is the branch that decides whether the loom's pre-dial
        // self-filter CAN fire, and the on-device telemetry store keeps only INFO+. Log the identities
        // (not a count) so a hardware capture says which branch was taken (#1660 root 1).
        log.info {
            "nw.api.browse-result name=$name txt=${txtPeerId ?: "ABSENT"} → id=$id self=${advertising.value}"
        }
        lock.withLock { endpointsById[id] = ep } // keyed on the stable id we put in NwEndpoint.id
        // identityResolved says which branch the id came from (#1709). It is NOT "did this advertiser
        // publish TXT" — we cannot know that here: an absent record and a record still in flight are the
        // same `null`. It is exactly "is this id a real per-peer identity, or the serviceName backstop",
        // which is what NwLoom needs to decide whether the endpoint could be its own.
        publishFound(NwEndpoint(id = id, serviceName = name, identityResolved = txtPeerId != null))
    }

    private fun publishFound(endpoint: NwEndpoint) {
        _endpointFound.tryEmit(endpoint)
        _endpointChanges.tryEmit(NwEndpointChange.Found(endpoint))
    }

    private fun publishLost(endpoint: NwEndpoint) {
        _endpointLost.tryEmit(endpoint)
        _endpointChanges.tryEmit(NwEndpointChange.Lost(endpoint))
    }

    private fun onBrowseResultRemoved(result: nw_browse_result_t) {
        val ep = nw_browse_result_copy_endpoint(result) ?: return
        // Only a named Bonjour endpoint can be matched back to what onBrowseResult added; a nameless removal
        // has no roster entry to prune, so drop it. Best-effort, like the other event streams — a missed
        // removal simply leaves the roster one entry stale until re-browsed. Recover the SAME id we added
        // under (the TXT PeerId, or the name backstop) so the prune targets the right entry (#1502).
        val name = nw_endpoint_get_bonjour_service_name(ep)?.toKString() ?: return
        val txtPeerId = readPeerIdFromTxt(result)
        val id = txtPeerId ?: name
        lock.withLock { endpointsById.remove(id) }
        publishLost(NwEndpoint(id = id, serviceName = name, identityResolved = txtPeerId != null))
    }

    /**
     * Attach [peerId] to [descriptor] as a Bonjour TXT-record key (Option A, #1502),
     * so a browser recovers it via [readPeerIdFromTxt] as the discovered [NwEndpoint.id]. Uses the modern
     * `nw_txt_record` object API: create an empty dictionary, set [TXT_KEY_PEER_ID] to the id's UTF-8
     * bytes, then bind the record object onto the advertise descriptor. A failed dictionary create simply
     * advertises no TXT (the browser falls back to the service name — the documented backstop).
     */
    private fun advertisePeerIdInTxt(descriptor: nw_advertise_descriptor_t, peerId: String) {
        val txt = nw_txt_record_create_dictionary() ?: return
        val idBytes = peerId.encodeToByteArray()
        idBytes.usePinned { pinned ->
            nw_txt_record_set_key(txt, TXT_KEY_PEER_ID, pinned.addressOf(0).reinterpret(), idBytes.size.convert())
        }
        nw_advertise_descriptor_set_txt_record_object(descriptor, txt)
    }

    /**
     * Read the stable PeerId from a browse [result]'s Bonjour TXT record (Option A, #1502), or `null` when
     * the record is absent, carries no [TXT_KEY_PEER_ID], or the key has an empty value. `nw_txt_record_access_key`
     * invokes its block SYNCHRONOUSLY (non-escaping), so writing the captured [found] var from inside it is
     * safe — the value pointer is valid only for the block's duration, hence the eager copy+decode there.
     */
    private fun readPeerIdFromTxt(result: nw_browse_result_t): String? {
        val txt = nw_browse_result_copy_txt_record_object(result) ?: return null
        var peerId: String? = null
        nw_txt_record_access_key(txt, TXT_KEY_PEER_ID) { _, found, value, valueLen ->
            if (found == nw_txt_record_find_key_non_empty_value && value != null && valueLen.toInt() > 0) {
                peerId = value.reinterpret<ByteVar>().readBytes(valueLen.toInt()).decodeToString()
            }
            true
        }
        return peerId
    }

    // ── params ─────────────────────────────────────────────────────────────────

    /**
     * Secure-TCP params with the TLS-PSK installed. `includePeerToPeer` is on for the P2P mode (the
     * AWDL discovery surface) and off for loopback (a direct `127.0.0.1` link is exempt from Local
     * Network Privacy and must not raise AWDL). The `configure_tls` PSK block is IDENTICAL in both
     * modes — CI-covering the `sec_protocol_options_add_pre_shared_key` path is the point of the
     * loopback conformance run.
     */
    private fun secureParams(): nw_parameters_t? {
        val params = nw_parameters_create_secure_tcp(
            configure_tls = { options: nw_protocol_options_t? ->
                val sec = nw_tls_copy_sec_protocol_options(options)
                sec_protocol_options_add_pre_shared_key(
                    sec,
                    toDispatchData(pskMaterial.psk),
                    toDispatchData(pskMaterial.identity),
                )
            },
            configure_tcp = NW_PARAMETERS_DEFAULT_CONFIGURATION,
        )
        nw_parameters_set_include_peer_to_peer(params, loopback == null)
        return params
    }

    // ── dispatch_data <-> ByteArray (lifted verbatim from the spike) ────────────

    private fun toDispatchData(bytes: ByteArray): dispatch_data_t =
        if (bytes.isEmpty()) {
            dispatch_data_create(null, 0.convert(), null, null) // an empty array has no element to point at
        } else {
            bytes.usePinned { pinned ->
                // null destructor => NW copies the bytes, so the pinned buffer need not outlive the call.
                dispatch_data_create(pinned.addressOf(0), bytes.size.convert(), null, null)
            }
        }

    /**
     * The context routed to the one-shot receive completion (#1516). Carried as a [StableRef] through
     * the C shim's opaque `ctx` pointer so the pure-C completion block can call back into Kotlin without
     * any Obj-C→Kotlin bridge. Holds a strong ref to [connection] for the completion's lifetime (the
     * registry's ref is independent); the callback disposes the [StableRef] the moment it fires.
     */
    private class ReceiveContext(
        val api: RealNwApi,
        val id: NwConnectionId,
        val connection: nw_connection_t,
    )

    /**
     * One `nw_connection_receive` completion, staged by [onReceiveComplete] for the [bytesReceived] drain
     * to publish and then act on (#2134). [bytes] is already copied out of the mapped dispatch_data region
     * (that pointer dies with the C block), and is `null` for a completion that carried no payload — an
     * error, or a zero-length read.
     */
    private class ReceiveCompletion(
        val id: NwConnectionId,
        val connection: nw_connection_t,
        val bytes: ByteArray?,
        val hasError: Boolean,
        val errDomain: Int,
        val errCode: Int,
    )

    private companion object {
        /**
         * The C function pointer the shim invokes when a receive completes (#1516). Non-capturing (a
         * [staticCFunction] requirement): everything it needs is recovered from the [StableRef] in `ctx`,
         * which it disposes before dispatching to [onReceiveComplete]. `bytes` is valid only for the
         * duration of this call (ARC frees the mapped region once the C block returns).
         */
        private val receiveCompletion =
            staticCFunction<COpaquePointer?, COpaquePointer?, Int, Boolean, Boolean, Int, Int, Unit> {
                ctx, bytes, len, _, hasError, errDomain, errCode ->
                val ref = ctx!!.asStableRef<ReceiveContext>()
                val rc = ref.get()
                ref.dispose()
                rc.api.onReceiveComplete(rc.id, rc.connection, bytes, len, hasError, errDomain, errCode)
            }

        /** Stable discovery id for the single synthesized loopback peer (loopback mode has no Bonjour name). */
        private const val LOOPBACK_PEER_ID = "loopback-peer"
        /** The loopback interface the joiner dials the host's ephemeral port on. */
        private const val LOOPBACK_HOST = "127.0.0.1"
        private const val EVENT_BUFFER = 16
        private const val BYTES_BUFFER = 64
        private const val RECEIVE_MIN_LENGTH: UInt = 1u
        private const val RECEIVE_MAX_LENGTH: UInt = 65_536u // 64 KiB

        private const val NANOS_PER_MS: Long = 1_000_000L

        // #1479 transient-receive-error retry: EXPONENTIAL backoff (BASE·2^(n-1), capped) with a budget
        // sized so a real transient storm gets ~seconds of tolerance before we escalate to a permanent
        // close — deliberately wide because a dialled endpoint is not redialled for the seam's life
        // (#1513), so a false escalate→evict is irreversible. Schedule (budget 8): 50,100,200,400,500,
        // 500,500,500 ms ⇒ ~2.75s total while `ready`, vs the old flat 5×50ms ≈ 250ms.
        private const val RECEIVE_RETRY_BUDGET: Int = 8
        private const val RECEIVE_RETRY_BASE_MS: Int = 50
        private const val RECEIVE_RETRY_CAP_MS: Int = 500
        private const val RECEIVE_RETRY_MAX_SHIFT: Int = 16 // guards `shl` against overflow
        /** Approx total transient tolerance while `ready` before escalating (for logs/docs only). */
        private const val RECEIVE_RETRY_MAX_MS: Int = 2750

        /**
         * FIFO retention bound on [connectionStates] `Closed` entries (#1522): the newest N close markers are retained,
         * the oldest pruned. An in-flight close reconciles within milliseconds of the mark, so retaining
         * the last N is far more than enough while keeping the map from growing on a long-lived churny fabric.
         * Matched to `NwSeam.TOMBSTONE_CAP` (1024): a pruned-before-observed close marker recreates the
         * *permanent* zombie this signal exists to kill — a strictly worse symptom than a missed tombstone's
         * bounded one-frame misparse — so retention is at least as deep as the tombstone bound.
         */
        private const val CLOSED_RETENTION_CAP: Int = 1024
    }
}
