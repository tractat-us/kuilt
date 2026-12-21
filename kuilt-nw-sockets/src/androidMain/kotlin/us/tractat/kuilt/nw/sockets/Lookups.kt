package us.tractat.kuilt.nw.sockets

import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.seconds

/** How often a peer that answers is asked again, since it may have moved to another port or gone silent. */
internal val ASK_AGAIN = 10.seconds

/** How long a peer may take to answer once it is asked, before it counts as gone. It is still waited for. */
internal val ANSWER_LIMIT = 5.seconds

private val AFTER_FAILURE = 1.seconds
private val SLOWEST_AFTER_FAILURE = 60.seconds

/**
 * One connection to the system that can look up one service at a time.
 *
 * [lookUp] calls `answer` once, with `null` if the lookup failed. **It may never call it.** Before Android 14 a
 * lookup goes on until somebody answers, and nothing can call it off.
 */
internal fun interface LookupLine {
    fun lookUp(service: NsdService, answer: (FoundPeer?) -> Unit)
}

/**
 * Lookups on Android 12 and 13, which can do one at a time on a connection and cannot give one up.
 *
 * A peer that has vanished would so block everybody after it. Hence each lookup has a [LookupLine] to itself, and
 * a line is used again once its lookup has been answered. A lookup nobody waits for any more keeps its line, and
 * the next to ask for the same service takes it over. A line cannot be closed either, so one of these serves the
 * whole process.
 *
 * @param most how many lines there may be. Each name that vanished without a goodbye while it was being looked up
 *   keeps one until a device answers to that name again. A loom with a fresh id never does, and anybody on the
 *   network can make up names that never answer. Once all are held, nobody new is found, and nobody already found
 *   is asked again: they are kept as they last answered, and so are not seen to move or leave.
 */
internal class Lookups(most: Int, private val newLine: () -> LookupLine) {
    private val free = Semaphore(most)
    private val lock = reentrantLock()

    // Guarded by [lock].
    private val idle = ArrayDeque<LookupLine>()
    private val underWay = HashMap<NsdService, Deferred<FoundPeer?>>()

    /**
     * What is known of [service] while collected: `null` once it has been asked and has not answered. It is asked
     * again and again, because a line gives one answer and not what changes after it. Waiting for a free line says
     * nothing, and leaves the last answer standing.
     */
    fun follow(service: NsdService): Flow<FoundPeer?> = flow {
        var afterFailure = AFTER_FAILURE
        while (true) {
            // Cancelling stops the waiting and not the lookup.
            val answer = lookUp(service)
            val peer = withTimeoutOrNull(ANSWER_LIMIT) { answer.await() } ?: run {
                emit(null)
                answer.await()
            }
            emit(peer)
            if (peer == null) {
                delay(afterFailure)
                afterFailure = (afterFailure * 2).coerceAtMost(SLOWEST_AFTER_FAILURE)
            } else {
                afterFailure = AFTER_FAILURE
                delay(ASK_AGAIN)
            }
        }
    }

    /** The lookup of [service] under way, begun once there is a line for it if there was none. */
    private suspend fun lookUp(service: NsdService): Deferred<FoundPeer?> =
        lock.withLock { underWay[service] } ?: run {
            free.acquire()
            // Somebody may have asked for the same one while this waited.
            lock.withLock { underWay[service]?.also { free.release() } ?: begin(service) }
        }

    /** Call under [lock], with a permit from [free]. */
    private fun begin(service: NsdService): Deferred<FoundPeer?> {
        val answer = CompletableDeferred<FoundPeer?>()
        underWay[service] = answer
        val line = try {
            idle.removeFirstOrNull() ?: newLine()
        } catch (_: RuntimeException) {
            finish(service, line = null, answer, peer = null)
            return answer
        }
        try {
            line.lookUp(service) { peer -> finish(service, line, answer, peer) }
        } catch (_: RuntimeException) {
            finish(service, line, answer, peer = null)
        }
        return answer
    }

    /** Once for each lookup, however often the line reports. */
    private fun finish(service: NsdService, line: LookupLine?, answer: CompletableDeferred<FoundPeer?>, peer: FoundPeer?) {
        lock.withLock {
            if (underWay[service] !== answer) return
            underWay -= service
            if (line != null) idle += line
        }
        free.release()
        answer.complete(peer)
    }
}
