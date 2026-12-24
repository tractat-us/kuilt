package us.tractat.kuilt.nw.sockets

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration

private const val READ_CHUNK_BYTES = 16 * 1024
private const val SEND_CHUNK_BYTES = 64 * 1024

/**
 * An open, encrypted link to one peer, carrying raw bytes both ways. Framing is the caller's job: a
 * [receive] returns whatever has arrived, not what one [send] sent.
 *
 * Made by [PskSockets.dial] or [PskSockets.serve], and owned by whoever got it. It holds one socket and
 * no thread or coroutine of its own, so [close] is the only release it needs.
 *
 * **Cancelling a [send] or [receive] in progress closes the link.** A stream cut in the middle of an
 * operation has lost its place, and no later operation could be trusted.
 *
 * The link does not notice a peer that vanished without closing (a phone out of range). It stays open
 * until a send fails or the caller closes it; liveness belongs to the layer above.
 */
internal class PskSocketLink(
    private val socket: AsyncSocket,
    private val tls: PskTls,
    private val closeTimeout: Duration,
) {
    /** Held across encrypting and writing, so that records reach the wire in the order they were made. */
    private val writing = Mutex()
    private val closing = AtomicBoolean(false)
    private val incoming = ByteArray(READ_CHUNK_BYTES)

    val isOpen: Boolean get() = socket.isOpen

    /** Which of this machine's addresses it runs on, or `null` once it is closed. */
    val ownAddress: InetAddress? get() = socket.ownAddress

    /** This end's address and port, or `null` once it is closed. */
    val ownEnd: InetSocketAddress? get() = socket.ownEnd

    /** The peer's address and port, or `null` once it is closed or the peer has gone. */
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
     * Says goodbye to the peer and closes the socket. Always closes it, within the close timeout, even
     * if the peer has stopped reading. Bytes still on their way may be lost if the peer was also sending.
     */
    suspend fun close() {
        if (!closing.compareAndSet(false, true)) return
        try {
            withContext(NonCancellable) {
                withTimeoutOrNull(closeTimeout) {
                    writing.withLock { socket.writeFully(tls.sayGoodbye()) }
                    socket.finishWriting()
                }
            }
        } catch (_: IOException) {
            // The link was already broken, so there is nobody to say goodbye to.
        } finally {
            socket.close()
        }
    }

    /** Closes the socket at once, with no goodbye. For an owner that cannot wait, or has nothing left to say. */
    fun drop() {
        closing.set(true)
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
            val count = socket.read(incoming)
            if (count < 0) throw PskSocketException("the connection was cut without a TLS goodbye")
            takeIn(count)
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
