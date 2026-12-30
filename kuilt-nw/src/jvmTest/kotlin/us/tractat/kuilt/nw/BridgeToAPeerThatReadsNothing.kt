package us.tractat.kuilt.nw

import com.sun.jna.Pointer
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: a real Network.framework link through the dylib, which no virtual clock can drive
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.AssumptionViolatedException
import kotlin.time.Duration.Companion.seconds

/**
 * A [BridgeNwApi] on `libkuilt.dylib`, with a real `127.0.0.1` TLS-PSK link to a peer that reads nothing. The peer is a bare runtime with no
 * `bytesReceived` callback, so its `RealNwApi` takes one chunk off the socket and asks for no more.
 *
 * macOS-only: elsewhere [link] skips the test that calls it.
 */
internal class BridgeToAPeerThatReadsNothing : AutoCloseable {
    private var lib: NwNativeLib? = null
    private var rendezvous: Pointer? = null
    private var peer: Pointer? = null
    private var bridge: BridgeNwApi? = null

    suspend fun link(): Pair<BridgeNwApi, NwConnectionId> {
        val native = NwNativeLib.load() ?: throw AssumptionViolatedException("libkuilt.dylib is macOS-only; this test no-ops elsewhere.")
        lib = native
        val key = NwPsk.derive("stalled-send-secret", SERVICE_TYPE)
        val shared = checkNotNull(native.nw_loopback_rendezvous_create()).also { rendezvous = it }
        fun runtime(dial: Int) = checkNotNull(
            native.nw_runtime_create_loopback(key.psk, key.psk.size, key.identity, key.identity.size, shared, dial),
        )
        val host = runtime(dial = 0).also { peer = it }
        check(native.nw_start_listening(host, "host", SERVICE_TYPE) == 0)
        val api = BridgeNwApi(native, runtime(dial = 1)).also { bridge = it }
        val id = withContext(Dispatchers.Default) {
            withTimeout(BOUND) {
                val found = async(start = CoroutineStart.UNDISPATCHED) { api.endpointFound.first() }
                api.startBrowsing(SERVICE_TYPE)
                api.connect(found.await())
                api.connectionStates.first { it.isNotEmpty() }.keys.single()
            }
        }
        return api to id
    }

    /** The peer's process is gone, as far as the link can tell. */
    fun endThePeer() {
        peer?.let { lib?.nw_runtime_destroy(it) }
        peer = null
    }

    override fun close() {
        bridge?.close()
        endThePeer()
        rendezvous?.let { lib?.nw_loopback_rendezvous_destroy(it) }
    }

    private companion object {
        const val SERVICE_TYPE = "_kuilt._tcp"
        val BOUND = 10.seconds
    }
}
