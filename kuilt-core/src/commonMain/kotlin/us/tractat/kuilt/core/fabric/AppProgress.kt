package us.tractat.kuilt.core.fabric

import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import us.tractat.kuilt.core.CoreInternalApi
import us.tractat.kuilt.core.keepingTime
import kotlin.time.Duration

/** How often within one stall bound a far end whose frame waits hears that the app goes on, at most. */
private const val SIGNS_PER_STALL_BOUND = 3

/**
 * How long this end leaves between two signs. The far end lets go by its own bound, which this end does not know. So a [stallBound] over the default
 * counts as the default: an app that asks for more patience must not lose peers by it.
 */
internal fun signEvery(stallBound: Duration): Duration = minOf(stallBound, DEFAULT_MESH_STALL_BOUND) / SIGNS_PER_STALL_BOUND

/**
 * Whether the app goes on taking frames, and who has to hear of it (#4903).
 *
 * A far end lets a link go on which it hears of no progress. While its frame waits here, there is none to report, however fast the app reads
 * the frames ahead of it. So the link gives a sign instead ([whileWaiting]): **every [signEvery] at most, and only if the app has taken a frame
 * since the last one, or has none to take.** For an app that has stopped there is no sign, and the far end finds out.
 *
 * One timer serves all links, and runs only while one of them waits.
 */
internal class AppProgress(private val scope: CoroutineScope, private val signEvery: Duration) {
    private class Waiter(val sign: () -> Unit)

    /** How many frames wait for the app to make room. */
    private val waiting = MutableStateFlow(0)
    private val taken = MutableStateFlow(0L)

    // A sign that is late costs this end the link (#4978).
    @OptIn(CoreInternalApi::class)
    private val timed = scope.coroutineContext.keepingTime()

    private val lock = reentrantLock()

    // Guarded by [lock].
    private val waiters = mutableListOf<Waiter>()
    private var timerRuns = false

    /** How many frames the app has taken. For [goesOnSince]. */
    val takenSoFar: Long get() = taken.value

    /** The app has taken a frame, or its policy has dropped one. */
    fun tookOne(): Unit = taken.update { it + 1 }

    /** Whether the app has taken a frame since [mark], a [takenSoFar], or no frame waits for it. While frames wait and it takes none, it has stopped. */
    fun goesOnSince(mark: Long): Boolean = waiting.value == 0 || taken.value != mark

    /** Runs [deliver], which may have to wait for the app. */
    suspend fun <T> whileDelivering(deliver: suspend () -> T): T {
        waiting.update { it + 1 }
        try {
            return deliver()
        } finally {
            waiting.update { it - 1 }
        }
    }

    /** Runs [wait], and calls [sign] now and then while the app goes on. [sign] must not suspend, block or throw. */
    suspend fun <T> whileWaiting(sign: () -> Unit, wait: suspend () -> T): T {
        val waiter = Waiter(sign)
        val first = lock.withLock {
            waiters += waiter
            !timerRuns.also { timerRuns = true }
        }
        if (first) scope.launch(timed) { giveSigns() }
        try {
            return wait()
        } finally {
            lock.withLock { waiters -= waiter }
        }
    }

    /**
     * Runs [wait] where a wait ends in time on Apple too (#4978). For a wait that gives signs by itself. No code of the app's may run in it.
     */
    suspend fun <T> inTime(wait: suspend () -> T): T = withContext(timed.minusKey(Job)) { wait() }

    private suspend fun giveSigns() {
        while (true) {
            val mark = taken.value
            delay(signEvery)
            combine(waiting, taken) { waiting, taken -> waiting == 0 || taken != mark }.first { it }
            val waiters = lock.withLock {
                if (waiters.isEmpty()) {
                    timerRuns = false
                    return
                }
                waiters.toList()
            }
            waiters.forEach { it.sign() }
        }
    }
}
