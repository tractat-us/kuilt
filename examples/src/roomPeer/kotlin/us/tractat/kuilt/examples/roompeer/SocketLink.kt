package us.tractat.kuilt.examples.roompeer

import kotlinx.coroutines.Dispatchers // ALLOW-realDispatcher: a process of its own, on real sockets
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import kotlinx.io.asSink
import kotlinx.io.asSource
import kotlinx.io.buffered
import us.tractat.kuilt.core.fabric.Connection
import us.tractat.kuilt.stream.framed
import java.net.Socket
import kotlin.concurrent.thread

/**
 * One TCP link, on a plain socket, so that this program can [cut] it. [rewrite] sees each frame on its way out:
 * a kuilt that writes something else than this one does.
 */
internal class SocketLink(private val socket: Socket, private val rewrite: (ByteArray) -> ByteArray = { it }) {
    private val framed = framed(socket.getInputStream().asSource().buffered(), socket.getOutputStream().asSink().buffered())

    val connection: Connection = object : Connection by framed {
        override suspend fun send(frame: ByteArray) = withContext(Dispatchers.IO) { framed.send(rewrite(frame)) }

        override val incoming: Flow<ByteArray> = framed.incoming.flowOn(Dispatchers.IO)

        /** Says the end and lets the far one read to it: a plain close with something unread would reset the link. */
        override suspend fun close() = withContext(Dispatchers.IO) {
            if (!socket.isClosed && !socket.isOutputShutdown) socket.shutdownOutput()
            thread(isDaemon = true) {
                Thread.sleep(LINGER_MILLIS)
                socket.close()
            }
            Unit
        }
    }

    /** The link is gone, with no goodbye: the far end sees a reset. */
    fun cut() {
        socket.setSoLinger(true, 0)
        socket.close()
    }

    private companion object {
        const val LINGER_MILLIS = 2_000L
    }
}
