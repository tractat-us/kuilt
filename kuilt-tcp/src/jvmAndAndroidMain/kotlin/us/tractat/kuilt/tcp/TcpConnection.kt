package us.tractat.kuilt.tcp

import io.ktor.network.selector.Selectable
import io.ktor.network.sockets.Socket
import io.ktor.network.sockets.openReadChannel
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.cancel
import io.ktor.utils.io.jvm.javaio.toOutputStream
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.IOException
import kotlinx.io.asSink
import kotlinx.io.asSource
import kotlinx.io.buffered
import us.tractat.kuilt.core.fabric.Claim
import us.tractat.kuilt.core.fabric.Connection
import us.tractat.kuilt.core.fabric.LinkTraits
import us.tractat.kuilt.core.fabric.Path
import us.tractat.kuilt.core.runCatchingCancellable
import us.tractat.kuilt.stream.DEFAULT_MAX_FRAME_SIZE
import us.tractat.kuilt.stream.framed
import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Adapt a connected Ktor [Socket] into a message [Connection].
 *
 * The socket's read/write channels bridge to kotlinx-io `Source`/`Sink` via the
 * blocking JVM adapters (`toInputStream`/`toOutputStream`), then feed `:kuilt-stream`'s
 * [framed] for 4-byte length-prefix framing. The cold, single-collection `Connection` is
 * handed straight to `greeted`, which consumes `incoming` with a single
 * collection — no hot-reader pump is needed. [incoming]'s blocking pull-reads are
 * pinned to [ioDispatcher] with [flowOn], so the seam's confinement dispatcher only
 * serialises state and never blocks on the wire.
 *
 * **A close is a half-close, and then a drain** (#3111). It ends this end's stream and returns. The socket stays open
 * until the far end's stream has ended too, and what still comes in is read and thrown away. Closing it sooner would
 * reset the connection as soon as the far end sent anything, and a paced far end sends a report for what it reads. Ktor's
 * read channel drops what its app has not read when a reset arrives, so the far end would lose our last frames.
 * [lateness] ends the wait for a far end that does not close, or does not read.
 */
internal fun tcpConnection(
    socket: Socket,
    ioDispatcher: CoroutineDispatcher,
    lateness: Lateness = Lateness(),
): Connection {
    val reading = socket.openReadChannel()
    val writing = ByteChannel(autoFlush = true)
    val sending = socket.attachForWriting(writing)
    val appReads = AppReads(reading)
    val draining = AtomicBoolean(false)
    val source = appReads.asSource().buffered()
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
        // promises: a close ends that channel behind what is in it, and `Socket.close` lets the socket's writer
        // finish before it closes the socket, so an orderly close cannot lose what got this far.
        override val traits: LinkTraits = framed.traits.copy(
            encrypted = Claim.No("a plain TCP socket encrypts nothing"),
            path = Path.No("a TCP socket is not told when the network under it goes"),
        )

        // Only the read side is re-dispatched.
        override val incoming: Flow<ByteArray> = framed.incoming.flowOn(ioDispatcher)

        // Ends the write channel, on which Ktor shuts the socket's output once the last byte is out.
        override suspend fun close() {
            try {
                framed.close()
            } finally {
                closeOnceTheFarEndHas()
            }
        }

        /**
         * Takes the read side from the app and reads on. A child of the socket's own job, so that it ends with that.
         * An [abort] fails [reading], which ends it too.
         *
         * Not on [ioDispatcher], where the readers of other links can hold every thread for as long as they are open.
         * This would then never start, and neither would its limits. Nothing in it blocks, so it needs no thread of its own.
         */
        private fun closeOnceTheFarEndHas() {
            if (!draining.compareAndSet(false, true)) return
            CoroutineScope(socket.socketContext).launch(Dispatchers.Unconfined) {
                appReads.stop()
                withTimeoutOrNull(lateness.total) {
                    // A reset ends the wait as well as the end of the stream does.
                    runCatchingCancellable { reading.discardUntilSilent() }
                }
                socket.close()
                if (withTimeoutOrNull(lateness.unsent) { sending.job.join() } == null) socket.cut()
            }.invokeOnCompletion { socket.close() } // Not in the coroutine: with the socket's job cancelled, that never runs.
        }

        /** Until the stream ends, or nothing comes for [Lateness.silence], or [Lateness.bytes] have come. */
        private suspend fun ByteReadChannel.discardUntilSilent() {
            val scrap = ByteArray(SCRAP_BYTES)
            var left = lateness.bytes
            while (left > 0) {
                val got = withTimeoutOrNull(lateness.silence) { readAvailable(scrap, 0, scrap.size) } ?: return
                if (got < 0) return
                left -= got
            }
        }

        // Not [close]: that flushes, which waits for the peer to read. Failing the channels ends a stuck write
        // and the reader, with an ordinary exception, where cancelling the socket's job first would give them a
        // cancellation nobody asked for. After a close the write channel has ended and cannot fail.
        override suspend fun abort() {
            val cause = IOException("the TCP link was aborted")
            writing.cancel(cause)
            reading.cancel(cause)
            socket.cut()
        }
    }
}

/**
 * Closes the socket though some bytes are not out. `Socket.close` alone waits for the far end to take them, for ever.
 *
 * Cancelling the job ends a writer that is suspended. On a full socket Ktor's writer has been seen to try again and
 * again without suspending, which keeps a core busy and never sees the cancellation: only closing the channel under it
 * ends that.
 */
private fun Socket.cut() {
    close()
    socketContext.cancel()
    (this as? Selectable)?.channel?.close()
}

/**
 * How long a closed link waits for its far end to close too, and for how much from it. Whichever is reached first
 * closes the socket, once our last byte is out.
 *
 * @property silence of the far end that ends the wait. One that is still reading what we sent, and is paced, reports what it
 *   takes. A link too slow for one report in this time is let go while it is open, too.
 * @property total for a far end that goes on sending. The largest window takes 40 s on the slowest link that is kept, and
 *   a kuilt sends nothing once it has read up to our end of the stream.
 * @property bytes one frame of the largest size, which the far end may be in the middle of, and 1 MiB for what it sent
 *   around it.
 * @property unsent for our last bytes to go out after that, to a far end that has not read them. Then they are dropped.
 */
internal class Lateness(
    val silence: Duration = 10.seconds,
    val total: Duration = 60.seconds,
    val bytes: Long = DEFAULT_MAX_FRAME_SIZE + 1024L * 1024,
    val unsent: Duration = 60.seconds,
)

private const val SCRAP_BYTES = 8 * 1024

/**
 * The bytes of [channel] as the app reads them, until [stop]. A Ktor channel allows one reader, so the app's has to be
 * out of it before a close can read on. Ktor's own `toInputStream` can only be stopped by failing the channel.
 */
private class AppReads(private val channel: ByteReadChannel) : InputStream() {
    private val reads = Job()

    override fun read(): Int = ByteArray(1).let { if (read(it, 0, 1) < 0) -1 else it[0].toInt() and 0xFF }

    /** Blocks until there is something to read. The end of the stream once it is stopped. */
    override fun read(into: ByteArray, offset: Int, length: Int): Int = try {
        runBlocking(reads) { channel.readAvailable(into, offset, length) }
    } catch (stopped: CancellationException) {
        if (reads.isActive) throw stopped
        -1
    }

    /** Ends a read that is waiting, and returns once none is left in [channel] and none can start. */
    suspend fun stop(): Unit = reads.cancelAndJoin()
}
