package us.tractat.kuilt.nw

import com.sun.jna.Memory
import com.sun.jna.Pointer
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A [NwNativeLib] fake that models a 2-peer host↔joiner Network.framework link
 * **without the dylib**, so the JVM-side [BridgeNwApi] callback → channel → flow
 * wiring is exercised on the Linux CI runner.
 *
 * ## Two runtimes on one fake
 * The two [BridgeNwApi] instances are constructed directly with [HOST] and
 * [JOINER] as their handles; the fake routes by handle:
 *  - [nw_start_browsing]`(JOINER, …)` fires the joiner's `endpointFound` for the
 *    single synthetic host endpoint ([ENDPOINT_ID] / [SERVICE_NAME]).
 *  - [nw_connect]`(JOINER, endpointId)` fires `connectionOpened` on BOTH sides —
 *    the joiner with the dialled endpoint, the host inbound (empty endpoint).
 *  - [nw_send_async] routes the bytes to the OTHER runtime's `bytesReceived` callback,
 *    preserving call order (synchronous, in-thread), then reports the send as taken, or keeps that report
 *    for the test to make if [holdSends] is set, as the dylib does while a peer is not reading.
 *  - [nw_disconnect] fires `connectionClosed` (unless [dropCloseEvents]) AND the
 *    drop-tolerant `connectionClosedState` (#1539) on both sides.
 *
 * Fidelity is deliberately minimal — a 2-peer deliver-through is enough to prove
 * the wiring; full-mesh conformance is the gated real-dylib test (Task 4.2).
 *
 * [sendFailsFor] lets a test force `nw_send_async` to return `-1` for a chosen
 * connection id, exercising [BridgeNwApi.send]'s throw-on-`<0` path.
 *
 * [dropCloseEvents] models the lossy close-EVENT drop (#1539): when set, [nw_disconnect]
 * SUPPRESSES the per-event `connectionClosed` callback while STILL firing the authoritative
 * `connectionClosedState` callback — proving the bridge's `closedConnections` STATE is sourced
 * from the drop-tolerant native signal, not the droppable event.
 */
internal class FakeNwNativeLib(
    private val sendFailsFor: String? = null,
    private val dropCloseEvents: Boolean = false,
) : NwNativeLib {

    /** Leave every send unreported until [completeSend], as the dylib does toward a peer that is not reading. */
    var holdSends: Boolean = false

    /** The ids of the sends [holdSends] has kept, oldest first. */
    val heldSends: MutableList<Long> = CopyOnWriteArrayList()

    /** How many times [nw_runtime_destroy] was invoked — for the close()-idempotency test. */
    var destroyCount: Int = 0
        private set

    companion object {
        val HOST: Pointer = Pointer(0x10L)
        val JOINER: Pointer = Pointer(0x11L)

        const val ENDPOINT_ID: String = "fake-endpoint"
        const val SERVICE_NAME: String = "fake-host"

        /** Connection id the joiner sees for the dialled link. */
        const val JOINER_CONN: String = "nw-1"

        /** Connection id the host sees for the accepted (inbound) link. */
        const val HOST_CONN: String = "nw-2"

        private val RUNTIME: Pointer = Pointer(0x01L)
        private val RENDEZVOUS: Pointer = Pointer(0x02L)
    }

    private val endpointFoundCbs = mutableMapOf<Pointer, NwNativeLib.EndpointFoundCallback>()
    private val connectionOpenedCbs = mutableMapOf<Pointer, NwNativeLib.ConnectionOpenedCallback>()
    private val bytesReceivedCbs = mutableMapOf<Pointer, NwNativeLib.BytesReceivedCallback>()
    private val connectionClosedCbs = mutableMapOf<Pointer, NwNativeLib.ConnectionClosedCallback>()
    private val connectionClosedStateCbs = mutableMapOf<Pointer, NwNativeLib.ConnectionClosedStateCallback>()
    private val sendCompletedCbs = mutableMapOf<Pointer, NwNativeLib.SendCompletedCallback>()
    private val viabilityCbs = mutableMapOf<Pointer, NwNativeLib.ViabilityCallback>()

    override fun kuilt_protocol_version(): Int = NwNativeLib.EXPECTED_PROTOCOL_VERSION

    override fun nw_runtime_create(psk: ByteArray, pskLen: Int, identity: ByteArray, identityLen: Int): Pointer =
        RUNTIME

    override fun nw_runtime_destroy(handle: Pointer?) {
        destroyCount++
    }

    // The loopback ABI is exercised only by the real-dylib NwBridgeLoopbackConformanceTest; this
    // P2P-routing fake models the Bonjour path, so the loopback entry points are inert stubs here.
    override fun nw_loopback_rendezvous_create(): Pointer = RENDEZVOUS

    override fun nw_loopback_rendezvous_destroy(handle: Pointer?) {}

    override fun nw_runtime_create_loopback(
        psk: ByteArray,
        pskLen: Int,
        identity: ByteArray,
        identityLen: Int,
        rendezvous: Pointer?,
        dial: Int,
    ): Pointer = if (dial == 0) HOST else JOINER

    override fun nw_set_endpoint_found_callback(handle: Pointer?, cb: NwNativeLib.EndpointFoundCallback) {
        if (handle != null) endpointFoundCbs[handle] = cb
    }

    override fun nw_set_connection_opened_callback(handle: Pointer?, cb: NwNativeLib.ConnectionOpenedCallback) {
        if (handle != null) connectionOpenedCbs[handle] = cb
    }

    override fun nw_set_bytes_received_callback(handle: Pointer?, cb: NwNativeLib.BytesReceivedCallback) {
        if (handle != null) bytesReceivedCbs[handle] = cb
    }

    override fun nw_set_connection_closed_callback(handle: Pointer?, cb: NwNativeLib.ConnectionClosedCallback) {
        if (handle != null) connectionClosedCbs[handle] = cb
    }

    override fun nw_set_connection_closed_state_callback(handle: Pointer?, cb: NwNativeLib.ConnectionClosedStateCallback) {
        if (handle != null) connectionClosedStateCbs[handle] = cb
    }

    override fun nw_set_connection_viability_callback(handle: Pointer?, cb: NwNativeLib.ViabilityCallback) {
        if (handle != null) viabilityCbs[handle] = cb
    }

    override fun nw_set_send_completed_callback(handle: Pointer?, cb: NwNativeLib.SendCompletedCallback) {
        if (handle != null) sendCompletedCbs[handle] = cb
    }

    /** Test hook: report [handle]'s send [sendId] as the dylib does, `0` for taken and negative for failed. */
    fun completeSend(handle: Pointer, sendId: Long, result: Int) {
        sendCompletedCbs[handle]?.invoke(sendId, result)
    }

    /**
     * Test hook: drive a per-connection viability transition into [handle]'s bridge, exactly as the real
     * dylib does when a connection moves `ready`↔`waiting`. There is no 2-peer op that naturally produces a
     * path-loss, so viability is fired directly (unlike the other four callbacks, which the routing ops
     * drive). [viable] `true` = path up, `false` = path lost.
     */
    fun fireViability(handle: Pointer, connectionId: String, viable: Boolean) {
        viabilityCbs[handle]?.invoke(connectionId, if (viable) 1 else 0)
    }

    // The dylib runs a forwarder of its own for each callback, so its calls about one link may arrive in any
    // order (#4498). These let a test choose it; the routing ops below always use the usual one.

    /** Test hook: report [connectionId] to [handle]'s bridge as an inbound link that has opened. */
    fun fireOpened(handle: Pointer, connectionId: String) {
        connectionOpenedCbs[handle]?.invoke(connectionId, "", "")
    }

    /** Test hook: deliver [bytes] from [connectionId]'s far end to [handle]'s bridge. */
    fun fireBytes(handle: Pointer, connectionId: String, bytes: ByteArray) {
        val mem = Memory(bytes.size.toLong()).apply { write(0, bytes, 0, bytes.size) }
        bytesReceivedCbs[handle]?.invoke(connectionId, mem, bytes.size)
    }

    /** Test hook: latch [connectionId]'s close in [handle]'s bridge. */
    fun fireClosedState(handle: Pointer, connectionId: String) {
        connectionClosedStateCbs[handle]?.invoke(connectionId, "")
    }

    override fun nw_start_listening(handle: Pointer?, serviceName: String, serviceType: String): Int = 0

    override fun nw_stop_listening(handle: Pointer?): Int = 0

    override fun nw_start_browsing(handle: Pointer?, serviceType: String): Int {
        if (handle == JOINER) endpointFoundCbs[JOINER]?.invoke(ENDPOINT_ID, SERVICE_NAME)
        return 0
    }

    override fun nw_stop_browsing(handle: Pointer?): Int = 0

    override fun nw_connect(handle: Pointer?, endpointId: String): Int {
        // The joiner dials → both ends see a connection open. The joiner carries the dialled
        // endpoint; the host's accept is inbound (empty endpoint strings).
        connectionOpenedCbs[JOINER]?.invoke(JOINER_CONN, endpointId, SERVICE_NAME)
        connectionOpenedCbs[HOST]?.invoke(HOST_CONN, "", "")
        return 1 // as in JOINER_CONN
    }

    override fun nw_disconnect(handle: Pointer?, connectionId: String): Int {
        // The authoritative drop-tolerant STATE signal fires on both sides ALWAYS (#1539) — the real
        // dylib sources it from RealNwApi.closedConnections, which never drops a close.
        connectionClosedStateCbs[HOST]?.invoke(HOST_CONN, "")
        connectionClosedStateCbs[JOINER]?.invoke(JOINER_CONN, "")
        // The lossy per-event close stream is suppressed under [dropCloseEvents], modelling a drop under
        // buffer pressure — the bridge must still learn of the close via the STATE callback above.
        if (!dropCloseEvents) {
            connectionClosedCbs[HOST]?.invoke(HOST_CONN, "")
            connectionClosedCbs[JOINER]?.invoke(JOINER_CONN, "")
        }
        return 0
    }

    override fun nw_send_async(handle: Pointer?, connectionId: String, data: ByteArray, len: Int, sendId: Long): Int {
        if (connectionId == sendFailsFor) return -1
        val target = if (handle == HOST) JOINER else HOST
        val targetConn = if (handle == HOST) JOINER_CONN else HOST_CONN
        // Copy into JNA-managed memory so the callback receives a real Pointer (as the dylib would).
        val mem = Memory(maxOf(len, 1).toLong())
        if (len > 0) mem.write(0, data, 0, len)
        bytesReceivedCbs[target]?.invoke(targetConn, mem, len)
        if (holdSends) heldSends += sendId else sendCompletedCbs[handle]?.invoke(sendId, 0)
        return 0
    }
}
