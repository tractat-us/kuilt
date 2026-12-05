package us.tractat.kuilt.heddle

import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock

/**
 * A [HeddleControlPlane]'s lock, which counts its holds so a test can ask whether this thread is
 * inside it.
 */
internal class ControlLock {
    /** Named `lock` so a JVM test can read it by reflection, as [NodeLock]'s is. */
    private val lock = reentrantLock()

    /** How deep the holder of [lock] is in it. Under [lock]. */
    private var holds = 0

    /** Runs [block] under the lock. */
    inline fun <T> withLock(block: () -> T): T {
        enter()
        try {
            return block()
        } finally {
            exit()
        }
    }

    /** Whether this thread is inside a hold. Under the lock, so another thread's hold is waited out: a test's witness. */
    fun isHeldByThisThread(): Boolean = lock.withLock { holds > 0 }

    fun enter() {
        lock.lock()
        holds++
    }

    fun exit() {
        try {
            holds--
        } finally {
            lock.unlock()
        }
    }
}
