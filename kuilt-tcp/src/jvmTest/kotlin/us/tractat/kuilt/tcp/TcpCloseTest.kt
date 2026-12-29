package us.tractat.kuilt.tcp

import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.InetSocketAddress
import io.ktor.network.sockets.ServerSocket
import io.ktor.network.sockets.Socket
import io.ktor.network.sockets.aSocket
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: a real socket's close, seen from the far end
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.test.RealThreadTestScope
import us.tractat.kuilt.test.assertAll
import java.io.DataInputStream
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.milliseconds

/** What the far end of a closed link still gets, whatever it sends meanwhile (#3111). */
class TcpCloseTest {
    private val scope = RealThreadTestScope(Dispatchers.IO)
    private val selector = SelectorManager(Dispatchers.IO)
    private lateinit var listener: ServerSocket
    private lateinit var dialed: Socket

    /** A far end that is no kuilt: a plain socket, which reads only when it is told to. */
    private lateinit var farEnd: java.net.Socket

    @BeforeTest
    fun connect() = runBlocking {
        listener = aSocket(selector).tcp().bind("127.0.0.1", 0)
        val accepting = scope.async { listener.accept() }
        farEnd = java.net.Socket("127.0.0.1", (listener.localAddress as InetSocketAddress).port)
        farEnd.soTimeout = 5_000
        dialed = accepting.await()
    }

    @AfterTest
    fun disconnect() {
        farEnd.close()
        dialed.close()
        listener.close()
        selector.close()
        scope.close()
    }

    /** A paced far end sends reports for what it reads, so its last ones can cross the close. */
    @Test
    fun whatTheFarEndSendsAfterTheCloseDoesNotResetIt() = real {
        val link = tcpConnection(dialed, Dispatchers.IO)
        repeat(FRAMES) { link.send(byteArrayOf(it.toByte())) }
        link.close()
        val late = runCatchingCancellable {
            repeat(3) {
                farEnd.getOutputStream().write(ByteArray(13))
                delay(50.milliseconds)
            }
        }
        val input = DataInputStream(farEnd.getInputStream())
        val got = runCatchingCancellable { List(FRAMES) { input.readFrame().single().toInt() } }
        val end = runCatchingCancellable { input.read() }
        assertAll(
            { assertEquals(Result.success(Unit), late, "the socket still takes what the far end sends") },
            { assertEquals(Result.success(List(FRAMES) { it }), got) },
            { assertEquals(Result.success(-1), end, "the stream ends, and is not reset") },
        )
    }

    /**
     * What a reset costs a kuilt far end: Ktor's read channel drops what its app has not read.
     *
     * There is more here than that channel holds, so Ktor has not seen the end when the far end sends. With less, it
     * has usually seen the end first, and then a reset does no harm.
     */
    @Test
    fun aKuiltThatStillSendsGetsEverythingSentBeforeTheClose() = real {
        val accepting = async { listener.accept() }
        val address = listener.localAddress as InetSocketAddress
        val near = tcpConnection(aSocket(selector).tcp().connect(address.hostname, address.port), Dispatchers.IO)
        val far = tcpConnection(accepting.await(), Dispatchers.IO)
        repeat(FRAMES) { near.send(ByteArray(MORE_THAN_KTOR_HOLDS / FRAMES) { _ -> it.toByte() }) }
        near.close()
        repeat(3) {
            // It may fail: the far end has gone. That is not to cost what came before.
            runCatchingCancellable { far.send(ByteArray(9)) }
            delay(50.milliseconds)
        }
        val got = mutableListOf<Int>()
        val end = runCatchingCancellable { far.incoming.collect { got += it.first().toInt() } }
        far.close()
        assertAll(
            { assertEquals(List(FRAMES) { it }, got) },
            { assertEquals(Result.success(Unit), end) },
        )
    }

    private fun DataInputStream.readFrame(): ByteArray = ByteArray(readInt()).also(::readFully)

    private fun real(body: suspend CoroutineScope.() -> Unit) = runBlocking { scope.async(block = body).await() }

    private companion object {
        const val FRAMES = 100
        const val MORE_THAN_KTOR_HOLDS = 1_300_000
    }
}
