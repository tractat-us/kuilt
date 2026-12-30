package us.tractat.kuilt.nearby

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock as withMutex
import kotlinx.coroutines.withContext
import us.tractat.kuilt.core.fabric.Claim
import us.tractat.kuilt.core.fabric.Connection
import us.tractat.kuilt.core.fabric.Flush
import us.tractat.kuilt.core.fabric.FrameLimit
import us.tractat.kuilt.core.fabric.LinkTraits
import us.tractat.kuilt.core.fabric.LossSignalled
import us.tractat.kuilt.core.fabric.Path

private val log = KotlinLogging.logger("us.tractat.kuilt.nearby.NearbyConnection")

/**
 * The largest payload that goes to Nearby, its number included. The mesh cuts larger frames into pieces that fit.
 *
 * `ConnectionsClient.MAX_BYTES_DATA_SIZE` is 32,768 in every `play-services-nearby` up to 18.0.2. From 18.1.0 on it is 1,047,552, while the
 * older `Connections.MAX_BYTES_DATA_SIZE` still says 32,768. Nothing tells this end which of them the far one was built with. So this is the
 * least that any of them has named, and `GmsNearbyPayloadTest` holds the version in use to it.
 */
internal const val MAX_PAYLOAD_BYTES: Int = 32 * 1024

/** What stands in front of the frame in each payload: its number, big-endian. */
internal const val NUMBER_BYTES: Int = Int.SIZE_BYTES

/** The largest frame that the mesh makes of those pieces, and joins again at the far end. */
internal const val LARGEST_FRAME_BYTES: Int = 16 * 1024 * 1024

/** Why a link was lost, for a mesh to pass on. */
internal class NearbyConnectionLostException(message: String) : Exception(message)

/** A payload did not go out. */
internal class NearbySendFailedException(message: String) : Exception(message)

/**
 * One endpoint of a [NearbyApi] as a [Connection], so that kuilt's shared mesh can run on it. A payload is a number and then
 * a frame.
 *
 * Nearby can lose a payload and go on, and it tells only the end that sent it, if any. The mesh would join what came before to what came
 * after, and hand the app a shortened message. So each end numbers its payloads from 0, the handshake's too, afresh for each connection. After
 * 2^32 of them it starts at 0 again. A payload out of turn, a repeat as well, costs the link, and nothing of it is read. The number finds a hole
 * only once something follows it, so what the radio says of a lost payload costs the link too, see [payloadLost].
 *
 * The radio has one stream of payloads for all its endpoints. Whoever reads that hands each one to [received], which never waits. A far end
 * that keeps to its window has at most that much here unread. One that does not is cut once [mostUnread] bytes wait.
 *
 * @param mostUnread how many bytes may wait to be read.
 * @param firstNumber the number of the first payload each way. Only a test of the wrap-around gives another than 0.
 */
