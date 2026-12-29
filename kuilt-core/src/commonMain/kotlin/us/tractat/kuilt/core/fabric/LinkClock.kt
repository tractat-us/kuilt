package us.tractat.kuilt.core.fabric

import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.ZERO
import kotlin.time.TimeSource

/**
 * The time a [LinkPace] is told. It is the machine's steady clock, and never behind a wait that has ended here.
 *
 * On a real dispatcher the second half changes nothing. Under a test's virtual time the steady clock hardly moves,
 * unless the test gives its own [LinkSettings.time]. So there the waits are what time is made of. A link that read the steady clock alone would wait 100 ms, find
 * that no time had passed, and wait again.
 *
 * Between two waits a reading under virtual time is a little behind. It is ahead only by the real time a test took.
 */
internal class LinkClock(source: TimeSource = TimeSource.Monotonic) {
    private val origin = source.markNow()
    private val lock = reentrantLock()
    private var ahead = ZERO

    fun now(): Duration = lock.withLock { origin.elapsedNow() + ahead }

    /** Wait for [event], but no longer than [atMost]. */
    suspend fun await(atMost: Duration, event: suspend () -> Unit) {
        val until = now() + atMost
        val happened = withTimeoutOrNull(atMost) { event() }
        if (happened == null) lock.withLock { ahead += (until - now()).coerceAtLeast(ZERO) }
    }
}
