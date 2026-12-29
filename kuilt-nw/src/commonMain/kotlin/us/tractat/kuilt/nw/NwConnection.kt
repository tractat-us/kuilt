package us.tractat.kuilt.nw

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock as withMutex
import kotlinx.coroutines.withContext
import us.tractat.kuilt.core.FabricAvailability
import us.tractat.kuilt.core.fabric.Claim
import us.tractat.kuilt.core.fabric.Connection
import us.tractat.kuilt.core.fabric.Flush
import us.tractat.kuilt.core.fabric.FrameLimit
import us.tractat.kuilt.core.fabric.LinkTraits
import us.tractat.kuilt.core.fabric.LossSignalled
import us.tractat.kuilt.core.fabric.Path
import us.tractat.kuilt.stream.DEFAULT_MAX_FRAME_SIZE
import us.tractat.kuilt.stream.FrameTooLargeException

private val log = KotlinLogging.logger("us.tractat.kuilt.nw.NwConnection")

/** Why a link was lost, for a mesh to pass on. */
internal class NwConnectionLostException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * One connection of an [NwApi] as a [Connection], so that kuilt's shared mesh can run on it.
 *
 * The binding has one stream of bytes for all its connections. Whoever reads that hands each chunk to [received], which never waits, since
 * one slow link would hold up all the others. A far end that keeps to its window has at most that much here unread. One that does not is
 * cut once [mostUnread] bytes wait.
 *
 * @param states how the binding's connections are ([NwApi.connectionStates]).
 * @param mostUnread how many bytes may wait to be read. A single larger frame is still taken, if nothing waits before it.
 * @param onHungUp told once, when the binding has hung up. The connection is then nobody's.
 */
internal class NwConnection(
    val id: NwConnectionId,
    private val api: NwApi,
    states: StateFlow<Map<NwConnectionId, NwConnState>>,
    private val maxFrameBytes: Int = DEFAULT_MAX_FRAME_SIZE,
    private val mostUnread: Long = MOST_UNREAD,
    private val onHungUp: () -> Unit = {},
) : Connection, LossSignalled {
    /** The chunks come from one coroutine and the end may come from another, so this keeps [framer] to one at a time. */
    private val arriving = reentrantLock()
    private val framer = NwFramer(maxFrameBytes)
    private var isOver = false

    /** Bounded by [mostUnread], and not by a number of frames. */
    private val frames = Channel<ByteArray>(Channel.UNLIMITED)
    private val unread = atomic(0L)
    private val loss = CompletableDeferred<Throwable>()

    /** Held while the binding hangs up, so that a second caller waits for the first. */
    private val hangingUp = Mutex()
    private var hungUp = false

    override val traits: LinkTraits = LinkTraits(
        sends = FrameLimit.AtMost(maxFrameBytes),
        receives = FrameLimit.AtMost(maxFrameBytes),
        encrypted = Claim.Yes,
        flush = Flush.No(NW_FLUSH_GAP),
        path = Path.Watched.over(states) { it[id].toAvailability() },
        native = emptySet(),
    )

    override val incoming: Flow<ByteArray> = frames.receiveAsFlow().onEach { unread.addAndGet(-it.size.toLong()) }

    /** Take the next bytes from the far end. Returns why the link is lost, if they make it so. Once it is over, they are dropped. */
    fun received(chunk: ByteArray): Throwable? = arriving.withLock {
        if (isOver) return null
        val whole = try {
            framer.decode(chunk)
        } catch (tooLarge: FrameTooLargeException) {
            return lose(tooLarge)
        }
        for (frame in whole) {
            val waiting = unread.addAndGet(frame.size.toLong())
            if (waiting > mostUnread && waiting > frame.size) {
                return lose(NwConnectionLostException("the far end sent $waiting bytes that nobody had read yet, and at most $mostUnread may wait"))
            }
            frames.trySend(frame) // It fails only once the link is over, and then nobody wants the frame.
        }
        null
    }

    /**
     * The binding says that the connection is closed. [reason] is `null` if that was in good order. What has arrived can still be read.
     */
    fun ended(reason: String?): Unit = arriving.withLock {
        when {
            reason != null -> lose(NwConnectionLostException("the connection closed: $reason"))
            framer.isMidFrame -> lose(NwConnectionLostException("the connection closed in the middle of a frame"))
            else -> {
                isOver = true
                frames.close()
            }
        }
    }

    /** MUST be called with [arriving] held. */
    private fun lose(why: Throwable): Throwable {
        isOver = true
        frames.close(why)
        loss.complete(why)
        return why
    }

    /** Lost, and not closed in good order. An app that has stopped reading would keep the mesh from seeing it. */
    override suspend fun awaitLoss(): Throwable = loss.await()

    override suspend fun send(frame: ByteArray) {
        val bytes = encodeFrame(frame, maxFrameBytes)
        try {
            api.send(id, bytes)
        } catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive()
            // This caller was not cancelled, so the binding made it up.
            throw NwSendFailedException("the binding cancelled a send of ${frame.size} bytes: ${cancelled.message}")
        }
    }

    /**
     * Hang up, and return once the binding has. That goes for every caller, the second one too, and for one that is cancelled: a connection
     * that is left open outlives its session (#4378).
     */
    override suspend fun close() {
        frames.close()
        withContext(NonCancellable) {
            hangingUp.withMutex {
                if (hungUp) return@withMutex
                hungUp = true
                try {
                    api.disconnect(id)
                } catch (failure: Throwable) {
                    // The link is given up all the same, and whoever closes has more to do.
                    log.debug { "nw.link.disconnect-failed connId=${id.value}: $failure" }
                }
                onHungUp()
            }
        }
    }

    /** [close] neither flushes nor waits for the far end. It ends a send that is on its way, as [NwApi.send] promises. */
    override suspend fun abort(): Unit = close()

    override fun toString(): String = "NwConnection(${id.value})"

    internal companion object {
        /** Four times what a paced far end sends before it has to wait. */
        const val MOST_UNREAD: Long = 1024L * 1024
    }
}

/** Why the transport cannot answer a flush, so that the far end's reports have to (#4908). */
internal const val NW_FLUSH_GAP: String = "the transport does not say whether a disconnect throws away what it has taken"

private fun NwConnState?.toAvailability(): FabricAvailability = when (this) {
    NwConnState.Viable -> FabricAvailability.Available
    NwConnState.PathLost -> FabricAvailability.Unavailable("the path to the far end is out")
    is NwConnState.Closed -> FabricAvailability.Unavailable("the connection is closed")
    null -> FabricAvailability.Unknown("the binding has not said how this connection is")
}
