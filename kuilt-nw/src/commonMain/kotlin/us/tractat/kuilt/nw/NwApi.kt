package us.tractat.kuilt.nw

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import us.tractat.kuilt.core.FabricAvailability

/**
 * Shared empty default for [NwApi.connectionStates] — a single immutable, never-updated [StateFlow]
 * so the default getter allocates nothing per call. A binding that has not yet wired the underlying
 * `ready`/`waiting`/close transitions inherits "every connection's state is unknown" (an empty map).
 */
private val EMPTY_CONNECTION_STATES: StateFlow<Map<NwConnectionId, NwConnState>> =
    MutableStateFlow(emptyMap<NwConnectionId, NwConnState>()).asStateFlow()

/**
 * Shared default for [NwApi.pathState] — a single immutable, never-updated [StateFlow] holding `null`
 * ("path unknown") so the default getter allocates nothing per call. A binding that has not wired an
 * `NWPathMonitor` (e.g. the JVM dylib bridge) inherits "unknown", and the seam reports
 * [us.tractat.kuilt.core.FabricAvailability.Unknown] rather than guessing — the loom's static report
 * supplies only the ROLES, never a path verdict (#1712).
 */
private val EMPTY_PATH_STATE: StateFlow<NwPathState?> =
    MutableStateFlow<NwPathState?>(null).asStateFlow()

/**
 * Shared default for [NwApi.listenerState] — a single immutable, never-updated [StateFlow] holding
 * [NwListenerState.Unknown] so the default getter allocates nothing per call. A binding that has not wired
 * the listener's state-changed handler (the JVM dylib bridge, the test fakes that do not model a listener)
 * inherits "no listener signal", which is exactly the pre-#2449 world: `NwLoom` then never observes a
 * failure and never re-listens, as before. Wiring this is what buys a binding the retry.
 */
private val EMPTY_LISTENER_STATE: StateFlow<NwListenerState> =
    MutableStateFlow<NwListenerState>(NwListenerState.Unknown).asStateFlow()

/**
 * Shared default for [NwApi.advertisedName] — a single immutable, never-updated [StateFlow] holding `null`
 * ("this binding does not report what it is advertising") so the default getter allocates nothing per call.
 * A binding that has not wired `nw_listener_set_advertised_endpoint_changed_handler` inherits it, and a
 * `null` there means *unknown*, never *not renamed* (#2420).
 */
private val EMPTY_ADVERTISED_NAME: StateFlow<String?> =
    MutableStateFlow<String?>(null).asStateFlow()

/**
 * Thrown by [NwApi.send] when the transport did not take the bytes: the addressed [NwConnectionId] is unknown to
 * this binding or already closed (#2455), or the connection failed or closed while the send waited (#4368).
 *
 * A plain [Exception], deliberately **not** a [kotlin.coroutines.cancellation.CancellationException], so a
 * caller guarding the send with `runCatchingCancellable` sees a fabric failure rather than its own
 * structured cancellation (the same reasoning as [NwUnreachableException]).
 *
 * It does not say that nothing arrived. A send that waited may have had part of its bytes delivered before the
 * link went. Nor does a `send` that returns normally say that everything did. See [NwApi.send].
 */
public class NwSendFailedException(message: String) : Exception(message)

/**
 * Thrown by [NwApi.connect] when the dial did not become a connection: the endpoint is not one that this binding has seen, the
 * far end refused, or the session ended first.
 *
 * A plain [Exception], as [NwSendFailedException] is, and for the same reason.
 */
public class NwConnectFailedException(message: String) : Exception(message)

/**
 * Abstracts the slice of Apple's Network.framework needed by `NwLoom`.
 *
 * Implementations: `FakeNwApi` (tests, commonTest) and the real `RealNwApi`
 * (appleMain, dispatched separately).
 *
 * Unlike a single-peer accept/initiate handshake API, `NwApi` is stream-oriented
 * and multi-connection: it hosts (advertise + listen) and
 * joins (browse + connect) concurrently, and every accepted or dialled link gets its
 * own [NwConnectionId]. Framing and handshake semantics live above this layer — this
 * interface only moves raw bytes over an already-open connection.
 *
 * ## The end of a session
 * A closing seam stops collecting and calls [disconnect] on every connection it knows of, on all of them at the same time. When they have returned, it calls
 * [stopListening] and then [stopBrowsing], whether or not its caller is cancelled. A [startListening] or
 * [startBrowsing] still in progress is cancelled and waited for first, so none overlaps or follows the stops.
 * `close` waits for each of these calls, so they must return.
 *
 * The seam cannot name a dial still in progress, or a connection that opened too late for it to hear
 * of. So **after that a binding must hold no connection**: it closes any it still has, gives up what it is
 * dialling, and refuses what comes later, until [startListening] or [startBrowsing] begins the next session.
 * Otherwise the far end keeps a link that nobody here reads (#4367).
 */
