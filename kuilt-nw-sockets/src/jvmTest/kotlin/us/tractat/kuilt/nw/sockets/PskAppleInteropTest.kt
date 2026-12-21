package us.tractat.kuilt.nw.sockets

import com.sun.jna.Callback
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: the dylib's calls block until Network.framework answers, so they need a thread of their own
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.junit.AssumptionViolatedException
import us.tractat.kuilt.nw.NwPskMaterial
import us.tractat.kuilt.test.assertAll
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [PskSockets] against Apple's real Network.framework: `RealNwApi`, the binding an iPhone runs, inside
 * `libkuilt.dylib`, over loopback. Each side proves only that the other accepts it, which two copies of
 * [PskSockets] agreeing with each other cannot show.
 *
 * Loopback on one Mac: this says nothing about a phone, a real network, or Bonjour. Skipped off macOS,
 * so CI runs it only in the nightly Apple workflow.
 */
class PskAppleInteropTest {
    private val key = keyFor("swatch-oyster-42")

    /** Large enough to cross many TLS records and many reads. */
    private val up = Random(1).nextBytes(400_000)
    private val down = Random(2).nextBytes(400_001)

    private suspend fun exchange(link: PskSocketLink, apple: Apple) = coroutineScope {
        val connection = apple.opened.receive()
        launch { link.send(up) }
        launch { apple.send(connection, down) }
        val atLink = async { link.receiveExactly(down.size) }
        val atApple = async { apple.receiveExactly(up.size) }
        assertContentEquals(down, atLink.await())
        assertContentEquals(up, atApple.await())
        connection
    }

    @Test
    fun weDialNetworkFramework() = onLoopback {
        Apple(key, dials = false).use { apple ->
            val link = sockets(key).dial(apple.listen())
            exchange(link, apple)
            link.close()
            apple.closed.receive()
        }
    }

    @Test
    fun networkFrameworkDialsUs() = onLoopback {
        val host = host(sockets(key))
        Apple(key, dials = true).use { apple ->
            apple.dial(host.address)
            val link = host.accepted.receive()
            exchange(link, apple)
            link.close()
            apple.closed.receive()
        }
        host.stop()
    }

    /** What the layer above sees when an iPhone drops a link: an end, not a failure. */
    @Test
    fun networkFrameworkHangingUpEndsTheLinkCleanly() = onLoopback {
        Apple(key, dials = false).use { apple ->
            val link = sockets(key).dial(apple.listen())
            val connection = exchange(link, apple)
            apple.hangUp(connection)
            assertNull(link.receive())
        }
    }

    @Test
    fun networkFrameworkRefusesOurWrongKey() = onLoopback {
        val intruder = NwPskMaterial(psk = keyFor("another room").psk, identity = key.identity)
        Apple(key, dials = false).use { apple ->
            val address = apple.listen()
            val failure = assertFailsWith<PskSocketException> { sockets(intruder).dial(address) }
            assertAll(
                { assertTrue("the peer refused it" in failure.message.orEmpty(), failure.allMessages()) },
                { assertTrue(apple.opened.tryReceive().isFailure) },
            )
            sockets(key).dial(address).close() // the same listener takes the right key
        }
    }

    @Test
    fun weRefuseNetworkFrameworksWrongKey() = onLoopback {
        val host = host(sockets(key))
        Apple(NwPskMaterial(psk = keyFor("another room").psk, identity = key.identity), dials = true).use { apple ->
            apple.dial(host.address)
            val refusal = host.refused.receive()
            assertAll(
                { assertEquals("handshake failed, refused here: bad_record_mac", refusal.message) },
                { assertTrue(host.accepted.tryReceive().isFailure) },
            )
        }
        host.stop()
    }
}

/** One `RealNwApi` in the dylib, holding [key]. */
private class Apple(key: NwPskMaterial, dials: Boolean) {
    private val lib = AppleLib.load()
    private val rendezvous = checkNotNull(lib.nw_loopback_rendezvous_create())
    private val runtime = checkNotNull(
        lib.nw_runtime_create_loopback(key.psk, key.psk.size, key.identity, key.identity.size, rendezvous, if (dials) 1 else 0),
    )
    private val found = Channel<String>(Channel.UNLIMITED)
    private val received = Channel<ByteArray>(Channel.UNLIMITED)
    val opened = Channel<String>(Channel.UNLIMITED)
    val closed = Channel<String>(Channel.UNLIMITED)

    // Held here because JNA frees a callback nobody references, and the dylib would then call freed memory.
    private val onFound = AppleLib.Found { id, _ -> found.trySend(id) }
    private val onOpened = AppleLib.Opened { id, _, _ -> opened.trySend(id) }
    private val onBytes = AppleLib.Bytes { _, data, count -> received.trySend(data.getByteArray(0, count)) }
    private val onClosed = AppleLib.Closed { id, _ -> closed.trySend(id) }

    init {
        lib.nw_set_endpoint_found_callback(runtime, onFound)
        lib.nw_set_connection_opened_callback(runtime, onOpened)
        lib.nw_set_bytes_received_callback(runtime, onBytes)
        lib.nw_set_connection_closed_state_callback(runtime, onClosed)
    }

    suspend fun listen(): InetSocketAddress = withContext(Dispatchers.IO) {
        check(lib.nw_start_listening(runtime, "apple", SERVICE_TYPE) == 0)
        val port = lib.nw_loopback_rendezvous_await_port(rendezvous, 20_000)
        check(port > 0) { "Network.framework did not bind" }
        InetSocketAddress(InetAddress.getLoopbackAddress(), port)
    }

    suspend fun dial(host: InetSocketAddress) = withContext(Dispatchers.IO) {
        check(lib.nw_loopback_rendezvous_set_port(rendezvous, host.port) == 0)
        check(lib.nw_start_browsing(runtime, SERVICE_TYPE) == 0)
        check(lib.nw_connect(runtime, found.receive()) == 0)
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
            lib.nw_loopback_rendezvous_destroy(rendezvous)
        }
    }
}

/** The part of the bridge's C interface this test calls. `:kuilt-nw` keeps its own internal. */
@Suppress("FunctionName")
private interface AppleLib : Library {
    fun nw_loopback_rendezvous_create(): Pointer?
    fun nw_loopback_rendezvous_destroy(handle: Pointer)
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
    fun nw_start_browsing(handle: Pointer, serviceType: String): Int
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
        fun load(): AppleLib {
            val onAppleSilicon = "mac" in System.getProperty("os.name").lowercase() && System.getProperty("os.arch") == "aarch64"
            if (!onAppleSilicon) throw AssumptionViolatedException("Network.framework needs a Mac")
            return Native.load("kuilt", AppleLib::class.java)
        }
    }
}
