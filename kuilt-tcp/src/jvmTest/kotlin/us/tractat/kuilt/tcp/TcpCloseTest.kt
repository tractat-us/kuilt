package us.tractat.kuilt.tcp

import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.InetSocketAddress
import io.ktor.network.sockets.ServerSocket
import io.ktor.network.sockets.Socket
import io.ktor.network.sockets.aSocket
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: a real socket's close, seen from the far end
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.test.RealThreadTestScope
import us.tractat.kuilt.test.assertAll
import java.io.DataInputStream
import java.util.concurrent.Executors
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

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

    /** The far end neither closes nor sends. A link in use reads all the while, and that read has to end too. */
    @Test
    fun aCloseWaitsForNobody() = real {
        val link = tcpConnection(dialed, Dispatchers.IO, Lateness(time = 1.minutes))
        val reading = async { runCatchingCancellable { link.incoming.collect { } } }
        delay(100.milliseconds)
        val closed = withTimeoutOrNull(BOUND) { link.close() }
        val read = withTimeoutOrNull(BOUND) { reading.await() }
        assertAll(
            { assertNotNull(closed, "the close returned") },
            { assertNotNull(read, "`incoming` ended") },
            { assertTrue(dialed.socketContext.isActive, "rig: the socket still waits for the far end") },
        )
    }

    @Test
    fun aFarEndThatNeverClosesHoldsTheSocketForSoLong() = real {
        val link = tcpConnection(dialed, Dispatchers.IO, Lateness(time = 1.seconds))
        link.close()
        delay(500.milliseconds)
        val heldAtFirst = dialed.socketContext.isActive
        val closed = closesWithin(BOUND)
        assertAll({ assertTrue(heldAtFirst, "it was given time") }, { assertTrue(closed) })
    }

    @Test
    fun aFarEndThatNeverStopsSendingHoldsTheSocketForSoMuch() = real {
        val link = tcpConnection(dialed, Dispatchers.IO, Lateness(time = 1.minutes, bytes = 1024 * 1024))
        link.close()
        farEnd.getOutputStream().write(ByteArray(512 * 1024))
        delay(200.milliseconds)
        val heldAtFirst = dialed.socketContext.isActive
        val sending = launch { runCatchingCancellable { while (isActive) farEnd.getOutputStream().write(ByteArray(64 * 1024)) } }
        val closed = closesWithin(BOUND)
        farEnd.close()
        sending.join()
        assertAll({ assertTrue(heldAtFirst, "it was let finish") }, { assertTrue(closed) })
    }

    /** Most closes: the socket goes at once, with no limit to wait out. */
    @Test
    fun aFarEndThatClosesTooFreesTheSocketAtOnce() = real {
        val link = tcpConnection(dialed, Dispatchers.IO, Lateness(time = 1.minutes))
        link.close()
        farEnd.shutdownOutput()
        assertTrue(closesWithin(BOUND))
    }

    @Test
    fun anAbortCutsAClosedLinkThatStillWaits() = real {
        val link = tcpConnection(dialed, Dispatchers.IO, Lateness(time = 1.minutes))
        link.close()
        delay(100.milliseconds)
        val waited = dialed.socketContext.isActive
        link.abort()
        val closed = closesWithin(BOUND)
        assertAll({ assertTrue(waited, "rig: it was waiting for the far end") }, { assertTrue(closed) })
    }

    /** The dispatcher was shut down before the link, so nothing can wait for the far end. The socket is still closed. */
    @Test
    fun aDispatcherThatIsGoneStillFreesTheSocket() = real {
        val io = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val link = tcpConnection(dialed, io, Lateness(time = 1.minutes))
        io.close()
        link.close()
        assertTrue(closesWithin(BOUND))
    }

    private suspend fun closesWithin(bound: Duration): Boolean = withTimeoutOrNull(bound) { dialed.socketContext.join() } != null

    private fun DataInputStream.readFrame(): ByteArray = ByteArray(readInt()).also(::readFully)

    private fun real(body: suspend CoroutineScope.() -> Unit) = runBlocking { scope.async(block = body).await() }

    private companion object {
        const val FRAMES = 100
        val BOUND = 5.seconds
        const val MORE_THAN_KTOR_HOLDS = 1_300_000
    }
}
