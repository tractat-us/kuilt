package us.tractat.kuilt.tcp

import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.InetSocketAddress
import io.ktor.network.sockets.ServerSocket
import io.ktor.network.sockets.Socket
import io.ktor.network.sockets.aSocket
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: a real socket's write blocks a real thread
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.test.RealThreadTestScope
import us.tractat.kuilt.test.assertAll
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** `abort` on a socket whose peer has stopped reading, where a write is stuck and a `close` would be too (#4402). */
class TcpAbortTest {
    private val scope = RealThreadTestScope(Dispatchers.IO)
    private val selector = SelectorManager(Dispatchers.IO)
    private lateinit var listener: ServerSocket
    private lateinit var dialed: Socket
    private lateinit var accepted: Socket

    @BeforeTest
    fun connect() = runBlocking {
        listener = aSocket(selector).tcp().bind("127.0.0.1", 0)
        val accepting = scope.async { listener.accept() }
        dialed = aSocket(selector).tcp().connect("127.0.0.1", (listener.localAddress as InetSocketAddress).port)
        accepted = accepting.await()
    }

    @AfterTest
    fun disconnect() {
        accepted.close()
        dialed.close()
        listener.close()
        selector.close()
        scope.close()
    }

    @Test
    fun anAbortEndsAStuckSendAndTheReader() = runBlocking {
        val link = tcpConnection(dialed, Dispatchers.IO)
        val reader = scope.async { runCatchingCancellable { link.incoming.collect { } } }
        val sent = AtomicInteger()
        val sending = scope.async { runCatchingCancellable { while (isActive) { link.send(ByteArray(FRAME)); sent.incrementAndGet() } } }
        waitUntilStuck(sent)
        val aborted = withTimeoutOrNull(BOUND) { scope.async { link.abort() }.await() }
        val failure = withTimeoutOrNull(BOUND) { sending.await() }?.exceptionOrNull()
        val read = withTimeoutOrNull(BOUND) { reader.await() }
        val freed = withTimeoutOrNull(BOUND) { dialed.socketContext.join() }
        assertAll(
            { assertNotNull(aborted, "abort waits for nothing") },
            { assertNotNull(failure, "the stuck send ends in a failure") },
            { assertFalse(failure is CancellationException, "and not in a cancellation nobody asked for: $failure") },
            { assertIs<IOException>(read?.exceptionOrNull(), "`incoming` ends, and in a failure: nobody closed the link") },
            { assertNotNull(freed, "the socket is closed, and nothing writes to it any more") },
        )
    }

    /** Why `abort` exists: the control for the test above. */
    @Test
    fun aCloseWaitsForAPeerThatDoesNotRead() = runBlocking {
        val link = tcpConnection(dialed, Dispatchers.IO)
        val sent = AtomicInteger()
        val sending = scope.async { runCatchingCancellable { while (isActive) { link.send(ByteArray(FRAME)); sent.incrementAndGet() } } }
        waitUntilStuck(sent)
        val closing = scope.async { runCatchingCancellable { link.close() } }
        val closed = withTimeoutOrNull(2.seconds) { closing.await() }
        link.abort()
        val freed = withTimeoutOrNull(BOUND) { closing.await() }
        assertAll(
            { assertNull(closed, "the close is still waiting for the peer to read") },
            { assertNotNull(freed, "and an abort ends it") },
        )
    }

    /** The caller is on the IO dispatcher itself, where `withContext(IO)` would run the blocking write in place. */
    @Test
    fun aStuckSendDoesNotHoldItsCallersThread() = runBlocking {
        val link = tcpConnection(dialed, Dispatchers.IO)
        val sent = AtomicInteger()
        val callerIsBack = CompletableDeferred<Unit>()
        val sending = scope.async {
            // Undispatched, as a mesh starts its sends: `launch` returns when the sends first suspend.
            launch(start = CoroutineStart.UNDISPATCHED) {
                runCatchingCancellable { while (isActive) { link.send(ByteArray(FRAME)); sent.incrementAndGet() } }
            }
            callerIsBack.complete(Unit)
        }
        waitUntilStuck(sent)
        val back = callerIsBack.isCompleted
        link.abort()
        val ended = withTimeoutOrNull(BOUND) { sending.await() }
        assertAll(
            { assertTrue(back, "the caller has its thread back while the write is stuck") },
            { assertNotNull(ended, "rig: the sends ended") },
        )
    }

    private suspend fun waitUntilStuck(sent: AtomicInteger) {
        do {
            val before = sent.get()
            delay(500.milliseconds)
        } while (sent.get() > before || before == 0)
    }

    private companion object {
        const val FRAME = 64 * 1024
        val BOUND = 5.seconds
    }
}
