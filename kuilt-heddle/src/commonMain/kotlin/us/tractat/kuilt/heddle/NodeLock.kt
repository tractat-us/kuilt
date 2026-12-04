package us.tractat.kuilt.heddle

import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock

/**
 * A [HeddleNode]'s lock, which publishes the node's ledger writes once it is let go (#4128).
 *
 * A ledger write under this lock goes into the replicator without being published, and marks the
 * hold dirty ([wrote]). When the outermost hold on the thread lets go, [publish] runs, holding no
 * lock of the node's and none of the replicator's, so a collector of the ledger that the write
 * resumes runs with nothing held, whatever its dispatcher. Under the old order the node published
 * from inside its own lock, and an inline collector that called back into the node or waited on
 * another thread took a lock out of order.
 *
 * @param publish called with no lock held, after an outermost hold that wrote.
 */
internal class NodeLock(private val publish: () -> Unit) {
    /**
     * Named `lock` because `:kuilt-heddle`'s real-thread tests read it by reflection, as
     * `HeddleNode.lock.lock`, to see who holds it and who queues on it.
     */
    private val lock = reentrantLock()

    /** How deep the holder of [lock] is in it. Under [lock]. */
    private var holds = 0

    /** Whether a hold of the current outermost one wrote the ledger. Under [lock]. */
    private var dirty = false

    /** Runs [block] under the lock, and publishes once the outermost hold lets go, also when [block] throws. */
    inline fun <T> withLock(block: () -> T): T {
        enter()
        try {
            return block()
        } finally {
            exit()
        }
    }

    /** Notes that this hold writes the ledger, so the outermost one publishes. Under the lock. */
    fun wrote() {
        check(holds > 0) { "a ledger write outside the node's lock" }
        dirty = true
    }

    /** Whether this thread is inside a hold. Under the lock, so another thread's hold is waited out: a test's witness. */
    fun isHeldByThisThread(): Boolean = lock.withLock { holds > 0 }

    fun enter() {
        lock.lock()
        holds++
    }

    fun exit() {
        val publishNow: Boolean
        try {
            holds--
            publishNow = holds == 0 && dirty
            if (publishNow) dirty = false
        } finally {
            lock.unlock()
        }
        if (publishNow) publish()
    }
}
