package us.tractat.kuilt.stream

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.io.EOFException
import kotlinx.io.IOException
import kotlinx.io.Sink
import kotlinx.io.Source
import kotlinx.io.readByteArray
import us.tractat.kuilt.core.FlushOutcome
import us.tractat.kuilt.core.fabric.Claim
import us.tractat.kuilt.core.fabric.Connection
import us.tractat.kuilt.core.fabric.Flush
import us.tractat.kuilt.core.fabric.FrameLimit
import us.tractat.kuilt.core.fabric.LinkTraits
import us.tractat.kuilt.core.fabric.Path
import kotlin.concurrent.Volatile

/** Default maximum frame size (16 MiB). */
public const val DEFAULT_MAX_FRAME_SIZE: Int = 16 * 1024 * 1024

/**
 * Thrown when a frame exceeds [framed]'s [maxFrameSize], in either direction: an oversize
 * `send` throws before writing, and a received length prefix over the limit throws before any
 * allocation is performed (the flow terminates immediately).
 */
public class FrameTooLargeException(size: Int, max: Int) :
    Exception("frame length $size exceeds max $max")

/**
 * Adapt a kotlinx-io [Source]/[Sink] byte-stream into a message [Connection] using a
 * 4-byte big-endian length prefix per frame.
 *
 * - **Framing:** each `send` writes a 4-byte int (big-endian) followed by [frame.size] bytes.
 * - **Reassembly:** [Source.readByteArray] blocks the collecting coroutine until all bytes
 *   arrive — the stream side is pull-based. Real transports (TCP) collect on an IO dispatcher.
 * - **Oversize protection (symmetric):** both directions are checked against [maxFrameSize].
 *   An oversize `send` throws [FrameTooLargeException] before writing; on read, a hostile
 *   prefix throws [FrameTooLargeException] before any allocation.
 * - **Clean EOF only at a frame boundary:** a stream that ends exactly between two frames closes
 *   [incoming] normally. A stream that ends anywhere else — inside a length prefix as well as
 *   inside a body — is a truncated stream and propagates as [EOFException]. A close at a frame
 *   boundary is the wire's only graceful leave, so a cut stream must never read as one.
 * - **Our own close is an end, not a failure:** after [Connection.close] or [Connection.abort] here, [incoming] ends
 *   normally, also inside a frame. No frame comes after it.
 * - **A dead transport is a failure, not a cancellation:** a [sink] that throws a
 *   [CancellationException] at a caller nobody cancelled reaches that caller as an [IOException] (see
 *   [Connection.send]). A Ktor socket's write channel does this once the socket's job is cancelled.
 *
 * **`send` blocks, and `abort` is `close`.** Both are for the owner of the stream to do better, because a
 * [Sink] can only be closed, and closing one flushes it. A connection over a real socket should run [Connection.send]
 * on an IO dispatcher and override [Connection.abort] to close the socket, as `:kuilt-tcp` does.
 *
 * **Assumption:** the provided [Source] is backed by a hot (buffered) stream
 * (e.g. a Ktor read channel or an in-memory [kotlinx.io.Buffer]). Cold/non-buffered
 * sources that do not allow multiple independent reads would need a single-reader adapter.
 */
public fun framed(
    source: Source,
    sink: Sink,
    maxFrameSize: Int = DEFAULT_MAX_FRAME_SIZE,
): Connection = FramedConnection(source, sink, maxFrameSize)

private class FramedConnection(
    private val source: Source,
    private val sink: Sink,
    private val maxFrameSize: Int,
) : Connection {
    @Volatile
    private var closed = false

    override val traits: LinkTraits = LinkTraits(
        sends = FrameLimit.AtMost(maxFrameSize),
        receives = FrameLimit.AtMost(maxFrameSize),
        encrypted = Claim.No("framing adds no encryption, and only the stream's owner knows whether the stream has any"),
        // Nothing to wait for: `send` flushes the sink before it returns. This must not touch the sink, which is
        // not thread-safe, while a seam's writer may be inside `send`.
        flush = Flush.Confirms {
            if (closed) FlushOutcome.Failed(IOException("the stream is closed")) else FlushOutcome.Drained
        },
        path = Path.No("a stream says nothing about the network under it"),
        native = emptySet(),
    )

    override suspend fun send(frame: ByteArray) {
        if (frame.size > maxFrameSize) throw FrameTooLargeException(frame.size, maxFrameSize)
        try {
            sink.writeInt(frame.size)
            sink.write(frame)
            sink.flush()
        } catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive()
            throw IOException("the stream's transport was cancelled", cancelled)
        }
    }

    override val incoming: Flow<ByteArray> = flow {
        while (true) emit(nextFrame() ?: break)
    }

    /**
     * The next frame, or null at the end of the stream. Our own [close] is that end, whatever the read came to: closing
     * [source] drops what it holds, so a reader inside a frame gets a failure, or bytes that are no frame.
     */
    private fun nextFrame(): ByteArray? = try {
        readFrame().takeUnless { closed }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        if (closed) null else throw failure
    }

    private fun readFrame(): ByteArray? {
        // Clean EOF is decided BEFORE the prefix is read, and only here: `exhausted()` is true
        // exactly when no byte of a next frame exists. Once one has arrived, `readInt` throws
        // EOFException on a stream cut inside the prefix, and that propagates as a truncation.
        // Catching `readInt`'s EOFException instead would also swallow a 1–3 byte prefix.
        if (source.exhausted()) return null
        val len = source.readInt()
        if (len < 0 || len > maxFrameSize) throw FrameTooLargeException(len, maxFrameSize)
        // readByteArray throws EOFException if the stream ends mid-frame — surface it loudly.
        return source.readByteArray(len)
    }

    override suspend fun close() {
        closed = true // Before the source closes, so that a reader which finds it closed knows by whom.
        sink.close()
        source.close()
    }

    override suspend fun abort(): Unit = close()
}
