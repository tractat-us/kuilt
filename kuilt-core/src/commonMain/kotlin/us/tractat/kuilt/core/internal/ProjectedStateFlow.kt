@file:OptIn(kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi::class)

package us.tractat.kuilt.core.internal

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/**
 * A scope-free view of one [part] of [whole]. Unlike [MappedStateFlow], [part] may be the same for several wholes:
 * equal results are not repeated.
 */
internal class ProjectedStateFlow<T, R>(
    private val whole: StateFlow<T>,
    private val part: (T) -> R,
) : StateFlow<R> {
    override val value: R get() = part(whole.value)
    override val replayCache: List<R> get() = listOf(value)
    override suspend fun collect(collector: FlowCollector<R>): Nothing {
        whole.map { part(it) }.distinctUntilChanged().collect(collector)
        awaitCancellation()
    }
}
