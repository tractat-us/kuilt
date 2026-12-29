package us.tractat.kuilt.websocket

import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import kotlin.time.Duration

/** A slow network in front of the loopback port [to]: every byte arrives [oneWay] late, in either direction. */
internal class DelayingProxy(private val to: Int, private val oneWay: Duration) : AutoCloseable {
    private val loopback = InetAddress.getByName("127.0.0.1")
    private val listener = ServerSocket(0, BACKLOG, loopback)
    private val sockets = CopyOnWriteArrayList<Socket>()
    private val readers = Executors.newCachedThreadPool()

    /** One thread, so that what is read in order is written in order. */
    private val writer = Executors.newSingleThreadScheduledExecutor()

    val port: Int get() = listener.localPort

    init {
        readers.execute {
            untilClosed {
                while (true) {
                    val near = listener.accept().tracked()
                    val far = Socket(loopback, to).tracked()
                    readers.execute { pump(near, far) }
                    readers.execute { pump(far, near) }
                }
            }
        }
    }

    private fun Socket.tracked() = apply {
        tcpNoDelay = true
        sockets += this
    }

    private fun pump(from: Socket, into: Socket) {
        untilClosed {
            val buffer = ByteArray(BUFFER)
            while (true) {
                val read = from.getInputStream().read(buffer)
                if (read < 0) break
                val chunk = buffer.copyOf(read)
                late { into.getOutputStream().write(chunk) }
            }
        }
        untilClosed { late { into.close() } }
    }

    private fun late(write: () -> Unit) {
        writer.schedule({ untilClosed(write) }, oneWay.inWholeMilliseconds, TimeUnit.MILLISECONDS)
    }

    /** A socket that is closed, or a proxy that is, ends the work on it and is no failure. */
    private fun untilClosed(work: () -> Unit) {
        try {
            work()
        } catch (_: IOException) {
            return
        } catch (_: RejectedExecutionException) {
            return
        }
    }

    override fun close() {
        listener.close()
        sockets.forEach { it.close() }
        readers.shutdownNow()
        writer.shutdownNow()
    }

    private companion object {
        const val BACKLOG = 500
        const val BUFFER = 8192
    }
}
