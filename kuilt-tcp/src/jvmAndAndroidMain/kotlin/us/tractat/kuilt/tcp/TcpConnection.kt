package us.tractat.kuilt.tcp

import io.ktor.network.sockets.Socket
import io.ktor.network.sockets.openReadChannel
import io.ktor.network.sockets.openWriteChannel
import io.ktor.utils.io.cancel
import io.ktor.utils.io.jvm.javaio.toInputStream
import io.ktor.utils.io.jvm.javaio.toOutputStream
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.io.IOException
import kotlinx.io.asSink
import kotlinx.io.asSource
import kotlinx.io.buffered
import us.tractat.kuilt.core.fabric.Claim
import us.tractat.kuilt.core.fabric.Connection
import us.tractat.kuilt.core.fabric.LinkTraits
import us.tractat.kuilt.core.fabric.Path
import us.tractat.kuilt.stream.framed

/**
 * Adapt a connected Ktor [Socket] into a message [Connection].
 *
 * The socket's read/write channels bridge to kotlinx-io `Source`/`Sink` via the
 * blocking JVM adapters (`toInputStream`/`toOutputStream`), then feed `:kuilt-stream`'s
 * [framed] for 4-byte length-prefix framing. The cold, single-collection `Connection` is
 * handed straight to `handshaking`, which now consumes `incoming` with a single
 * collection — no hot-reader pump is needed. [incoming]'s blocking pull-reads are
 * pinned to [ioDispatcher] with [flowOn], so the seam's confinement dispatcher only
 * serialises state and never blocks on the wire.
 */
internal fun tcpConnection(socket: Socket, ioDispatcher: CoroutineDispatcher): Connection {
    val reading = socket.openReadChannel()
    val writing = socket.openWriteChannel(autoFlush = true)
    val source = reading.toInputStream().asSource().buffered()
    val sink = writing.toOutputStream().asSink().buffered()
    val framed = framed(source, sink)
    return object : Connection {
        // The write blocks its thread while the socket is full, so it must not be the caller's. Cancelling
        // does not interrupt it: a frame that has started is written whole, or the socket is cut by [abort].
        // `launch` and not `withContext`, which stays on the thread of a caller already on this dispatcher.
        override suspend fun send(frame: ByteArray) {
            coroutineScope { launch(ioDispatcher) { framed.send(frame) } }
        }

        // `framed`'s answer to a flush stops at the socket's write channel. That is enough for what a flush
        // promises: `Socket.close` flushes that channel and lets the socket's writer finish it before
        // it closes the socket, so an orderly close cannot lose what got this far.
        override val traits: LinkTraits = framed.traits.copy(
            encrypted = Claim.No("a plain TCP socket encrypts nothing"),
            path = Path.No("a TCP socket is not told when the network under it goes"),
        )

        // Only the read side is re-dispatched.
        override val incoming: Flow<ByteArray> = framed.incoming.flowOn(ioDispatcher)

        override suspend fun close() {
            framed.close()
            socket.close()
        }

        // Not [close]: that flushes, which waits for the peer to read. Failing the channels ends a stuck write
        // and the reader, with an ordinary exception, where cancelling the socket's job would give them a
        // cancellation nobody asked for.
        override suspend fun abort() {
            val cause = IOException("the TCP link was aborted")
            writing.cancel(cause)
            reading.cancel(cause)
            socket.close()
        }
    }
}
