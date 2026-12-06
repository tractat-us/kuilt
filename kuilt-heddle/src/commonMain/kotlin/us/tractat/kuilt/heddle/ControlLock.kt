package us.tractat.kuilt.heddle

import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock

/**
 * A [HeddleControlPlane]'s lock, and the only thing that runs what an apply under it leaves to do
 * (#4165, after #4128).
 *
 * A section under the lock changes the control plane's state and queues its effects with
 * [afterRelease]: publishing the ledger writes it made, its node-side membership effect, completing
 * the calls waiting on its act, launching an ack. The thread that leaves the outermost section runs
 * them, in the order queued, holding no lock. So nothing a consumer wrote runs under the control
 * lock, on any dispatcher: not a collector of the ledger, not a caller resumed by its completion.
 * The lock order stays control, then node, then replicator, with nothing that could take them the
 * other way round.
 */
internal class ControlLock {
    /** Named `lock` so a JVM test can read it by reflection, as [NodeLock]'s is. */
    private val lock = reentrantLock()

    /** How deep the holder of [lock] is in it. Under [lock]. */
    private var holds = 0

    /** What the sections of the current outermost hold left to run once it is let go. Under [lock]. */
    private var effects = mutableListOf<() -> Unit>()

    /**
     * Runs [block] under the lock. When this is the outermost section on the stack, the effects its
     * sections queued run once the lock is let go, also when [block] throws, whose exception then
     * carries any they throw as suppressed.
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
        check(holds > 0) { "afterRelease outside the control lock" }
        effects += effect
    }

    /** Whether this thread is inside a hold. Under the lock, so another thread's hold is waited out: a test's witness. */
    fun isHeldByThisThread(): Boolean = lock.withLock { holds > 0 }

    fun enter() {
        lock.lock()
        holds++
    }

    /**
     * Leaves a section. When it was the outermost, runs its effects once the lock is let go. Each runs
     * even if an earlier one throws, since an effect skipped is a caller never answered or a write
     * never published. The first throwable is rethrown with the rest suppressed in it, unless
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
