package us.tractat.kuilt.core.fabric

import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import us.tractat.kuilt.core.DeliveryPolicy
import us.tractat.kuilt.core.FrameOverflow
import us.tractat.kuilt.core.Overflow
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.Swatch
import kotlin.time.Duration

private const val KIB = 1024L

/**
 * How many bytes may wait for an app where [frames] frames may: 16 KiB for each, and never less than 4 MiB (#4897). So the 256 frames that are
 * the default come with 4 MiB, and an app that asks for more frames has room for more bytes.
 */
internal fun unreadBytesFor(frames: Int): Long = maxOf(4 * KIB * KIB, frames * 16 * KIB)

/**
 * The way to the app of a mesh, which all its links share, or of a [LinkSeam], which has one. Frames that wait for the app take turns, in
 * the order they came to wait, and each gets its number as its turn comes. So the numbers are in the order of delivery.
 *
 * It also tells whether the app is what a frame waits for ([awaitAppAfter]).
 *
 * **It holds [maxBytes] at most, and as many frames as the [policy] says** (#4897). One larger frame goes in when nothing else is there.
 * What does not fit waits, or is dropped or refused as the [policy] says.
 *
 * **Over [maxBytes], one frame still goes in now and then, or a far end would be cut for an app that is only slow.** Say 200 small
 * frames are here and one of 16 MiB comes. It would wait until the app has read all 200, and its link would show no progress meanwhile.
 * So a frame that has waited for [extraEvery] goes in, if the app has taken one since the last went in. The number of
 * frames does not grow by that. For an app that has stopped none goes in, and the far end finds out.
 *
 * @param headerBytes what each frame has in front of the app's payload.
 */
@OptIn(ExperimentalCoroutinesApi::class) // Channel.isEmpty. Only the holder of [turn] sends, so what it sees empty stays so.
internal class AppInbox(
    private val policy: DeliveryPolicy,
    private val maxBytes: Long,
    private val extraEvery: Duration,
    private val headerBytes: Int = 0,
) {
    // A frame that was handed to a reader who was cancelled at that moment is gone too.
    private val buffer = Channel<Swatch>(policy.capacity) { left(it) }

    /** One frame at a time, first come, first served. Nothing but a delivery is ever done under it. */
    private val turn = Mutex()
    private var sequence = 0L

    private val lock = reentrantLock()

    /** What is in [buffer], and what is on its way in. Guarded by [lock]. */
    private var bytes = 0L

    /** The app has taken a frame since the last went in. Guarded by [lock]. */
    private var tookOne = false

    private val closed = atomic(false)

    private val waiting = MutableStateFlow(0)
    private val moves = MutableStateFlow(0L)

    /** Goes up whenever a frame that waits may find room. */
    private val changes = MutableStateFlow(0L)

    val incoming: Flow<Swatch> = buffer.receiveAsFlow().onEach(::left)

    /** How often a frame has gone in, or the app has taken one. For [awaitAppAfter]. */
    val movesSoFar: Long get() = moves.value

    /** Give the app [frame] from [sender] as its next. Suspends while the app has no room. */
    suspend fun deliver(sender: PeerId, frame: ByteArray) {
        // The header goes without a copy of the rest.
        fun numbered() = Swatch(payload = frame, sender = sender, sequence = ++sequence).dropFirst(headerBytes)
        waiting.update { it + 1 }
        try {
            if (turn.tryLock()) {
                try {
                    val next = numbered()
                    if (!offer(next, hasWaited = false)) timed { hasWaited -> awaitRoom(next, hasWaited) }
                } finally {
                    turn.unlock()
                }
            } else {
                timed { hasWaited -> turn.withLock { awaitRoom(numbered(), hasWaited) } }
            }
        } finally {
            waiting.update { it - 1 }
        }
    }

    /** Runs [wait], and tells it whether [extraEvery] has gone by since. */
    private suspend fun timed(wait: suspend (hasWaited: () -> Boolean) -> Unit) = coroutineScope {
        val over = atomic(false)
        val timer = launch {
            delay(extraEvery)
            over.value = true
            changes.update { it + 1 }
        }
        wait { over.value }
        timer.cancel()
    }

    private suspend fun awaitRoom(next: Swatch, hasWaited: () -> Boolean) {
        while (true) {
            val seen = changes.value
            if (offer(next, hasWaited())) return
            changes.first { it != seen }
        }
    }

    /** Returns `false` if [next] has to wait. It is in otherwise, or the policy or a [close] has dropped it. MUST be called in [turn]. */
    private fun offer(next: Swatch, hasWaited: Boolean): Boolean {
        while (!closed.value) {
            if (reserve(next.payloadSize, hasWaited)) {
                // Not under [lock]: a reader may run on in place.
                if (buffer.trySend(next).isSuccess) {
                    lock.withLock { tookOne = false }
                    break
                }
                lock.withLock { bytes -= next.payloadSize }
            }
            when (policy.overflow) {
                Overflow.SUSPEND -> if (!closed.value) return false
                Overflow.DROP_OLDEST -> buffer.tryReceive().getOrNull()?.let(::left)
                Overflow.DROP_LATEST -> break
                Overflow.FAIL -> if (!closed.value) throw FrameOverflow(whyFull(next.payloadSize))
            }
        }
        moves.update { it + 1 }
        return true
    }

    private fun reserve(size: Int, hasWaited: Boolean): Boolean = lock.withLock {
        val fits = bytes + size <= maxBytes || buffer.isEmpty || (hasWaited && tookOne)
        if (fits) bytes += size
        fits
    }

    private fun whyFull(size: Int): String = lock.withLock {
        if (bytes + size <= maxBytes) "the app has ${policy.capacity} frames to read, which is the limit"
        else "the app has $bytes bytes to read, and $size more are over the limit of $maxBytes"
    }

    /** [frame] is in the buffer no more. */
    private fun left(frame: Swatch) {
        lock.withLock {
            bytes -= frame.payloadSize
            tookOne = true
        }
        moves.update { it + 1 }
        changes.update { it + 1 }
    }

    /**
     * Suspends until the app is known to go on: a frame has gone in or out since [mark], a [movesSoFar], or there is none
     * for it to take. While frames wait and it takes none, it has stopped, and this does not return.
     */
    suspend fun awaitAppAfter(mark: Long) {
        combine(waiting, moves) { waiting, moves -> waiting == 0 || moves != mark }.first { it }
    }

    /** What [awaitAppAfter] waits for, as it is now. */
    fun appGoesOnSince(mark: Long): Boolean = waiting.value == 0 || moves.value != mark

    /** [incoming] completes after what is here. Whoever waits in [deliver] is let go, and its frame is dropped. */
    fun close() {
        closed.value = true
        buffer.close()
        changes.update { it + 1 }
    }
}
