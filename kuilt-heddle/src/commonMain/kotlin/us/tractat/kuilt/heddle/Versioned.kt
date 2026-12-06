@file:OptIn(kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi::class)

package us.tractat.kuilt.heddle

import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/**
 * One snapshot of a value a lock guards, with the [version] it was taken at (#4165).
 *
 * The version is assigned under the lock, one higher than the last, and only when [value] changed.
 * Every snapshot comes from one lock-guarded truth, so the snapshots form a single chain, and on a
 * chain keeping the higher version is the join: a thread that let go of the lock first and publishes
 * last cannot move the published value back. The same max-register `Quilter` publishes its view
 * through (#4128).
 */
internal class Versioned<out T>(val version: Long, val value: T) {
    /** This, or the next version holding [next] when [next] differs from [value]. */
    fun moveTo(next: @UnsafeVariance T): Versioned<T> = if (next == value) this else Versioned(version + 1, next)
}

/** Publishes [next] unless the published snapshot is already as new: a max-register on [Versioned.version]. */
internal fun <T> MutableStateFlow<Versioned<T>>.publishNewer(next: Versioned<T>) {
    if (value.version >= next.version) return
    update { if (it.version >= next.version) it else next }
}

/**
 * The value of a published [Versioned], as a [StateFlow]. Owns no coroutine and stores nothing, so it
 * never lags the source. Distinct consecutive values only, per collector, as a [StateFlow] promises.
 */
internal class VersionedValue<T>(private val source: StateFlow<Versioned<T>>) : StateFlow<T> {
    override val value: T get() = source.value.value
    override val replayCache: List<T> get() = listOf(value)

    override suspend fun collect(collector: FlowCollector<T>): Nothing {
        // Confined to this collect call, which the source drives one value at a time.
        var last: Any? = UNSET
        source.collect { snapshot ->
            val next = snapshot.value
            if (last === UNSET || next != last) {
                last = next
                collector.emit(next)
            }
        }
    }

    private companion object {
        val UNSET = Any()
    }
}
