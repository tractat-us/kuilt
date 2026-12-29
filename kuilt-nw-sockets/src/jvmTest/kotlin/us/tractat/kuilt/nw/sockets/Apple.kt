package us.tractat.kuilt.nw.sockets

import com.sun.jna.Callback
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: the dylib's calls block until Network.framework answers, so they need a thread of their own
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import org.junit.AssumptionViolatedException
import us.tractat.kuilt.core.FabricAvailability
import us.tractat.kuilt.nw.NwApi
import us.tractat.kuilt.nw.NwBytesReceived
import us.tractat.kuilt.nw.NwConnState
import us.tractat.kuilt.nw.NwConnectionClosed
import us.tractat.kuilt.nw.NwConnectionId
import us.tractat.kuilt.nw.NwConnectionOpened
import us.tractat.kuilt.nw.NwEndpoint
import us.tractat.kuilt.nw.NwPskMaterial
import us.tractat.kuilt.nw.NwSendFailedException
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress

/** One `RealNwApi` in the dylib, holding a room's key. It has no Bonjour: [dials] says whether it dials or is dialled. */
internal class Apple(key: NwPskMaterial, val dials: Boolean, val meeting: AppleMeeting = AppleMeeting()) {
    private val lib = meeting.lib
    private val rendezvous = meeting.rendezvous
    private val runtime = checkNotNull(
        lib.nw_runtime_create_loopback(key.psk, key.psk.size, key.identity, key.identity.size, rendezvous, if (dials) 1 else 0),
    )
    private val found = Channel<String>(Channel.UNLIMITED)
    private val received = Channel<ByteArray>(Channel.UNLIMITED)
    val opened = Channel<String>(Channel.UNLIMITED)
    val closed = Channel<String>(Channel.UNLIMITED)

    private val foundEvents = events<NwEndpoint>()
    private val openedEvents = events<NwConnectionOpened>()
    private val bytesEvents = events<NwBytesReceived>()
    private val closedEvents = events<NwConnectionClosed>()
    private val states = MutableStateFlow<Map<NwConnectionId, NwConnState>>(emptyMap())

    /** The same events as `NwApi` reports them, for an `NwLoom` over this runtime. */
    val api: NwApi = AppleNwApi()

    // Held here because JNA frees a callback nobody references, and the dylib would then call freed memory.
    private val onFound = AppleLib.Found { id, name ->
        found.trySend(id)
        foundEvents.tryEmit(NwEndpoint(id, name))
    }
    private val onOpened = AppleLib.Opened { id, endpoint, name ->
        opened.trySend(id)
        states.update { it + (NwConnectionId(id) to NwConnState.Viable) }
        openedEvents.tryEmit(NwConnectionOpened(NwConnectionId(id), if (endpoint.isEmpty()) null else NwEndpoint(endpoint, name)))
    }
    private val onBytes = AppleLib.Bytes { id, data, count ->
        val bytes = data.getByteArray(0, count)
        received.trySend(bytes)
        bytesEvents.tryEmit(NwBytesReceived(NwConnectionId(id), bytes))
    }
    private val onClosed = AppleLib.Closed { id, reason ->
        closed.trySend(id)
        states.update { it + (NwConnectionId(id) to NwConnState.Closed(reason)) }
        closedEvents.tryEmit(NwConnectionClosed(NwConnectionId(id), reason))
    }

    init {
        lib.nw_set_endpoint_found_callback(runtime, onFound)
        lib.nw_set_connection_opened_callback(runtime, onOpened)
        lib.nw_set_bytes_received_callback(runtime, onBytes)
        lib.nw_set_connection_closed_state_callback(runtime, onClosed)
    }

    suspend fun listen(): InetSocketAddress = withContext(Dispatchers.IO) {
        check(lib.nw_start_listening(runtime, "apple", SERVICE_TYPE) == 0)
        InetSocketAddress(InetAddress.getLoopbackAddress(), meeting.awaitPort())
    }

    suspend fun dial(host: InetSocketAddress) = withContext(Dispatchers.IO) {
        meeting.setPort(host.port)
        check(lib.nw_start_browsing(runtime, SERVICE_TYPE) == 0)
        check(lib.nw_connect(runtime, found.receive()) > 0) // the number of the dial
    }

    suspend fun send(connection: String, bytes: ByteArray) = withContext(Dispatchers.IO) {
        check(lib.nw_send(runtime, connection, bytes, bytes.size) == 0)
    }

    suspend fun hangUp(connection: String) = withContext(Dispatchers.IO) {
        check(lib.nw_disconnect(runtime, connection) == 0)
    }

    suspend fun receiveExactly(count: Int): ByteArray {
        val got = ByteArrayOutputStream()
        while (got.size() < count) got.write(received.receive())
        return got.toByteArray()
    }

    suspend fun use(body: suspend (Apple) -> Unit) {
        try {
            body(this)
        } finally {
            lib.nw_runtime_destroy(runtime)
        }
    }

    /** Never full in these tests, which send a few frames. [NwApi] forbids dropping any. */
    private fun <T> events() = MutableSharedFlow<T>(extraBufferCapacity = 10_000)