public interface NwApi {

    /** Reports whether the underlying fabric is usable on this runtime. */
    public fun availability(): FabricAvailability

    // ── host role ────────────────────────────────────────────────────────────

    /** Begin advertising [serviceName] under Bonjour service type [serviceType] and accept inbound connections. */
    public suspend fun startListening(serviceName: String, serviceType: String)

    /** Stop listening/advertising. No-op if not listening. With browsing stopped too, the session is over: see [NwApi]. */
    public suspend fun stopListening()

    // ── join role ────────────────────────────────────────────────────────────

    /** Begin browsing for endpoints advertising Bonjour service type [serviceType]. */
    public suspend fun startBrowsing(serviceType: String)

    /** Stop browsing. No-op if not browsing. With listening stopped too, the session is over: see [NwApi]. */
    public suspend fun stopBrowsing()

    /**
     * Dial a discovered [endpoint], and wait until the new connection has opened. [connectionOpened] names it.
     *
     * **It may wait for ever**, since a dial to a phone that sleeps gets no answer. Whoever calls it sets the limit. Cancelling the
     * caller gives the dial up: nothing of it may open later.
     *
     * A binding of yours that cannot tell may return as soon as the dial is under way. `NwLoom` then dials again after its back-off,
     * whether or not that dial is still in progress.
     *
     * @throws NwConnectFailedException if it did not open. A binding may throw another ordinary exception, but no cancellation.
     */
    public suspend fun connect(endpoint: NwEndpoint)

    /** Tear down the connection identified by [connectionId]. No-op if already closed. */
    public suspend fun disconnect(connectionId: NwConnectionId)

    // ── data ─────────────────────────────────────────────────────────────────

    /**
     * Send raw [bytes] over [connectionId], and wait until the transport has taken them. Framing is the caller's
     * responsibility.
     *
     * **Taken is not delivered.** The transport has the bytes in its own buffers, and they are lost if the link
     * breaks before they arrive. So a normal return must not be read as an acknowledgement. Such a loss surfaces
     * via [connectionClosed] (the fast reason-carrying path), backstopped by the drop-tolerant [connectionStates]
     * `Closed` STATE; together they remain the authoritative teardown signal.
     *
     * **The wait has no bound of its own (#4368).** A transport stops taking bytes when a peer stops reading, so a
     * send toward a stalled peer lasts until that peer reads or the connection closes. This is what lets a caller
     * pace itself; without it, unread bytes pile up in memory. [disconnect] ends a send in flight.
     *
     * **A failure MUST throw [NwSendFailedException]**, whether it is known at once, because [connectionId] is
     * unknown or already closed, or comes while the send waits, because the transport reports an error or the
     * connection closes first. `NwSeam` treats a throw as its cue to evict that connection, and a frame lost in
     * silence is what made the #2425 wedge undiagnosable (#2455).
     *
     * Cancelling the caller ends the wait. It does not take the bytes back: they may still go out, all of them.
     *
     * @throws NwSendFailedException if the transport did not take the bytes.
     */
    public suspend fun send(connectionId: NwConnectionId, bytes: ByteArray)

    // ── event flows ──────────────────────────────────────────────────────────

    /** Emits when a remote endpoint is found while browsing. */
    public val endpointFound: Flow<NwEndpoint>

