@file:OptIn(kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi::class)

package us.tractat.kuilt.quilter

import kotlinx.atomicfu.locks.reentrantLock
import kotlinx.atomicfu.locks.withLock
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlin.concurrent.Volatile
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.crdt.VersionVector

/**
 * One snapshot of everything a [Quilter] publishes, taken under its lock (#4128).
 *
 * [version] is assigned under the lock, one higher than the last snapshot taken, and only when
 * something in the view changed. Every snapshot comes from the one lock-guarded truth, so the
 * snapshots form a single chain, and on a chain the join is the max: keeping the higher [version]
 * is the join, at the cost of one comparison (the ruling on #4128, comment 7426159627).
 *
 * Compared by identity: two views are never merged field by field, and the public flows each
 * compare their own field.
 */
internal class View<S>(
    val version: Long,
    val state: S,
    val delivered: VersionVector,
    val cut: CutFrontier,
    val universalAck: Long,
    val peersAhead: Set<PeerId>,
)

/**
 * The replicator's lock, and the only thing that publishes what it guards (#4128).
 *
 * Code under the lock cannot publish: the [MutableStateFlow] is private to this class and is
 * written only by [exit], after the outermost section on a stack has let the lock go. A section
 * returns its effects instead, as [afterRelease] callbacks and as the change [snapshot] reports,
 * and the thread that leaves the outermost section runs them holding no lock. So no collector of
 * [published] is ever resumed under the lock, on any dispatcher, and no send launched by a section
 * runs under it either.
 *
 * Publication is a max-register on [View.version]: two threads that left their sections in one
 * order may publish in the other, and the later version wins whichever lands last. A write is
 * published before its call returns: every outermost section publishes the latest snapshot as it
 * leaves, changed or not. That matters for a [deferred] write: another thread's section can take
 * the snapshot holding it and not have published it yet when the writer's own next section ends,
 * so that section publishes the same view itself, and whichever lands second changes nothing.
 *
 * @param initial the view published before any section ran.
 * @param snapshot called under the lock as the outermost section ends: the view with the next
 *   version when anything in it changed, or else the last one it returned.
 * @param checkPublish called with the published view and the one replacing it, at every
 *   replacement. `null` in production; tests assert the max-register is the join with it.
 */
internal class ReplicatorLock<S>(
    initial: View<S>,
    private val snapshot: () -> View<S>,
    checkPublish: ((old: View<S>, new: View<S>) -> Unit)?,
) {
    /**
     * The oracle [publish] runs at every replacement, or `null`. A test may swap it in after
     * construction, from any thread, to check a replicator its dispatcher left unchecked.
     */
    @Volatile
    var checkPublish: ((old: View<S>, new: View<S>) -> Unit)? = checkPublish

    /**
     * Named `lock` because `:kuilt-heddle`'s real-thread tests read it by reflection, as
     * `Quilter.lock.lock`, to see who holds it and who queues on it.
     */
    private val lock = reentrantLock()

    /** How deep the holder of [lock] is in it. Under [lock]. */
    private var holds = 0

    /** What the sections of the current outermost hold, or of deferred holds, left to run after release. Under [lock]. */
    private var effects = mutableListOf<() -> Unit>()

    private val flow = MutableStateFlow(initial)

    /** What this replicator has published. Read-only: only leaving a section writes it. */
    val published: StateFlow<View<S>> = flow.asStateFlow()

    /**
     * Test-only: runs between the release of the lock and the publication of the view the
     * section left, so a test can park one thread there while another publishes.
     */
    @Volatile
    internal var beforePublishForTest: (() -> Unit)? = null

    /**
     * Runs [block] under the lock. When this is the outermost section on the stack, the view it
     * changed is published and its [afterRelease] effects run once the lock is let go, also when
     * [block] throws, whose exception then carries any they throw as suppressed.
     */
    inline fun <T> section(block: () -> T): T {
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
     * [section], except that the outermost one publishes nothing and runs no effects: they wait
     * for the next outermost [section] to exit on any thread, whether it returns or throws, or for
     * [section] with an empty block.
     */
    inline fun <T> deferred(block: () -> T): T {
        enter()
        try {
            return block()
        } finally {
            exit(drain = false, primary = null)
        }
    }

    /** Queues [effect] to run once the outermost section on this stack has let the lock go. Under the lock. */
    fun afterRelease(effect: () -> Unit) {
        check(holds > 0) { "afterRelease outside a section" }
        effects += effect
    }

    /** Whether this thread is inside a section. Under the lock, so another thread's section is waited out. */
    fun isHeldByThisThread(): Boolean = lock.withLock { holds > 0 }

    /**
     * The lock itself, for a JVM test's witness: its `isHeldByCurrentThread` is still `true` after
     * [exit] has counted the last hold down and before it unlocks, where [isHeldByThisThread] reads
     * `false`.
     */
    internal val rawLockForTest get() = lock

    fun enter() {
        lock.lock()
        holds++
    }

    /**
     * Leaves a section. When it was the outermost and [drain] is set, runs the effects and publishes
     * once the lock is let go. Each effect runs even if an earlier one throws, and the view is
     * published even if every one does, since a publication skipped is a wake-up lost. The first
     * throwable is rethrown with the rest suppressed in it, unless [primary], the section's own, is
     * already on its way out: then it carries them all.
     */
    fun exit(drain: Boolean, primary: Throwable?) {
        var view: View<S>? = null
        var toRun: List<() -> Unit> = emptyList()
        try {
            holds--
            if (holds == 0 && drain) {
                view = snapshot()
                if (effects.isNotEmpty()) {
                    toRun = effects
                    effects = mutableListOf()
                }
            }
        } finally {
            lock.unlock()
        }
        var failure: Throwable? = primary
        fun record(thrown: Throwable) {
            val first = failure
            if (first == null) failure = thrown else if (first !== thrown) first.addSuppressed(thrown)
        }
        // Sends first, so a collector that writes from its resume sends after this section's frames.
        for (effect in toRun) {
            try {
                effect()
            } catch (thrown: Throwable) {
                record(thrown)
            }
        }
        if (view != null) {
            try {
                publish(view)
            } catch (thrown: Throwable) {
                record(thrown)
            }
        }
        if (primary == null) failure?.let { throw it }
    }

    private fun publish(next: View<S>) {
        beforePublishForTest?.invoke()
        val check = checkPublish
        flow.update { old ->
            if (old.version >= next.version) {
                old
            } else {
                check?.invoke(old, next)
                next
            }
        }
    }
}

/**
 * One field of a published [View], as a [StateFlow]. Owns no coroutine and stores nothing, so it
 * never lags the view. Distinct consecutive values only, per collector: a view that changed another
 * field leaves this one equal, and a [StateFlow] never emits an equal value twice in a row.
 */
internal class ViewField<S, T>(
    private val source: StateFlow<View<S>>,
    private val field: (View<S>) -> T,
) : StateFlow<T> {
    override val value: T get() = field(source.value)
    override val replayCache: List<T> get() = listOf(value)

    override suspend fun collect(collector: FlowCollector<T>): Nothing {
        // Confined to this collect call, which the source drives one value at a time.
        var last: Any? = UNSET
        source.collect { view ->
            val next = field(view)
            if (last === UNSET || (next !== last && next != last)) {
                last = next
                collector.emit(next)
            }
        }
    }

    private companion object {
        val UNSET = Any()
    }
}