    private inner class AppleNwApi : NwApi {
        override val endpointFound = foundEvents
        override val endpointLost = emptyFlow<NwEndpoint>()
        override val connectionOpened = openedEvents
        override val bytesReceived = bytesEvents
        override val connectionClosed = closedEvents
        override val connectionStates = states
        override fun availability(): FabricAvailability = FabricAvailability.Available
        override suspend fun startListening(serviceName: String, serviceType: String) = call { nw_start_listening(runtime, serviceName, serviceType) }
        override suspend fun stopListening() = call { nw_stop_listening(runtime) }
        override suspend fun startBrowsing(serviceType: String) = call { nw_start_browsing(runtime, serviceType) }
        override suspend fun stopBrowsing() = call { nw_stop_browsing(runtime) }
        /** Returns as soon as the dial is under way. */
        override suspend fun connect(endpoint: NwEndpoint) = call { minOf(nw_connect(runtime, endpoint.id), 0) }
        override suspend fun disconnect(connectionId: NwConnectionId) = call { nw_disconnect(runtime, connectionId.value) }
        override suspend fun send(connectionId: NwConnectionId, bytes: ByteArray) {
            val sent = withContext(Dispatchers.IO) { lib.nw_send(runtime, connectionId.value, bytes, bytes.size) }
            if (sent != 0) throw NwSendFailedException("Network.framework refused to send on ${connectionId.value}")
        }

        private suspend fun call(request: AppleLib.() -> Int) = withContext(Dispatchers.IO) {
            check(lib.request() == 0) { "Network.framework refused" }
        }
    }
}

/**
 * Where a listening runtime leaves its port for the one that dials it. Two [Apple]s that share one meet each
 * other. Never freed: the dylib must be done with both runtimes first, and it is one small object a test.
 */
internal class AppleMeeting {
    val lib: AppleLib = AppleLib.load()
    val rendezvous: Pointer = checkNotNull(lib.nw_loopback_rendezvous_create())

    /** The port the listening runtime was given, once it has one. */
    suspend fun awaitPort(): Int = withContext(Dispatchers.IO) {
        lib.nw_loopback_rendezvous_await_port(rendezvous, 20_000).also { check(it > 0) { "Network.framework did not bind" } }
    }

    /** Has the dialling runtime dial [port]. */
    fun setPort(port: Int) {
        check(lib.nw_loopback_rendezvous_set_port(rendezvous, port) == 0)
    }
}

/** The part of the bridge's C interface these tests call. `:kuilt-nw` keeps its own internal. */
@Suppress("FunctionName")
internal interface AppleLib : Library {
    fun nw_loopback_rendezvous_create(): Pointer?
    fun nw_loopback_rendezvous_await_port(handle: Pointer, timeoutMillis: Int): Int
    fun nw_loopback_rendezvous_set_port(handle: Pointer, port: Int): Int
    fun nw_runtime_create_loopback(
        psk: ByteArray,
        pskLen: Int,
        identity: ByteArray,
        identityLen: Int,
        rendezvous: Pointer,
        dial: Int,
    ): Pointer?

    fun nw_runtime_destroy(handle: Pointer)
    fun nw_set_endpoint_found_callback(handle: Pointer, callback: Found)
    fun nw_set_connection_opened_callback(handle: Pointer, callback: Opened)
    fun nw_set_bytes_received_callback(handle: Pointer, callback: Bytes)
    fun nw_set_connection_closed_state_callback(handle: Pointer, callback: Closed)
    fun nw_start_listening(handle: Pointer, serviceName: String, serviceType: String): Int
    fun nw_stop_listening(handle: Pointer): Int
    fun nw_start_browsing(handle: Pointer, serviceType: String): Int
    fun nw_stop_browsing(handle: Pointer): Int
    fun nw_connect(handle: Pointer, endpointId: String): Int
    fun nw_disconnect(handle: Pointer, connectionId: String): Int
    fun nw_send(handle: Pointer, connectionId: String, data: ByteArray, len: Int): Int

    fun interface Found : Callback {
        fun invoke(endpointId: String, serviceName: String)
    }

    fun interface Opened : Callback {
        fun invoke(connectionId: String, endpointId: String, serviceName: String)
    }

    fun interface Bytes : Callback {
        fun invoke(connectionId: String, data: Pointer, len: Int)
    }

    fun interface Closed : Callback {
        fun invoke(connectionId: String, reason: String)
    }

    companion object {
        /**
         * Held for as long as the process runs. JNA itself keeps only a weak reference, and once that is
         * collected the next load maps a **second** copy of the dylib beside the first. The two share one
         * Objective-C runtime, so one's calls land in the other, and the process crashes.
         */
        private val library: AppleLib by lazy { Native.load("kuilt", AppleLib::class.java) }

        fun load(): AppleLib {
            val onAppleSilicon = "mac" in System.getProperty("os.name").lowercase() && System.getProperty("os.arch") == "aarch64"
            if (!onAppleSilicon) throw AssumptionViolatedException("Network.framework needs a Mac")
            return library
        }
    }
}