    /**
     * Emits when a previously-discovered endpoint is removed while browsing — the browse-time inverse of
     * [endpointFound]. A consumer maintaining a discovery roster (e.g. `NwLoom.visiblePeers`) prunes the
     * endpoint on this signal so departed peers don't accumulate as ghosts (#1447).
     *
     * Best-effort and lossy like the other event streams. A binding that has not wired the underlying
     * browser removal callback inherits the **empty default** — no removals are ever reported, so a
     * discovery roster keyed off it simply never shrinks (the pre-#1447 behaviour), rather than being
     * forced to implement removal before the ABI lands. `RealNwApi` (appleMain) and the test fakes
     * override it. A removal is best-effort: it may be missed (a browser cancel, TXT-record churn), so a
     * consumer must never treat the roster as authoritative membership — that is `Seam.peers`' job.
     */
    public val endpointLost: Flow<NwEndpoint>
        get() = emptyFlow()

    /** Emits when a connection is established — accepted (host role) or dialled (join role). */
    public val connectionOpened: Flow<NwConnectionOpened>

    /** Emits when a byte chunk arrives on a connection. */
    public val bytesReceived: Flow<NwBytesReceived>

    /**
     * Emits when a connection closes, locally or remotely initiated — the fast, reason-carrying close path.
     *
     * This is a **lossy** event stream (a full buffer drops the event under backpressure), so it is NOT the
     * sole teardown authority: a dropped `failed`/`cancelled` close would otherwise strand a zombie peer that
     * no other signal evicts (#1522). [connectionStates] is the drop-tolerant STATE backstop — a close is
     * reflected there (as [NwConnState.Closed]) whether or not this event survives. `NwSeam` consumes both;
     * whichever observes the closure first tears the connection, the other is an idempotent no-op.
     */
    public val connectionClosed: Flow<NwConnectionClosed>

    /**
     * The per-connection **latest lifecycle state**: each connection's [NwConnectionId] mapped to its current
     * [NwConnState] — [NwConnState.Viable] (path up), [NwConnState.PathLost] (path unsatisfied), or
     * [NwConnState.Closed] (terminally torn, carrying the raw close reason). This ONE drop-tolerant STATE
     * signal unifies the two former parallel maps — `connectionViability` (#1509) and `closedConnections`
     * (#1522) — into a single total sum type (#1539). A connection absent from the map has never established.
     *
     * It is **state, not an event stream**, and it drives two `NwSeam` reconciliations at once:
     *  - **Path loss / recovery (#1478).** Network.framework moves a connection that loses its route from
     *    `ready` to `waiting` (NOT `failed`), so no [NwConnectionClosed] ever fires — the peer is silently
     *    unreachable. The seam arms a bounded grace timer while a connection is [NwConnState.PathLost] and
     *    cancels it on recovery to [NwConnState.Viable]; if the path never recovers the peer is torn.
     *  - **Terminal teardown (#1522).** [NwConnState.Closed] is the drop-tolerant backstop for the lossy
     *    [connectionClosed] event: a `failed`/`cancelled` close dropped under buffer pressure would otherwise
     *    strand a zombie peer. The seam tears any still-tracked connection whose state is [NwConnState.Closed],
     *    IMMEDIATELY and with no grace timer.
     *
     * Modelling it as a **[StateFlow] of the latest value per connection** (rather than a lossy `tryEmit`
     * event flow) makes it **drop-tolerant**: intermediate transitions may coalesce under backpressure, but
     * the LATEST value per connection is never lost. [NwConnState.Closed] is furthermore **terminal, monotone
     * and dominant** — producers latch it so a late [NwConnState.Viable]/[NwConnState.PathLost] for a closed
     * id can never overwrite it (so a closure can never be conflated away the way a boolean live-set's
     * presence-then-absence would be under the same starvation that drops the event).
     *
     * **Absence means NOTHING.** A connection absent from this map may be live, dialling, or never-having-existed
     * — never infer a closure from a key being absent. The ONLY positive signal is a key's *presence* with a
     * [NwConnState.Closed] value.
     *
     * Defaults to a never-updated empty map so a binding that has not yet wired the underlying transitions
     * inherits "every connection's state is unknown" rather than being forced to implement it before the ABI
     * lands. `RealNwApi` (appleMain), `BridgeNwApi` (JVM), and the test fakes override it.
     */
    public val connectionStates: StateFlow<Map<NwConnectionId, NwConnState>>
        get() = EMPTY_CONNECTION_STATES

