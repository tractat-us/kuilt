@file:OptIn(kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi::class)

package us.tractat.kuilt.core.internal

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged

/**
 * A scope-free view of two sources through [fold]. Reads go straight to both, so it cannot lag them, and
 * no coroutine is left to cancel. [fold] may give one result for several inputs: equal results are not repeated.
 */
internal class FoldedStateFlow<A, B, R>(
    private val first: StateFlow<A>,
    private val second: StateFlow<B>,
    private val fold: (A, B) -> R,
) : StateFlow<R> {
    override val value: R get() = fold(first.value, second.value)
    override val replayCache: List<R> get() = listOf(value)
    override suspend fun collect(collector: FlowCollector<R>): Nothing {
        combine(first, second, fold).distinctUntilChanged().collect(collector)
        awaitCancellation()
    }
}
