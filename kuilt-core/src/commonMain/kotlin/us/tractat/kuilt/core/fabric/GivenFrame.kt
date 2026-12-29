package us.tractat.kuilt.core.fabric

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * What a critical section has decided to wake, kept back until its lock is free. A coroutine resumed under the lock could, on
 * an eager dispatcher, run its caller's code there.
 */
internal class Wakeups {
    private val pending = mutableListOf<() -> Unit>()

    operator fun plusAssign(wake: () -> Unit) {
        pending += wake
    }

    fun run() {
        pending.forEach { it() }
        pending.clear()
    }
}

/** What became of a [GivenFrame]. */
internal sealed interface Handover {
    /** The transport has taken all of it. */
    data object Whole : Handover

    /** [GivenFrame.withdraw] was in time. */
    data object Withdrawn : Handover

    /**
     * The link did not take all of it.
     *
     * @property mayHaveArrived its last piece was offered to the transport, or nobody can say. Sent again, it could arrive twice.
     */
    class Failed(val why: Throwable, val mayHaveArrived: Boolean) : Handover
}

/**
 * A frame that has its place on a link, behind all that the link was given before.
 *
 * Taking the place and setting the link to work are two steps. So the first can be done under a caller's lock, in one step with
 * choosing the link, and [start] outside it.
 */
internal interface GivenFrame {
    /** Set the link to work on it. Never under a lock. */
    fun start()

    /** Suspends until the link is through with it. A caller that is cancelled here does not withdraw it. */
    suspend fun await(): Handover

    /** Take it back, unless its first piece was offered to the transport. Then the link finishes it. Never under a lock. */
    fun withdraw()
}

/**
 * The frames for a link whose transport paces by itself. It takes one frame at a time, and it does not say how far it got
 * with one that failed.
 *
 * Not thread-safe: call [give] under the caller's own lock.
 */
internal class GivenOneByOne(private val conn: Connection, private val scope: CoroutineScope) {
    private var last: Deferred<Handover>? = null

    fun give(frame: ByteArray): GivenFrame {
        val before = last?.takeUnless { it.isCompleted }
        val sending = scope.async(start = CoroutineStart.LAZY) {
            before?.join()
            try {
                conn.send(frame)
                Handover.Whole
            } catch (failure: Throwable) {
                currentCoroutineContext().ensureActive()
                Handover.Failed(failure, mayHaveArrived = true)
            }
        }
        last = sending
        return object : GivenFrame {
            override fun start() {
                sending.start()
            }

            override suspend fun await(): Handover = sending.await()

            override fun withdraw(): Unit = Unit
        }
    }
}

/** A [GivenFrame] whose end is told by whoever completes [done]. */
internal abstract class ToldFrame : GivenFrame {
    val done = CompletableDeferred<Handover>()

    override suspend fun await(): Handover = done.await()
}
