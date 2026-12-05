package us.tractat.kuilt.warp

import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import us.tractat.kuilt.crdt.Patch
import us.tractat.kuilt.crdt.Quilted
import us.tractat.kuilt.quilter.Quilter

/**
 * A [WarpNode]'s lock, which publishes the node's replicator writes once it is let go (#4165, after
 * #4128).
 *
 * A write under this lock goes into its [Quilter] through [mutate], which publishes nothing. When the
 * outermost hold on the thread lets go, every replicator its holds wrote is published, holding no
 * lock of the node's. So a collector of a replicator's state that the write resumes runs with no
 * lock held, whatever its dispatcher: the node's own queue collectors, and the ops they claim and
 * run. Under the old order the replicator published from inside this lock, and on a dispatcher that
 * does not dispatch a consumer's op ran holding it.
 *
 * Code under this lock reads a replicator's [Quilter.current], never its `state`: a write another
 * thread made under the lock can be unpublished yet, so `state` can lag it there.
 */
internal class WarpLock {
    /** Named `lock` so a JVM test can read it by reflection. */
    private val lock = reentrantLock()

    /** How deep the holder of [lock] is in it. Under [lock]. */
    private var holds = 0

    /** The replicators the current outermost hold wrote, in the order first written. Under [lock]. */
    private var written = LinkedHashSet<Quilter<*>>()

    /**
     * Runs [block] under the lock, and publishes what it wrote once the outermost hold lets go, also
     * when [block] throws: its exception then carries any the publication throws as suppressed.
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

    /**
     * [Quilter.mutate]s [quilter] without publishing, and has the outermost hold publish it once it
     * lets go. Under the lock.
     */
    fun <S : Quilted<S>> mutate(quilter: Quilter<S>, transform: (S) -> Patch<S>) {
        check(holds > 0) { "a replicator write outside the warp node's lock" }
        written += quilter
        quilter.writeWithoutPublishing { quilter.mutate(transform) }
    }

    /** Whether this thread is inside a hold. Under the lock, so another thread's hold is waited out: a test's witness. */
    fun isHeldByThisThread(): Boolean = lock.withLock { holds > 0 }

    fun enter() {
        lock.lock()
        holds++
    }

    /**
     * Leaves a hold. When it was the outermost, publishes every replicator its holds wrote once the
     * lock is let go. Each is published even if an earlier one throws, since a publication skipped is
     * a wake-up lost. The first throwable is rethrown with the rest suppressed in it, unless
     * [primary], the block's own, is already on its way out: then it carries them all.
     */
    fun exit(primary: Throwable?) {
        var toPublish: Collection<Quilter<*>> = emptyList()
        try {
            holds--
            if (holds == 0 && written.isNotEmpty()) {
                toPublish = written
                written = LinkedHashSet()
            }
        } finally {
            lock.unlock()
        }
        var failure: Throwable? = primary
        for (quilter in toPublish) {
            try {
                quilter.publish()
            } catch (thrown: Throwable) {
                val first = failure
                if (first == null) failure = thrown else if (first !== thrown) first.addSuppressed(thrown)
            }
        }
        if (primary == null) failure?.let { throw it }
    }
}
