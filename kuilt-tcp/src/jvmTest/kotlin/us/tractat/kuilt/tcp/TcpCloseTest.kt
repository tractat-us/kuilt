package us.tractat.kuilt.tcp

import io.ktor.network.selector.Selectable
import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.InetSocketAddress
import io.ktor.network.sockets.ServerSocket
import io.ktor.network.sockets.Socket
import io.ktor.network.sockets.aSocket
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: a real socket's close, seen from the far end
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.core.fabric.Connection
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.stream.DEFAULT_MAX_FRAME_SIZE
import us.tractat.kuilt.test.RealThreadTestScope
import us.tractat.kuilt.test.assertAll
import java.io.DataInputStream
import java.net.StandardSocketOptions
import java.nio.channels.SocketChannel
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail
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
    fun connect(): Unit = runBlocking {
        listener = aSocket(selector).tcp().bind("127.0.0.1", 0)
        val accepting = scope.async { listener.accept() }
        farEnd = java.net.Socket()
        farEnd.receiveBufferSize = KERNEL
        farEnd.connect(java.net.InetSocketAddress("127.0.0.1", (listener.localAddress as InetSocketAddress).port))
        farEnd.soTimeout = 5_000
        dialed = accepting.await()
        channel().setOption(StandardSocketOptions.SO_SNDBUF, KERNEL)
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

    /** The largest frame takes more than its size with its length in front, and more can follow it. */
    @Test
    fun aFarEndInTheMiddleOfTheLargestFrameGetsEverything() = real {
        val link = tcpConnection(dialed, Dispatchers.IO)
        repeat(FRAMES) { link.send(byteArrayOf(it.toByte())) }
        link.close()
        val late = runCatchingCancellable {
            farEnd.getOutputStream().write(ByteArray(4 + DEFAULT_MAX_FRAME_SIZE))
            repeat(3) {
                delay(50.milliseconds)
                farEnd.getOutputStream().write(ByteArray(13))
            }
        }
        val input = DataInputStream(farEnd.getInputStream())
        val got = runCatchingCancellable { List(FRAMES) { input.readFrame().single().toInt() } }
        assertAll(
            { assertEquals(Result.success(Unit), late, "the socket still takes what the far end sends") },
            { assertEquals(Result.success(List(FRAMES) { it }), got) },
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
        val link = tcpConnection(dialed, Dispatchers.IO, Lateness(silence = 1.minutes))
        val reading = async { runCatchingCancellable { link.incoming.collect { } } }
        delay(100.milliseconds)
        val closed = withTimeoutOrNull(BOUND) { link.close() }
        val read = withTimeoutOrNull(BOUND) { reading.await() }
        assertAll(
            { assertNotNull(closed, "the close returned") },
            { assertEquals(Result.success(Unit), read, "`incoming` ended, and not in a failure") },
            { assertTrue(dialed.socketContext.isActive, "rig: the socket still waits for the far end") },
        )
    }

    /** The rest of a frame that has started is not coming, for this end closed. That is no fault of the stream. */
    @Test
    fun aCloseInsideAFrameEndsIncomingToo() = real {
        val link = tcpConnection(dialed, Dispatchers.IO, Lateness(silence = 1.minutes))
        val reading = async { runCatchingCancellable { link.incoming.collect { } } }
        farEnd.getOutputStream().write(byteArrayOf(0, 0, 0, 9, 7))
        delay(200.milliseconds)
        link.close()
        assertEquals(Result.success(Unit), withTimeoutOrNull(BOUND) { reading.await() })
    }

    /** The app is between two reads when the link closes. Its next read is not to push the close's own out of the way. */
    @Test
    fun anAppThatReadsOnDoesNotEndTheWait() = real {
        val link = tcpConnection(dialed, Dispatchers.IO, Lateness(silence = 1.minutes))
        val taken = CompletableDeferred<Unit>()
        val closed = CompletableDeferred<Unit>()
        val reading = async {
            runCatchingCancellable {
                link.incoming.buffer(Channel.RENDEZVOUS).collect {
                    taken.complete(Unit)
                    closed.await()
                    delay(100.milliseconds)
                }
            }
        }
        farEnd.getOutputStream().write(byteArrayOf(0, 0, 0, 1, 7))
        taken.await()
        link.close()
        closed.complete(Unit)
        val read = withTimeoutOrNull(BOUND) { reading.await() }
        delay(200.milliseconds)
        assertAll(
            { assertEquals(Result.success(Unit), read) },
            { assertTrue(dialed.socketContext.isActive, "the socket still waits for the far end") },
        )
    }

    @Test
    fun aFarEndThatNeverClosesHoldsTheSocketForSoLong() = real {
        val link = tcpConnection(dialed, Dispatchers.IO, Lateness(silence = 1.seconds))
        link.close()
        delay(500.milliseconds)
        val heldAtFirst = dialed.socketContext.isActive
        val closed = closesWithin(BOUND)
        assertAll({ assertTrue(heldAtFirst, "it was given time") }, { assertTrue(closed) })
    }

    @Test
    fun aFarEndThatNeverStopsSendingHoldsTheSocketForSoMuch() = real {
        val link = tcpConnection(dialed, Dispatchers.IO, Lateness(silence = 1.minutes, bytes = 1024 * 1024))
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

    /** Never silent for long enough, and never much: only the total ends this one. */
    @Test
    fun aFarEndThatSendsALittleForEverHoldsTheSocketForSoLong() = real {
        val link = tcpConnection(dialed, Dispatchers.IO, Lateness(silence = 1.minutes, total = 1.seconds))
        link.close()
        val sending = launch {
            runCatchingCancellable {
                while (isActive) {
                    farEnd.getOutputStream().write(1)
                    delay(50.milliseconds)
                }
            }
        }
        delay(500.milliseconds)
        val heldAtFirst = dialed.socketContext.isActive
        val closed = closesWithin(BOUND)
        farEnd.close()
        sending.join()
        assertAll({ assertTrue(heldAtFirst, "it was let finish") }, { assertTrue(closed) })
    }

    /** Most closes: the socket goes at once, with no limit to wait out. */
    @Test
    fun aFarEndThatClosesTooFreesTheSocketAtOnce() = real {
        val link = tcpConnection(dialed, Dispatchers.IO, Lateness(silence = 1.minutes))
        link.close()
        farEnd.shutdownOutput()
        assertTrue(closesWithin(BOUND))
    }

    @Test
    fun anAbortCutsAClosedLinkThatStillWaits() = real {
        val link = tcpConnection(dialed, Dispatchers.IO, Lateness(silence = 1.minutes))
        link.close()
        delay(100.milliseconds)
        val waited = dialed.socketContext.isActive
        link.abort()
        val closed = closesWithin(BOUND)
        assertAll({ assertTrue(waited, "rig: it was waiting for the far end") }, { assertTrue(closed) })
    }

    /** Ktor closes a socket only once its last byte is out, however long that takes. */
    @Test
    fun aFarEndThatNeverReadsHoldsTheSocketForSoLong() = real {
        val link = tcpConnection(dialed, Dispatchers.IO, Lateness(silence = 100.milliseconds, unsent = 1.seconds))
        link.leaveSomethingUnsent()
        link.close()
        delay(600.milliseconds)
        val heldAtFirst = dialed.socketContext.isActive
        val closed = closesWithin(BOUND)
        assertAll({ assertTrue(heldAtFirst, "it was given time") }, { assertTrue(closed) })
    }

    @Test
    fun anAbortCutsAClosedLinkThatNobodyReads() = real {
        val link = tcpConnection(dialed, Dispatchers.IO, Lateness(silence = 100.milliseconds, unsent = 1.minutes))
        link.leaveSomethingUnsent()
        link.close()
        delay(500.milliseconds)
        val waited = dialed.socketContext.isActive
        link.abort()
        val closed = closesWithin(BOUND)
        assertAll({ assertTrue(waited, "rig: something was left to send") }, { assertTrue(closed) })
    }

    /** The far end reads late, but it reads: the time for that is not the time for its own close. */
    @Test
    fun aFarEndThatReadsLateGetsEverything() = real {
        val link = tcpConnection(dialed, Dispatchers.IO, Lateness(silence = 100.milliseconds))
        val sent = link.leaveSomethingUnsent()
        link.close()
        delay(1.seconds)
        val waited = dialed.socketContext.isActive
        val input = DataInputStream(farEnd.getInputStream())
        val got = runCatchingCancellable { repeat(sent) { input.readFrame() } }
        assertAll({ assertTrue(waited, "rig: something was left to send") }, { assertEquals(Result.success(Unit), got) })
    }

    /** And while it reads it reports, as a paced one does. It is a silence that is waited out, not the whole of it. */
    @Test
    fun aFarEndThatReadsSlowlyAndReportsGetsEverything() = real {
        val link = tcpConnection(dialed, Dispatchers.IO, Lateness(silence = 500.milliseconds))
        val sent = link.leaveSomethingUnsent()
        link.close()
        val input = DataInputStream(farEnd.getInputStream())
        var got = 0
        val end = runCatchingCancellable {
            repeat(sent) {
                input.readFrame()
                got++
                farEnd.getOutputStream().write(ByteArray(13))
                delay(100.milliseconds)
            }
        }
        assertAll({ assertEquals(sent, got) }, { assertEquals(Result.success(Unit), end) })
    }

    /** A link's reader holds a thread while it waits, so with a link for each thread the drain has none to start on. */
    @Test
    fun aCloseFreesTheSocketThoughItsOwnReaderHoldsTheOnlyThread() = real {
        val link = tcpConnection(dialed, Dispatchers.IO.limitedParallelism(1), Lateness(silence = 500.milliseconds))
        val reading = async { runCatchingCancellable { link.incoming.collect { } } }
        delay(200.milliseconds)
        link.close()
        val closed = closesWithin(BOUND)
        farEnd.close()
        val read = reading.await()
        assertAll({ assertTrue(closed) }, { assertEquals(Result.success(Unit), read) })
    }

    /** The thread that this link's reader gives back may go to a link that was waiting for one. */
    @Test
    fun aCloseFreesTheSocketThoughOtherLinksHoldEveryThread() = real {
        val io = Dispatchers.IO.limitedParallelism(1)
        val held = CountDownLatch(1)
        val holding = CompletableDeferred<Unit>()
        launch(io) {
            holding.complete(Unit)
            held.await()
        }
        holding.await()
        val link = tcpConnection(dialed, io, Lateness(silence = 500.milliseconds))
        link.close()
        val closed = closesWithin(BOUND)
        held.countDown()
        assertTrue(closed)
    }

    /** The dispatcher was shut down before the link. The far end still gets its time, and then the socket is closed. */
    @Test
    fun aDispatcherThatIsGoneStillFreesTheSocket() = real {
        val io = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val link = tcpConnection(dialed, io, Lateness(silence = 500.milliseconds))
        io.close()
        link.close()
        val heldAtFirst = dialed.socketContext.isActive
        val closed = closesWithin(BOUND)
        assertAll({ assertTrue(heldAtFirst, "it was given time") }, { assertTrue(closed) })
    }

    /**
     * Sends less than Ktor holds, so no send waits, and more than the kernel takes on this link, so Ktor still has the
     * rest. [connect] fixes the kernel's share: left alone, it differs from link to link. Returns the frames.
     */
    private suspend fun Connection.leaveSomethingUnsent(): Int {
        val kernel = channel().getOption(StandardSocketOptions.SO_SNDBUF) + farEnd.receiveBufferSize
        assertTrue(kernel < UNSENT_FRAMES * PIECE, "rig: the kernel takes up to $kernel bytes")
        repeat(UNSENT_FRAMES) { send(ByteArray(PIECE)) }
        return UNSENT_FRAMES
    }

    private fun channel() = (dialed as Selectable).channel as SocketChannel

    private suspend fun closesWithin(bound: Duration): Boolean = withTimeoutOrNull(bound) { dialed.socketContext.join() } != null

    private fun DataInputStream.readFrame(): ByteArray = ByteArray(readInt()).also(::readFully)

    /** A send that is stuck holds its thread, and only the end of its socket ends it: no timeout inside [body] would. */
    private fun real(body: suspend CoroutineScope.() -> Unit) = runBlocking {
        val test = scope.async(block = body)
        if (withTimeoutOrNull(LIMIT) { test.join() } == null) {
            channel().close()
            farEnd.close()
            test.cancel()
            fail("still running after $LIMIT")
        }
        test.await()
    }

    private companion object {
        const val FRAMES = 100
        const val PIECE = 64 * 1024

        /** 768 KiB. Ktor holds 1 MiB. With [KERNEL] asked for at both ends, Linux takes 256 KiB and macOS 400 KiB. */
        const val UNSENT_FRAMES = 12
        const val KERNEL = 64 * 1024
        val BOUND = 5.seconds
        val LIMIT = 30.seconds
        const val MORE_THAN_KTOR_HOLDS = 1_300_000
    }
}