    /**
     * The device's live network-path state (`NWPathMonitor`), or `null` while unknown. This is what
     * makes a seam's [us.tractat.kuilt.core.Seam.capability] reactive: as the path goes up/down, swaps
     * Wi-Fi↔cellular, or the Local-Network permission is denied, a fresh [NwPathState] appears here and
     * the seam folds its [toAvailability] into the live capability.
     *
     * Modelled as latest-value **[StateFlow] state** (not a lossy event stream) — the current path is a
     * level, and a late subscriber must see the latest value, never miss it. Defaults to a never-updated
     * `null` ("unknown") so a binding without a real monitor (the JVM bridge) inherits "unknown" and the
     * seam reports [us.tractat.kuilt.core.FabricAvailability.Unknown] rather than guessing — the loom's
     * static report supplies only the ROLES, never a path verdict (#1712). Wiring a monitor here is
     * therefore what takes a binding's seam OFF that floor; nothing else can. `RealNwApi` (appleMain)
     * drives it from `nw_path_monitor_*`; the test fakes expose a controllable `MutableStateFlow` so no
     * test touches the OS path monitor.
     */
    public val pathState: StateFlow<NwPathState?>
        get() = EMPTY_PATH_STATE

    /**
     * This peer's **inbound listener** state (#2449) — whether [startListening] actually produced a bound,
     * advertising listener, and if not, the decoded `nw_error_t` saying why.
     *
     * [startListening] is a `suspend fun … : Unit` whose verdict arrives *later*, on a GCD callback, so
     * before this flow existed a caller was **structurally incapable** of learning the listen had failed:
     * the `runCatchingCancellable` around the call can only catch a synchronous throw, and Network.framework
     * does not throw one. A listener refused at bind — or torn by the OS while the app was suspended and
     * refused on the way back — was therefore silent and terminal. The 2026-08-17 field capture is that
     * case: both peers logged a listener failure ~99 s apart, neither ever listened again, and the session
     * never re-formed. There was no retry because there was no signal.
     *
     * Modelled as latest-value **[StateFlow] state** for the same reason [pathState] is: "is my listener
     * up?" is a level, and a late subscriber must see the current answer rather than miss the transition.
     * Defaults to a never-updated [NwListenerState.Unknown] so a binding that has not wired the underlying
     * state-changed handler inherits the pre-#2449 behaviour (no signal ⇒ no retry) rather than being forced
     * to implement it before the ABI lands. `RealNwApi` (appleMain) drives it from
     * `nw_listener_set_state_changed_handler`; the test fake exposes controllable hooks.
     *
     * **A [NwListenerState.Failed] here is not a connection teardown.** Established peers keep working —
     * only new *inbound* links are refused — which is precisely why the failure is invisible until someone
     * tries to (re)join. `NwLoom` re-listens with bounded back-off, re-armed on a [pathState] change,
     * or goes on slowly if [pathState] is `null`.
     */
    public val listenerState: StateFlow<NwListenerState>
        get() = EMPTY_LISTENER_STATE

    /**
     * The Bonjour instance name this device is **actually** advertising right now, or `null` while unknown
     * (#2420).
     *
     * It is **not** the name [startListening] was asked for. mDNS resolves an instance-name collision by
     * renaming the *later* advertiser — `alice` becomes `alice (2)` — and the rename lands on a callback,
     * after the listener is already up. So the requested name is what this peer *meant* to publish and this
     * is what a browser will actually see, and they come apart exactly in the case that matters: a dial
     * armed for the requested name then resolves to whoever else is holding it (#2416). In the 2026-08-15
     * two-phone session the rename landed 6 s after the fatal dial and was visible only from the *other*
     * handset, because nothing on the renamed device was watching for it.
     *
     * Modelled as latest-value **[StateFlow]** for the same reason [listenerState] is: "what am I called?"
     * is a level. Defaults to a never-updated `null` so a binding that has not wired
     * `nw_listener_set_advertised_endpoint_changed_handler` (the JVM bridge, the fakes that model no
     * listener) inherits "unknown" — which is deliberately NOT the same as "not renamed", and the formation
     * dump renders it as `?` rather than claiming agreement. `RealNwApi` (appleMain) drives it.
     */
    public val advertisedName: StateFlow<String?>
        get() = EMPTY_ADVERTISED_NAME
}
