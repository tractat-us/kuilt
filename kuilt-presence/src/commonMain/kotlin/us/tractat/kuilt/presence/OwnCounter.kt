package us.tractat.kuilt.presence

import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlin.time.Clock

/**
 * The number on this device's next statement: one more than the last, or the wall clock in
 * milliseconds when that is higher. So a device that restarts comes back above its old number with
 * nothing stored, unless its clock was set back too.
 */
internal class OwnCounter(private val wallClock: Clock) {
    private val lock = reentrantLock()
    private var last = -1L

    fun next(): Long {
        val now = wallClock.now().toEpochMilliseconds()
        return lock.withLock {
            // At the highest number there is no next one, and the relay sends nothing.
            val following = if (last == Long.MAX_VALUE) last else last + 1
            maxOf(following, now).also { last = it }
        }
    }

    /** Goes past [heard], a number this device used before it restarted. */
    fun passed(heard: Long): Unit = lock.withLock { last = maxOf(last, heard) }
}
