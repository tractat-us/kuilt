@file:OptIn(kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi::class)

package us.tractat.kuilt.nw

import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.StateFlow

/**
 * A scope-free view of one component of [source]. Not `:kuilt-core`'s internal `MappedStateFlow`, which
 * this module cannot see and which requires an injective transform: a membership change moves the
 * roster without the state (a second remote arriving), and closing a seam that is alone moves the
 * state without the roster, so equal consecutive values are dropped per collector here, which is what the [StateFlow]
 * contract requires.
 */
internal class Projection<T, R>(
    private val source: StateFlow<T>,
    private val component: (T) -> R,
) : StateFlow<R> {
    override val value: R get() = component(source.value)
    override val replayCache: List<R> get() = listOf(value)

    override suspend fun collect(collector: FlowCollector<R>): Nothing {
        // `last` is confined to this collect call, which the source drives sequentially. `emitted`
        // rather than a nullable `last`, since `R` may itself be nullable.
        var emitted = false
        var last: R? = null
        source.collect { snapshot ->
            val next = component(snapshot)
            if (!emitted || next != last) {
                emitted = true
                last = next
                collector.emit(next)
            }
        }
    }
}
