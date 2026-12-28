package us.tractat.kuilt.tcp

import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.InetSocketAddress
import io.ktor.network.sockets.ServerSocket
import io.ktor.network.sockets.aSocket
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: real sockets, whose reads block their thread
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import us.tractat.kuilt.core.CloseReason
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.Pattern
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Seam
import us.tractat.kuilt.core.SeamState
import us.tractat.kuilt.core.fabric.HelloAbsentException
import us.tractat.kuilt.core.fabric.LinkSettings
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.test.assertAll
import java.io.DataInputStream
import java.net.InetAddress
import java.net.Socket
import java.net.SocketTimeoutException
import kotlin.coroutines.CoroutineContext
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A program that was written against version 1 of `docs/tcp-wire.md`, and knows nothing of kuilt: a plain socket, and
 * bytes written by hand. It talks to a [TcpLoom] as it always has, whichever of the two dialled.
 */
class TcpWireV1PeerTest {
    private val selector = SelectorManager(Dispatchers.IO)
    private lateinit var serverSocket: ServerSocket
    private val port get() = (serverSocket.localAddress as InetSocketAddress).port

    @BeforeTest
    fun listen() {
        serverSocket = runBlocking { aSocket(selector).tcp().bind("127.0.0.1", 0) }
    }

    @AfterTest
    fun stop() {
        serverSocket.close()
        selector.close()
    }

    @Test
    fun aVersion1ProgramThatDialsIsServedAsBefore() = real {
        val host = async { TcpLoom.host(serverSocket, PeerId("alice"), selector).host(Pattern("host")) }
        Socket("127.0.0.1", port).use { talks(it) { host.await() } }
    }

    @Test
    fun aVersion1ProgramThatIsDialledIsServedAsBefore() = real {
        java.net.ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { listening ->
            val joiner = async { TcpLoom.join(PeerId("alice"), selector).join(TcpAddress("127.0.0.1", listening.localPort)) }
            listening.accept().use { talks(it) { joiner.await() } }
        }
    }

    /** It connects and says nothing. The weave used to wait for it for ever. */
    @Test
    fun aProgramThatSaysNothingIsNotWaitedForForEver() = real {
        val loom = TcpLoom(
            PeerId("alice"), selector, Dispatchers.Default, Dispatchers.IO, DeliveryPolicy.Reliable, serverSocket,
            LinkSettings(greetingBound = 200.milliseconds),
        )
        Socket("127.0.0.1", port).use { silent ->
            assertFailsWith<HelloAbsentException> { loom.host(Pattern("host")) }
            val said = silent.getInputStream().readAllBytes().toHexString()
            assertEquals(FLAGGED_HELLO, said, "a Hello, and then the end of the stream")
        }
    }

    /** Every IO thread is busy, so the greeting has not begun when the caller gives up. Nobody else has the socket. */
    @Test
    fun aWeaveCancelledBeforeItsGreetingCutsTheSocket() = real {
        val io = HeldDispatcher()
        val loom = TcpLoom.host(serverSocket, PeerId("alice"), selector, ioDispatcher = io)
        Socket("127.0.0.1", port).use { dialled ->
            dialled.soTimeout = 5_000
            val weaving = launch { loom.host(Pattern("host")) }
            io.asked.await()
            weaving.cancel()
            io.release()
            weaving.join()
            val heard = runCatchingCancellable { dialled.getInputStream().read() }
            // The end of the stream, or a reset. A read that times out says that the socket is still open.
            assertFalse(heard.exceptionOrNull() is SocketTimeoutException, "the socket is still open")
            assertEquals(-1, heard.getOrDefault(-1), "and no Hello was said")
        }
    }

    /** Holds what it is given until [release], as a full thread pool does. */
    private class HeldDispatcher : CoroutineDispatcher() {
        val asked = CompletableDeferred<Unit>()
        private val released = CompletableDeferred<Unit>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            released.invokeOnCompletion { Dispatchers.IO.dispatch(context, block) }
            asked.complete(Unit)
        }

        fun release() {
            released.complete(Unit)
        }
    }

    /** Its frames come straight after its Hello, which version 1 allows, and it reads kuilt's only afterwards. */
    private suspend fun CoroutineScope.talks(socket: Socket, weave: suspend () -> Seam) {
        val says = List(FRAMES) { "bob $it".encodeToByteArray() }
        socket.getOutputStream().write((BOBS_HELLO + says.joinToString("") { it.framed() }).hexToByteArray())
        val seam = weave()
        val heard = seam.incoming.take(FRAMES).toList()
        repeat(FRAMES) { seam.broadcast("alice $it".encodeToByteArray()) }
        val input = DataInputStream(socket.getInputStream())
        val hello = input.readFrame()
        val answers = List(FRAMES) { input.readFrame().decodeToString() }
        socket.shutdownOutput()
        val rest = seam.incoming.toList()
        assertAll(
            { assertEquals(FLAGGED_HELLO, hello.framed(), "version 1 says to ignore flags, so this one may be set") },
            { assertEquals(says.map { it.decodeToString() }, heard.map { it.decodeToString() }) },
            { assertEquals(setOf(PeerId("bob")), heard.map { it.sender }.toSet()) },
            { assertEquals(List(FRAMES) { "alice $it" }, answers, "each body is one message and nothing else") },
            { assertEquals(emptyList(), rest) },
            { assertEquals(SeamState.Torn(CloseReason.RemoteRequested), seam.state.value) },
            { assertEquals(-1, input.read(), "kuilt closes its side too, and has said nothing more") },
        )
    }

    private fun ByteArray.framed(): String = size.toHexString() + toHexString()

    private fun DataInputStream.readFrame(): ByteArray = ByteArray(readInt()).also(::readFully)

    private fun real(body: suspend CoroutineScope.() -> Unit) = runBlocking(Dispatchers.IO) { withTimeout(30.seconds) { body() } }

    private companion object {
        /** More than kuilt's inbox holds. */
        const val FRAMES = 400

        const val BOBS_HELLO = "0000000c6b75696c0100000003626f62"

        /** Alice's, with flag `0001`, "paced". */
        const val FLAGGED_HELLO = "0000000e6b75696c0100010005616c696365"
    }
}
