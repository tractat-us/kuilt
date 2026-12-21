package us.tractat.kuilt.nw.sockets

import java.io.IOException
import java.net.SocketAddress
import java.net.SocketOption
import java.nio.ByteBuffer
import java.nio.channels.AsynchronousChannelGroup
import java.nio.channels.AsynchronousServerSocketChannel
import java.nio.channels.AsynchronousSocketChannel
import java.nio.channels.CompletionHandler
import java.nio.channels.spi.AsynchronousChannelProvider
import java.util.concurrent.ExecutorService
import java.util.concurrent.Future
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit

/** A real socket whose next write can be held back, to see what happens while it is still on its way. */
internal class HeldWriteChannel(private val real: AsynchronousSocketChannel) : AsynchronousSocketChannel(real.provider()) {
    private val lock = Any()
    private var holding = false
    private var held: (() -> Unit)? = null

    val isHoldingAWrite: Boolean get() = synchronized(lock) { held != null }

    fun hold(): Unit = synchronized(lock) { holding = true }

    fun release() {
        synchronized(lock) {
            holding = false
            held.also { held = null }
        }?.invoke()
    }

    override fun <A : Any?> write(src: ByteBuffer, timeout: Long, unit: TimeUnit, attachment: A, handler: CompletionHandler<Int, in A>) {
        val write = { real.write(src, timeout, unit, attachment, handler) }
        val now = synchronized(lock) { if (holding) { held = write; false } else true }
        if (now) write()
    }

    override fun <A : Any?> read(dst: ByteBuffer, timeout: Long, unit: TimeUnit, attachment: A, handler: CompletionHandler<Int, in A>): Unit =
        real.read(dst, timeout, unit, attachment, handler)

    override fun <A : Any?> connect(remote: SocketAddress, attachment: A, handler: CompletionHandler<Void?, in A>): Unit =
        real.connect(remote, attachment, handler)

    override fun <T : Any?> setOption(name: SocketOption<T>, value: T): AsynchronousSocketChannel = apply { real.setOption(name, value) }
    override fun shutdownOutput(): AsynchronousSocketChannel = apply { real.shutdownOutput() }
    override fun isOpen(): Boolean = real.isOpen
    override fun close(): Unit = real.close()

    override fun bind(local: SocketAddress?): AsynchronousSocketChannel = unused()
    override fun <T : Any?> getOption(name: SocketOption<T>): T = unused()
    override fun supportedOptions(): Set<SocketOption<*>> = unused()
    override fun shutdownInput(): AsynchronousSocketChannel = unused()
    override fun getRemoteAddress(): SocketAddress = unused()
    override fun getLocalAddress(): SocketAddress = unused()
    override fun connect(remote: SocketAddress): Future<Void> = unused()
    override fun read(dst: ByteBuffer): Future<Int> = unused()
    override fun write(src: ByteBuffer): Future<Int> = unused()

    override fun <A : Any?> read(
        dsts: Array<ByteBuffer>, offset: Int, length: Int, timeout: Long, unit: TimeUnit, attachment: A, handler: CompletionHandler<Long, in A>,
    ): Unit = unused()

    override fun <A : Any?> write(
        srcs: Array<ByteBuffer>, offset: Int, length: Int, timeout: Long, unit: TimeUnit, attachment: A, handler: CompletionHandler<Long, in A>,
    ): Unit = unused()
}

/** A channel group whose system has no descriptors left. */
internal fun groupWithNoSocketsLeft(): AsynchronousChannelGroup = object : AsynchronousChannelGroup(NoSocketsLeft) {
    override fun isShutdown(): Boolean = false
    override fun isTerminated(): Boolean = false
    override fun shutdown(): Unit = Unit
    override fun shutdownNow(): Unit = Unit
    override fun awaitTermination(timeout: Long, unit: TimeUnit): Boolean = true
}

private object NoSocketsLeft : AsynchronousChannelProvider() {
    override fun openAsynchronousSocketChannel(group: AsynchronousChannelGroup?): AsynchronousSocketChannel =
        throw IOException("Too many open files")

    override fun openAsynchronousServerSocketChannel(group: AsynchronousChannelGroup?): AsynchronousServerSocketChannel = unused()
    override fun openAsynchronousChannelGroup(threads: Int, factory: ThreadFactory): AsynchronousChannelGroup = unused()
    override fun openAsynchronousChannelGroup(executor: ExecutorService, initialSize: Int): AsynchronousChannelGroup = unused()
}

private fun unused(): Nothing = error("not used by kuilt")
