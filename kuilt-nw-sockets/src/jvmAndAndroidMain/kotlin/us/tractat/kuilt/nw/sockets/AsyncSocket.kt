package us.tractat.kuilt.nw.sockets

import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.SocketAddress
import java.net.SocketException
import java.net.StandardSocketOptions
import java.nio.ByteBuffer
import java.nio.channels.AsynchronousChannelGroup
import java.nio.channels.AsynchronousServerSocketChannel
import java.nio.channels.AsynchronousSocketChannel
import java.nio.channels.Channel
import java.nio.channels.ClosedChannelException
import java.nio.channels.CompletionHandler
import java.nio.channels.ShutdownChannelGroupException
import java.nio.channels.UnsupportedAddressTypeException
import java.util.concurrent.atomic.AtomicBoolean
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
    val peerAddress: InetAddress? get() = peerEnd?.address

    /** Which of this machine's addresses it is on, or `null` once it is closed. */
    val ownAddress: InetAddress? get() = ownEnd?.address

    /** The peer's address and port, or `null` if they have already gone. */
    val peerEnd: InetSocketAddress? get() = endOf { channel.remoteAddress }

    /** This end's address and port, or `null` once it is closed. */
    val ownEnd: InetSocketAddress? get() = endOf { channel.localAddress }

    private inline fun endOf(end: () -> SocketAddress?): InetSocketAddress? = try {
        end() as? InetSocketAddress
    } catch (_: IOException) {
        null
    }

    /** The caller must limit how long this may take: on a channel group that is shutting down it may never end. */
    suspend fun connect(address: InetSocketAddress) {
        try {
            awaitIo<Void?>(channel, failingCloses = true) { channel.connect(address, null, it) }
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
        awaitIo(channel) { channel.read(ByteBuffer.wrap(buffer), null, it) }

    /**
     * Starts a read into [buffer], and does not wait for it. The result is as [read]'s. Giving up the wait for it leaves
     * the read going and the socket open, so whoever reads next must wait for this one first: a socket takes one at a time.
     */
    fun startRead(buffer: ByteArray): Deferred<Int> {
        val outcome = CompletableDeferred<Int>()
        try {
            channel.read(ByteBuffer.wrap(buffer), null, Outcome(outcome))
        } catch (failure: ShutdownChannelGroupException) {
            outcome.completeExceptionally(DeadChannelGroupException(failure))
        }
        // As in [awaitIo]: a group that is shutting down may never finish it.
        if (!channel.isOpen) outcome.completeExceptionally(ClosedChannelException())
        return outcome
    }

    suspend fun writeFully(bytes: ByteArray) {
        val remaining = ByteBuffer.wrap(bytes)
        while (remaining.hasRemaining()) {
            awaitIo<Int>(channel) { channel.write(remaining, null, it) }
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
    val accepted = awaitIo<AsynchronousSocketChannel>(this, onUndelivered = { it.closeQuietly() }) { accept(null, it) }
    return AsyncSocket(accepted)
}

/** Opens a socket whose operations this group completes. */
internal fun AsynchronousChannelGroup.openSocket(): AsyncSocket =
    AsyncSocket(opening { AsynchronousSocketChannel.open(this) })

/** Opens a server socket whose operations this group completes. */
internal fun AsynchronousChannelGroup.openServerSocket(): AsynchronousServerSocketChannel =
    opening { AsynchronousServerSocketChannel.open(this) }

private inline fun <T> opening(open: () -> T): T = try {
    open()
} catch (failure: ShutdownChannelGroupException) {
    throw DeadChannelGroupException(failure)
}

/**
 * The channel group has been shut down, so no socket in it works any more. Java's own exception for this is
 * unchecked, though it is no more a bug than any other closed socket is.
 */
internal class DeadChannelGroupException(cause: Throwable) : ClosedChannelException() {
    override val message: String get() = "the channel group has been shut down"

    init {
        initCause(cause)
    }
}

internal fun Channel.closeQuietly() {
    try {
        close()
    } catch (_: IOException) {
        // The descriptor is released either way, and nobody is left to act on the failure.
    } catch (_: ShutdownChannelGroupException) {
        // The same. It closed, and only then found no thread left to tell whoever was waiting on it.
    }
}

/**
 * Suspends until the operation on [channel] that [start] begins has finished. Cancelling closes [channel], which
 * ends the operation. [onUndelivered] releases a result that came too late.
 *
 * A channel group that is shutting down may take an operation and never finish it, because the last thread that
 * would report on it has gone. By then the group has closed the channel, so a channel found closed once the
 * operation has begun ends the wait here.
 *
 * @param failingCloses the operation closes [channel] itself when it fails. A closed channel then says nothing, and
 *   the caller must bound the wait instead.
 */
private suspend fun <T> awaitIo(
    channel: Channel,
    failingCloses: Boolean = false,
    onUndelivered: (T) -> Unit = {},
    start: (CompletionHandler<T, Any?>) -> Unit,
): T = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { channel.closeQuietly() }
    val outcome = FirstOutcome(continuation, onUndelivered)
    try {
        start(outcome)
    } catch (failure: ShutdownChannelGroupException) {
        outcome.failed(failure, null) // not a throw, which would hide that the caller has been cancelled
    }
    if (!failingCloses && !channel.isOpen) outcome.failed(ClosedChannelException(), null)
}

/** Resumes [continuation] with whichever outcome comes first. */
private class FirstOutcome<T>(
    private val continuation: CancellableContinuation<T>,
    private val onUndelivered: (T) -> Unit,
) : CompletionHandler<T, Any?> {
    private val isOver = AtomicBoolean(false)

    override fun completed(result: T, attachment: Any?) {
        if (!isOver.compareAndSet(false, true)) return onUndelivered(result)
        continuation.resume(result) { _, undelivered, _ -> onUndelivered(undelivered) }
    }

    override fun failed(failure: Throwable, attachment: Any?) {
        if (!isOver.compareAndSet(false, true)) return
        continuation.resumeWithException(failure.orDeadGroup())
    }
}

/** Completes [result] with the outcome of a read, unless something else has. */
private class Outcome(private val result: CompletableDeferred<Int>) : CompletionHandler<Int, Any?> {
    override fun completed(count: Int, attachment: Any?) {
        result.complete(count)
    }

    override fun failed(failure: Throwable, attachment: Any?) {
        result.completeExceptionally(failure.orDeadGroup())
    }
}

/** An accept wraps it, when it took a connection that the group then would not have. */
private fun Throwable.orDeadGroup(): Throwable {
    val isDeadGroup = this is ShutdownChannelGroupException || cause is ShutdownChannelGroupException
    return if (isDeadGroup) DeadChannelGroupException(this) else this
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
