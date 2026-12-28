package us.tractat.kuilt.webrtc.internal

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * What a data channel has delivered and nobody has read yet.
 *
 * The browser hands over each message in a callback, which cannot wait and cannot say "not now". So everything is
 * kept, in order, and none is dropped: the far end counts what it sent. A far end that is paced sends no more than a
 * window ahead. One that is not could fill the page's memory, so past [limitBytes] the link is lost: [awaitOverrun]
 * says so at once, whether or not anybody reads.
 *
 * A browser page has one thread, and this has no lock.
 */
internal class ArrivedMessages(private val limitBytes: Long = LIMIT_BYTES) {
    private val unread = Channel<ByteArray>(Channel.UNLIMITED)
    private val overrun = CompletableDeferred<Throwable>()
    private var held = 0L

    /** Take [message], from the browser's callback. After [end] it is nobody's. */
    fun arrived(message: ByteArray) {
        held += message.weight
        if (held > limitBytes) {
            val why = IllegalStateException("the far end is more than $limitBytes bytes ahead of this one")
            unread.close(why)
            overrun.complete(why)
        } else {
            unread.trySend(message)
        }
    }

    /** The channel is closed. [incoming] ends once it has given what came before. Returns whether this is news. */
    fun end(): Boolean = unread.close()

    /** Suspends until the far end is more than the limit ahead, and returns that as an error. */
    suspend fun awaitOverrun(): Throwable = overrun.await()

    /** Single-collection. */
    val incoming: Flow<ByteArray> = flow {
        for (message in unread) {
            held -= message.weight
            emit(message)
        }
    }

    /** An empty message takes room too. */
    private val ByteArray.weight: Long get() = size.toLong() + OVERHEAD_BYTES

    private companion object {
        const val LIMIT_BYTES = 16L * 1024 * 1024
        const val OVERHEAD_BYTES = 64
    }
}
