package us.tractat.kuilt.heddle

import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock

/**
 * A [HeddleNode]'s lock, which publishes the node's ledger writes once it is let go (#4128).
 *
 * A ledger write under this lock goes into the replicator without being published, and marks the
 * hold dirty ([wrote]). When the outermost hold on the thread lets go, [publish] runs, holding no
 * lock of the node's and none of the replicator's, so a collector of the ledger that the write
 * resumes runs with neither held, whatever its dispatcher. A caller's own lock is another matter:
 * a governed node's control plane writes through the node holding its control lock, so that write
 * publishes inside the control lock until #4165. Under the old order the node published from
 * inside its own lock, and an inline collector that called back into the node or waited on another
 * thread took a lock out of order.
 *
 * @param publish called holding neither the node's lock nor the replicator's, after an outermost
 *   hold that wrote.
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

    /**
     * Runs [block] under the lock, and publishes once the outermost hold lets go, also when [block]
     * throws: its exception then carries one the publication throws as suppressed, rather than being
     * replaced by it.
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

    /** Leaves a hold; [primary] is the block's own throwable when it threw, which a failing publication must not mask. */
    fun exit(primary: Throwable?) {
        val publishNow: Boolean
        try {
            holds--
            publishNow = holds == 0 && dirty
            if (publishNow) dirty = false
        } finally {
            lock.unlock()
        }
        if (!publishNow) return
        if (primary == null) {
            publish()
        } else {
            try {
                publish()
            } catch (thrown: Throwable) {
                if (thrown !== primary) primary.addSuppressed(thrown)
            }
        }
    }
}
