package us.tractat.kuilt.nw.sockets

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import us.tractat.kuilt.stream.DEFAULT_MAX_FRAME_SIZE
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private const val READ_CHUNK_BYTES = 16 * 1024
private const val SEND_CHUNK_BYTES = 64 * 1024

/**
 * An open, encrypted link to one peer, carrying raw bytes both ways. Framing is the caller's job: a
 * [receive] returns whatever has arrived, not what one [send] sent.
 *
 * Made by [PskSockets.dial] or [PskSockets.serve], and owned by whoever got it. It holds one socket and
 * no thread, and [close] is the only release it needs.
 *
 * **Cancelling a [send] or [receive] in progress closes the link.** A stream cut in the middle of an
 * operation has lost its place, and no later operation could be trusted.
 *
 * The link does not notice a peer that vanished without closing (a phone out of range). It stays open
 * until a send fails or the caller closes it; liveness belongs to the layer above.
 *
 * @param closeTimeout how long [close] may wait to say goodbye.
 * @param lateness how long a closed link then keeps its socket for the peer to close too.
 * @param scope where that wait runs. Cancelling it closes the socket of a closed link at once.
 */
internal class PskSocketLink(
    private val socket: AsyncSocket,
    private val tls: PskTls,
    private val closeTimeout: Duration,
    private val lateness: Lateness,
    private val scope: CoroutineScope,
) {
    /** Held across encrypting and writing, so that records reach the wire in the order they were made. */
    private val writing = Mutex()
    private val closing = AtomicBoolean(false)
    private val incoming = ByteArray(READ_CHUNK_BYTES)

    /** Held by whoever reads the socket: [receive], and after [close] has said goodbye the wait for the peer. */
    private val reading = Mutex()

    /** Under [reading]. A read that [receive] left behind, and that the next one has to wait for. */
    private var unfinishedRead: Deferred<Int>? = null

    /** Complete once the goodbye is out, or the socket closed. Takes [receive] off the socket. */
    private val over = Job()

    /** Whether the link can still be used. Its socket can be open for a while longer: see [close]. */
    val isOpen: Boolean get() = !over.isCompleted && socket.isOpen

    /** Whether the link still holds its socket. */
    val holdsSocket: Boolean get() = socket.isOpen

    /** Which of this machine's addresses it runs on, or `null` once the socket is closed. */
    val ownAddress: InetAddress? get() = socket.ownAddress

    /** This end's address and port, or `null` once the socket is closed. */
    val ownEnd: InetSocketAddress? get() = socket.ownEnd

    /** The peer's address and port, or `null` once the socket is closed or the peer has gone. */
    val peerEnd: InetSocketAddress? get() = socket.peerEnd

    /**
     * Waits for bytes from the peer. Returns `null` once the link is closed, by [close] or by the peer
     * saying goodbye. A link cut without a goodbye throws, because bytes may be missing.
     *
     * If the peer sends something that is not valid TLS, the bytes that arrived intact before it come out
     * first, since each was checked on its own. Every later call throws.
     *
     * One caller at a time.
     *
     * @throws PskSocketException if the connection was cut, or carried something that is not valid TLS.
     */
    suspend fun receive(): ByteArray? = try {
        breaking("receive") { nextBytes() }
    } catch (failure: PskSocketException) {
        if (closing.get() && tls.failure == null) null else throw failure
    }

    /**
     * Sends all of [bytes], in order with other sends. Returns once the operating system has taken them,
     * which does not mean the peer has. A peer that stops reading makes this wait.
     *
     * @throws PskSocketException if the link is closed or breaks.
     */
    suspend fun send(bytes: ByteArray) {
        breaking("send") {
            writing.withLock {
                for (offset in bytes.indices step SEND_CHUNK_BYTES) {
                    socket.writeFully(tls.encrypt(bytes, offset, minOf(SEND_CHUNK_BYTES, bytes.size - offset)))
                }
            }
        }
    }

    /**
     * Says goodbye to the peer and returns, within the close timeout. A peer that has stopped reading by then is cut off.
     *
     * **The socket stays open until the peer has closed too** (#4784). What still comes in is read and thrown away. Closing
     * it sooner would answer that with a reset, and the peer could lose bytes of ours that it had not read. [lateness] ends
     * the wait for a peer that does not close.
     */
    suspend fun close() {
        if (!closing.compareAndSet(false, true)) return
        var isSaid = false
        try {
            isSaid = withContext(NonCancellable) { sayGoodbye() }
        } finally {
            over.complete()
            if (!isSaid) socket.close()
        }
        // The socket is not closed in the coroutine, which never runs in a scope that has been cancelled.
        if (isSaid) scope.launch { discardUntilPeerCloses() }.invokeOnCompletion { socket.close() }
    }

    private suspend fun sayGoodbye(): Boolean = try {
        withTimeoutOrNull(closeTimeout) {
            writing.withLock { socket.writeFully(tls.sayGoodbye()) }
            socket.finishWriting()
        } != null
    } catch (_: IOException) {
        false // The link was already broken, so there is nobody to say goodbye to.
    }

    /** Until the peer has closed, or [lateness] says it is enough. */
    private suspend fun discardUntilPeerCloses() {
        withTimeoutOrNull(lateness.total) {
            reading.withLock {
                try {
                    var left = lateness.bytes
                    while (left > 0) {
                        val read = unfinishedRead ?: socket.startRead(incoming)
                        unfinishedRead = null
                        val count = withTimeoutOrNull(lateness.silence) { read.await() } ?: break
                        if (count < 0) break
                        left -= count
                    }
                } catch (_: IOException) {
                    // It was cut, which ends the wait as well as a close does.
                }
            }
        }
    }

    /** Closes the socket at once, with no goodbye. For an owner that cannot wait, or has nothing left to say. */
    fun drop() {
        closing.set(true)
        over.complete()
        socket.close()
    }

    private suspend fun nextBytes(): ByteArray? {
        while (true) {
            tls.takePlaintext()?.let { return it }
            tls.failure?.let { throw it }
            if (tls.isClosed) {
                sendWaitingAlert()
                closeUnlessClosing()
                return null
            }
            val count = read() ?: return null
            if (count < 0) throw PskSocketException("the connection was cut without a TLS goodbye")
            takeIn(count)
        }
    }

    /** How many bytes came, or `null` once [close] has said goodbye. The read is then left to whoever waits for the peer. */
    private suspend fun read(): Int? = reading.withLock {
        if (over.isCompleted) return null
        val read = unfinishedRead ?: socket.startRead(incoming).also { unfinishedRead = it }
        try {
            select<Int?> {
                read.onAwait { it }
                over.onJoin { null }
            }?.also { unfinishedRead = null }
        } catch (cancelled: CancellationException) {
            closeUnlessClosing()
            throw cancelled
        }
    }

    private suspend fun takeIn(count: Int) {
        try {
            tls.offer(incoming, count)
        } catch (_: IOException) {
            // Kept in `tls.failure`, and thrown once what arrived before it has been handed over.
            sendWaitingAlert()
            closeUnlessClosing()
        }
    }

    /** Best effort, and never waits behind a send: that send may itself be waiting for this peer to read. */
    private suspend fun sendWaitingAlert() {
        if (!writing.tryLock()) return
        try {
            withTimeoutOrNull(closeTimeout) { socket.writeFully(tls.takeOutput()) }
        } catch (_: IOException) {
            // The caller is closing the socket and reports the failure that got it here.
        } finally {
            writing.unlock()
        }
    }

    /** [close] closes the socket itself, within its time limit, once its goodbye has gone out. */
    private fun closeUnlessClosing() {
        if (!closing.get()) socket.close()
    }

    /** Runs [block]; any IO failure ends the link, whose stream is no longer usable. */
    private suspend fun <T> breaking(operation: String, block: suspend () -> T): T = try {
        block()
    } catch (failure: IOException) {
        closeUnlessClosing()
        throw failure as? PskSocketException
            ?: PskSocketException("$operation failed, ${describeTlsFailure(failure)}", failure)
    }
}

/**
 * How long a closed link waits for its peer to close too, and for how much from it. Whichever is reached first closes
 * the socket. Nothing limits how many closed links wait at once: only peers that hold the room key can add to them.
 *
 * @property silence of the peer that ends the wait. A paced peer that is still reading what we sent reports what it takes.
 *   `:kuilt-nw` does not pace yet, so its peer can read slowly and say nothing. After this long it can lose our last bytes.
 * @property total for a peer that goes on sending.
 * @property bytes one frame of the largest size, which the peer may be in the middle of, and 1 MiB for what TLS adds to it
 *   and for what was sent around it.
 */
internal class Lateness(
    val silence: Duration = 10.seconds,
    val total: Duration = 60.seconds,
    val bytes: Long = DEFAULT_MAX_FRAME_SIZE + 1024L * 1024,
)
