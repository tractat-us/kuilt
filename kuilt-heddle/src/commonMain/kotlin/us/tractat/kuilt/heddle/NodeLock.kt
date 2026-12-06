package us.tractat.kuilt.heddle

import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock

/**
 * A [HeddleNode]'s lock, which publishes what the node changed under it once it is let go (#4128,
 * #4165).
 *
 * A section under the lock changes the node's state and publishes nothing: a ledger write goes into
 * the replicator without being published, and a liveness change moves only the node's own copy of
 * [HeddleNode.unreachable]. When the outermost hold on the thread lets go, [snapshot] runs under the
 * lock and [publish] runs with it released, holding no lock of the node's and none of the
 * replicator's. So a collector of the ledger or of `unreachable` that a change resumes runs with
 * neither held, whatever its dispatcher.
 *
 * A caller holding a lock of its own uses [withLockDeferred], which publishes nothing and leaves the
 * change for the next outermost [withLock] to exit, on any thread. A governed node's control plane
 * writes that way, holding its control lock, and then publishes through [withLock] once it has let
 * that lock go too ([HeddleControlPlane]). Under the old order the node published from inside its
 * own lock, and an inline collector that called back into the node or waited on another thread took
 * a lock out of order.
 *
 * @param snapshot called under the lock as an outermost [withLock] lets go: what to publish.
 * @param publish called with [snapshot]'s value, holding neither the node's lock nor the
 *   replicator's, after every outermost [withLock].
 */
internal class NodeLock<P>(
    private val snapshot: () -> P,
    private val publish: (P) -> Unit,
) {
    /**
     * Named `lock` because `:kuilt-heddle`'s real-thread tests read it by reflection, as
     * `HeddleNode.lock.lock`, to see who holds it and who queues on it.
     */
    private val lock = reentrantLock()

    /** How deep the holder of [lock] is in it. Under [lock]. */
    private var holds = 0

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
            exit(drain = true, primary = failure)
        }
    }

    /**
     * [withLock], except that the outermost hold publishes nothing: what it changed waits for the
     * next outermost [withLock] to let go, on any thread. For a caller that holds a lock of its own,
     * which must then make that [withLock] once it has let its own go.
     */
    inline fun <T> withLockDeferred(block: () -> T): T {
        enter()
        try {
            return block()
        } finally {
            exit(drain = false, primary = null)
        }
    }

    /** Whether this thread is inside a hold. Under the lock, so another thread's hold is waited out: a test's witness. */
    fun isHeldByThisThread(): Boolean = lock.withLock { holds > 0 }

    /**
     * Fails unless this thread is inside a hold: for state only the lock may change. Asked under the
     * lock, so another thread's hold cannot pass for this one's.
     */
    fun checkHeld() {
        check(isHeldByThisThread()) { "a change to the node's state outside the node's lock" }
    }

    fun enter() {
        lock.lock()
        holds++
    }

    /** Leaves a hold; [primary] is the block's own throwable when it threw, which a failing publication must not mask. */
    fun exit(drain: Boolean, primary: Throwable?) {
        var pending: Pending<P>? = null
        try {
            holds--
            if (holds == 0 && drain) pending = Pending(snapshot())
        } finally {
            lock.unlock()
        }
        if (pending == null) return
        if (primary == null) {
            publish(pending.value)
        } else {
            try {
                publish(pending.value)
            } catch (thrown: Throwable) {
                if (thrown !== primary) primary.addSuppressed(thrown)
            }
        }
    }

    /** A snapshot taken, so a `null` [P] is still one. */
    private class Pending<P>(val value: P)
}