internal class NearbyConnection(
    val endpointId: String,
    private val api: NearbyApi,
    private val mostUnread: Long = MOST_UNREAD,
    firstNumber: Int = 0,
) : Connection, LossSignalled {
    /** The payloads come from one coroutine and the end may come from another. */
    private val arriving = reentrantLock()
    private var isOver = false

    /** The number that the next payload from the far end has to have. Guarded by [arriving]. `Int` wraps around by itself. */
    private var nextIn = firstNumber

    /** Held from the taking of a number until the radio has the payload, so that they go out in order. */
    private val sending = Mutex()
    private var nextOut = firstNumber

    /** Bounded by [mostUnread], and not by a number of frames. */
    private val frames = Channel<ByteArray>(Channel.UNLIMITED)
    private val unread = atomic(0L)
    private val loss = CompletableDeferred<Throwable>()

    /** Whether the radio has said that the endpoint is gone. */
    private val isGone = atomic(false)

    /** Complete as soon as this end closes, before the radio has hung up. Ends the sends that wait. */
    private val closing = Job()

    /** Held while the radio hangs up, so that a second caller waits for the first. */
    private val hangingUp = Mutex()
    private var hungUp = false

    override val traits: LinkTraits = LinkTraits(
        sends = FrameLimit.AtMost(MAX_PAYLOAD_BYTES - NUMBER_BYTES),
        // The far end is not told of a limit on payloads: it has the same one, and takes a limit from here for one on whole frames.
        receives = FrameLimit.Unknown("a payload has a limit, which both ends know, and what is joined from several has none here"),
        encrypted = Claim.No(NEARBY_NOT_ENCRYPTED),
        flush = Flush.No(NEARBY_FLUSH_GAP),
        path = Path.No("Nearby says when an endpoint is gone, and not when it is only out of reach for a while"),
        native = emptySet(),
    )

    override val incoming: Flow<ByteArray> = frames.receiveAsFlow().onEach { unread.addAndGet(-it.weight) }

    /** Take the next payload from the far end. Returns why the link is lost, if this makes it so. Once it is over, they are dropped. */
    fun received(payload: ByteArray): Throwable? = arriving.withLock {
        if (isOver) return null
        if (payload.size > MAX_PAYLOAD_BYTES) return lose("the far end sent a payload of ${payload.size} bytes, and at most $MAX_PAYLOAD_BYTES fit")
        if (payload.size < NUMBER_BYTES) return lose("the far end sent a payload of ${payload.size} bytes, too short for its number")
        val number = payload.number()
        if (number != nextIn) {
            val sent = number.toUInt()
            return lose("the far end sent payload $sent, and ${nextIn.toUInt()} was next. One was lost or repeated, or its kuilt is an older one")
        }
        nextIn++
        val frame = payload.copyOfRange(NUMBER_BYTES, payload.size)
        val waiting = unread.addAndGet(frame.weight)
        if (waiting > mostUnread) return lose("the far end sent $waiting bytes that nobody had read yet, and at most $mostUnread may wait")
        frames.trySend(frame) // It fails only once the link is over, and then nobody wants the frame.
        null
    }

    /** The radio says that the endpoint is gone. So there is nothing to hang up: its id may be another connection's by then. */
    fun gone() {
        isGone.value = true
    }

    /**
     * The radio lost a payload for [reason], and the far end has not hung up since. So this link is lost: it may have been the last payload,
     * and no number shows that. Returns why, unless it is over by now.
     */
    fun payloadLost(reason: String): Throwable? = arriving.withLock {
        if (isOver || isGone.value) null else lose("the radio lost a payload: $reason")
    }

    /** Nothing more will come. What has arrived can still be read. */
    fun ended(): Unit = arriving.withLock {
        isOver = true
        frames.close()
    }

    /** MUST be called with [arriving] held. */
    private fun lose(why: String): Throwable {
        val lost = NearbyConnectionLostException(why)
        isOver = true
        frames.close(lost)
        loss.complete(lost)
        return lost
    }

    /** Lost, and not only ended. An app that has stopped reading would keep the mesh from seeing it. */
    override suspend fun awaitLoss(): Throwable = loss.await()

    /**
     * A send that fails, or is cancelled once it has a number, leaves a hole. The next payload shows that to the far end.
     *
     * [close] and [abort] end one that waits, for the radio or for another send. The radio does not promise to do that when it hangs up. They
     * do not take the payload back: if the radio has it already, it may still go out.
     */
    override suspend fun send(frame: ByteArray): Unit = try {
        coroutineScope {
            // Undispatched, so that it takes its place among the sends before this suspends.
            val sent = async(start = CoroutineStart.UNDISPATCHED) { sendInTurn(frame) }
            select {
                sent.onAwait { }
                closing.onJoin {
                    sent.cancel()
                    throw NearbySendFailedException("this end closed the link during a send of ${frame.size} bytes")
                }
            }
        }
    } catch (failure: Throwable) {
        // A caller that was cancelled as the link closed has to hear of that, and not of the link.
        currentCoroutineContext().ensureActive()
        throw failure
    }

    private suspend fun sendInTurn(frame: ByteArray): Unit = sending.withMutex {
        if (isGone.value) throw NearbySendFailedException("the endpoint is gone")
        if (closing.isCompleted) throw NearbySendFailedException("this end has closed the link")
        try {
            api.sendBytesPayload(endpointId, numbered(nextOut++, frame))
        } catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive()
            // This caller was not cancelled, so the radio made it up.
            throw NearbySendFailedException("the radio cancelled a send of ${frame.size} bytes: ${cancelled.message}")
        }
    }

    /**
     * Hang up, and return once the radio has. That goes for every caller, the second one too, and for one that is cancelled: a connection that
     * is left open outlives its session.
     */
    override suspend fun close() {
        ended()
        closing.complete()
        withContext(NonCancellable) {
            hangingUp.withMutex {
                if (hungUp) return@withMutex
                hungUp = true
                if (isGone.value) return@withMutex
                try {
                    api.disconnect(endpointId)
                } catch (failure: Throwable) {
                    // The link is given up all the same, and whoever closes has more to do.
                    log.debug { "nearby.link.disconnect-failed endpoint=$endpointId: $failure" }
                }
            }
        }
    }

    /** [close] neither flushes nor waits for the far end, and it ends a send that waits. */
    override suspend fun abort(): Unit = close()

    override fun toString(): String = "NearbyConnection($endpointId)"

    /** An empty payload takes room too. */
    private val ByteArray.weight: Long get() = size.toLong() + OVERHEAD_BYTES

    private fun numbered(number: Int, frame: ByteArray): ByteArray {
        val payload = ByteArray(NUMBER_BYTES + frame.size)
        repeat(NUMBER_BYTES) { payload[it] = (number ushr (24 - 8 * it)).toByte() }
        return frame.copyInto(payload, NUMBER_BYTES)
    }

    /** What [numbered] put in front. */
    private fun ByteArray.number(): Int = (0 until NUMBER_BYTES).fold(0) { number, at -> (number shl 8) or (this[at].toInt() and 0xFF) }

    internal companion object {
        /** Four times what a paced far end sends before it has to wait. */
        const val MOST_UNREAD: Long = 1024L * 1024

        const val OVERHEAD_BYTES: Long = 64
    }
}

/** A listener hears nothing useful, but kuilt accepts every connection without comparing its token. */
internal const val NEARBY_NOT_ENCRYPTED: String = "Nearby encrypts, but nothing here checks who is at the far end"

/** Why the radio cannot answer a flush. The far end's reports do, one layer up. */
internal const val NEARBY_FLUSH_GAP: String = "a disconnect throws away what Nearby has taken and not sent yet, and nothing waits for that"
