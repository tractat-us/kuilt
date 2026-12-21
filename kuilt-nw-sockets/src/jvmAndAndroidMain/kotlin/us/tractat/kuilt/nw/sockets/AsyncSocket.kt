package us.tractat.kuilt.nw.sockets

import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.SocketAddress
import java.net.SocketException
import java.net.StandardSocketOptions
import java.nio.ByteBuffer
import java.nio.channels.AsynchronousServerSocketChannel
import java.nio.channels.AsynchronousSocketChannel
import java.nio.channels.CompletionHandler
import java.nio.channels.UnsupportedAddressTypeException
import kotlin.coroutines.resumeWithException

/**
 * A TCP socket whose operations suspend instead of holding a thread.
 *
 * **Cancelling an operation closes the socket.** Once a read or write has started, nothing can say how
 * many bytes it moved, so the stream cannot be used afterwards. Closing is also what ends the operation.
 */
internal class AsyncSocket(private val channel: AsynchronousSocketChannel) {

    val isOpen: Boolean get() = channel.isOpen

    /** Who connected, or `null` if they have already gone. */
    val peerAddress: InetAddress? get() = addressOf { channel.remoteAddress }

    /** Which of this machine's addresses it is on, or `null` once it is closed. */
    val ownAddress: InetAddress? get() = addressOf { channel.localAddress }

    private inline fun addressOf(end: () -> SocketAddress?): InetAddress? = try {
        (end() as? InetSocketAddress)?.address
    } catch (_: IOException) {
        null
    }

    suspend fun connect(address: InetSocketAddress) {
        try {
            awaitIo<Void?>(onCancel = ::close) { channel.connect(address, null, it) }
        } catch (failure: UnsupportedAddressTypeException) {
            // An IPv6 address on a machine set to IPv4 only. Unchecked, but no more a bug than a refusal is.
            throw IOException("this system cannot reach that kind of address", failure)
        }
        sendSmallFramesAtOnce()
    }

    /** Frames are small and latency matters more than packing them, so Nagle's algorithm is off. */
    fun sendSmallFramesAtOnce() {
        channel.setOption(StandardSocketOptions.TCP_NODELAY, true)
    }

    /** Reads some bytes into [buffer]; returns how many, or `-1` once the peer has stopped sending. */
    suspend fun read(buffer: ByteArray): Int =
        awaitIo(onCancel = ::close) { channel.read(ByteBuffer.wrap(buffer), null, it) }

    suspend fun writeFully(bytes: ByteArray) {
        val remaining = ByteBuffer.wrap(bytes)
        while (remaining.hasRemaining()) {
            awaitIo<Int>(onCancel = ::close) { channel.write(remaining, null, it) }
        }
    }

    /** Tells the peer no more bytes are coming, after everything already written. */
    fun finishWriting() {
        channel.shutdownOutput()
    }

    /** Closes the socket, which ends any operation in flight. Safe to call twice, and from any thread. */
    fun close() {
        channel.closeQuietly()
    }
}

/** Waits for the next connection. Cancelling closes this server socket, and any connection it just took. */
internal suspend fun AsynchronousServerSocketChannel.acceptSocket(): AsyncSocket {
    val accepted = awaitIo<AsynchronousSocketChannel>(
        onCancel = { closeQuietly() },
        onUndelivered = { it.closeQuietly() },
    ) { accept(null, it) }
    return AsyncSocket(accepted)
}

internal fun java.nio.channels.Channel.closeQuietly() {
    try {
        close()
    } catch (_: IOException) {
        // The descriptor is released either way, and nobody is left to act on the failure.
    }
}

/**
 * Suspends until the operation [start] begins has finished. [onCancel] must end that operation;
 * [onUndelivered] releases a result that arrived after the caller was cancelled.
 */
private suspend fun <T> awaitIo(
    onCancel: () -> Unit,
    onUndelivered: (T) -> Unit = {},
    start: (CompletionHandler<T, Any?>) -> Unit,
): T = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { onCancel() }
    start(ResumeOnCompletion(continuation, onUndelivered))
}

private class ResumeOnCompletion<T>(
    private val continuation: CancellableContinuation<T>,
    private val onUndelivered: (T) -> Unit,
) : CompletionHandler<T, Any?> {
    override fun completed(result: T, attachment: Any?) {
        continuation.resume(result) { _, undelivered, _ -> onUndelivered(undelivered) }
    }

    override fun failed(failure: Throwable, attachment: Any?) {
        continuation.resumeWithException(failure)
    }
}

/**
 * Whether this machine still has [address]. `true` if it cannot say, since the answer `false` costs a connection.
 *
 * By its bytes alone. An IPv6 address also names an interface, and Java compares that too, though a socket and the
 * list of interfaces need not agree on it.
 */
internal fun isOnThisMachine(address: InetAddress): Boolean = try {
    NetworkInterface.getNetworkInterfaces()?.asSequence()?.any { device ->
        device.inetAddresses.asSequence().any { it.address.contentEquals(address.address) } && device.isUp
    } ?: true
} catch (_: SocketException) {
    true
}
