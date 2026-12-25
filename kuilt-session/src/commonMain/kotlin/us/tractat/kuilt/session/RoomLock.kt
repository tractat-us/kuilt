package us.tractat.kuilt.session

import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock

/**
 * A room's lock, and the only thing that runs what a section under it leaves to do afterwards.
 *
 * A section that decides something may also have to start a coroutine that runs code a consumer wrote, as a
 * host starts signing a notice in the section that numbers it. On an unconfined scope a launch runs its first
 * steps at once, on the launching thread, so a launch under the lock would run that code under the lock. A
 * section queues it with [afterRelease] instead. The thread that leaves the outermost section then runs what
 * was queued, in order, holding no lock.
 */
internal class RoomLock {
    private val lock = reentrantLock()

    /** How deep the holder of [lock] is in it. Under [lock]. */
    private var holds = 0

    /** What the sections of the current outermost hold left to run once it is let go. Under [lock]. */
    private var effects = mutableListOf<() -> Unit>()

    /**
     * Runs [block] under the lock. When this is the outermost section on the stack, what its sections queued
     * runs once the lock is let go, also when [block] throws. That exception then carries any those throw as
     * suppressed.
     */
    inline fun <T> withLock(block: () -> T): T {
        enter()
        var failure: Throwable? = null
        try {
            return block()
        } catch (thrown: Throwable) {
            failure = thrown
            throw thrown
        } finally {
            exit(primary = failure)
        }
    }

    /** Queues [effect] to run once the outermost section on this stack has let the lock go. Under the lock. */
    fun afterRelease(effect: () -> Unit) {
        check(holds > 0) { "afterRelease outside the room's lock" }
        effects += effect
    }

    /** Whether this thread is inside a section: a test's witness. Waits out another thread's section. */
    fun isHeldByThisThread(): Boolean = lock.withLock { holds > 0 }

    fun enter() {
        lock.lock()
        holds++
    }

    /**
     * Leaves a section. When it was the outermost, runs its effects once the lock is let go, each of them even
     * if an earlier one throws. The first throwable is rethrown with the rest suppressed in it, unless
     * [primary], the section's own, is already on its way out: then it carries them all.
     */
    fun exit(primary: Throwable?) {
        var toRun: List<() -> Unit> = emptyList()
        try {
            holds--
            if (holds == 0 && effects.isNotEmpty()) {
                toRun = effects
                effects = mutableListOf()
            }
        } finally {
            lock.unlock()
        }
        var failure: Throwable? = primary
        for (effect in toRun) {
            try {
                effect()
            } catch (thrown: Throwable) {
                val first = failure
                if (first == null) failure = thrown else if (first !== thrown) first.addSuppressed(thrown)
            }
        }
        if (primary == null) failure?.let { throw it }
    }
}
