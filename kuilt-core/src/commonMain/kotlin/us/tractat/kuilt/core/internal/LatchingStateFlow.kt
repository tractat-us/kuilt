@file:OptIn(kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi::class)

package us.tractat.kuilt.core.internal

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.takeWhile

/**
 * A scope-free [StateFlow] view that **follows** [source] until [latched] flips to `true`, then
 * reports [terminal] and never changes again.
 *
 * ## Contract
 *  - [latched] must be **monotonic**: once `true` it never returns to `false`. That is the whole
 *    premise — it is what makes [terminal] *terminal* rather than merely a value the view happens
 *    to be showing, and it is what lets this preserve [StateFlow]'s distinct-until-changed
 *    guarantee (below).
 *  - [terminal] is a constant, and is the only value observable once [latched] is `true`.
 *
 * ## Why this is not [MappedStateFlow]
 * The [MappedStateFlow] shape — a state-dependent `transform` over [source] — cannot express this
 * safely. Its own precondition is that `transform` is **injective** on [source]'s distinct values,
 * and a transform collapsing every input onto one constant is the opposite of injective. The
 * consequence is concrete rather than notational: [source] may keep changing after the latch (a
 * shared registry other parties still mutate), and a mapped view would push a **duplicate**
 * `terminal` to every surviving collector on each such change, breaking distinct-until-changed for
 * exactly the consumers watching for the latch.
 *
 * Latching avoids that by construction: after the latch, [source] changes are not forwarded **at
 * all**. Before the latch, what is forwarded is [source] itself, which is already
 * distinct-until-changed because it is a [StateFlow]. So no de-duplication operator is needed
 * *within* either phase.
 *
 * ## The boundary between the phases is the one place that needs a check
 * Neither phase can produce a duplicate on its own, but the **transition** can: if the last value
 * published while following already equals [terminal], the latch changes nothing, and publishing
 * [terminal] anyway would republish a value the collector is already holding. [collect] therefore
 * emits [terminal] only when it differs from the last value that collector was actually handed —
 * which is a strictly narrower check than a blanket `distinctUntilChanged()`, because it is the
 * only comparison the two phases cannot already make for themselves.
 *
 * Concretely, on `InMemorySeam`: a seam that is the sole member of its mesh already publishes
 * `{ selfId }`, so tearing it must publish nothing at all. Same for a seam whose only remote left
 * before it closed.
 *
 * ## Source first, latch second (#4251)
 * Both [value] and [collect] read [source] and then [latched], never the other way round, and a
 * source reading counts as latched if the latch is up by the time it is used. The writer flips the
 * latch *before* it moves the source somewhere collectors must not see (`InMemorySeam.close` latches,
 * then removes itself from the registry, which can leave it `{}`). So a source value read after that
 * move is always followed by a latch read that sees `true`.
 *
 * Checking the latch first is the race: the closing thread can flip it and empty the source between
 * the two reads. In [collect] the two readings also arrive on separate collectors, and a collector
 * still busy with its previous value can take the source reading alone, before the latch reading has
 * reached it. Either way the view handed out `{}`, and `electHost` threw on it.
 *
 * ## Cancellation
 * [collect] on a [StateFlow] returns `Nothing` — it never completes normally — so after emitting
 * [terminal] this suspends in [awaitCancellation] rather than returning. That leaves the collector
 * cancellable exactly as any other [StateFlow] collection is.
 *
 * Owns no [kotlinx.coroutines.CoroutineScope]: everything happens inside the *collector's* own
 * coroutine, which is what lets a scope-free type (`InMemorySeam`) expose it as its `peers`.
 */
internal class LatchingStateFlow<T : Any>(
    private val source: StateFlow<T>,
    private val latched: StateFlow<Boolean>,
    private val terminal: T,
) : StateFlow<T> {

    private data class Reading<T>(val value: T, val latched: Boolean)

    override val value: T get() = source.value.let { current -> if (latched.value) terminal else current }

    override val replayCache: List<T> get() = listOf(value)

    override suspend fun collect(collector: FlowCollector<T>): Nothing {
        // `takeWhile` stops BEFORE the first latched reading, so the emission below is the only one
        // that can carry `terminal` — reached whether the latch flipped mid-collection or had
        // already flipped when this collector subscribed.
        //
        // `lastEmitted` is what closes the boundary case. `null` means "this collector has been
        // handed nothing yet", which is exactly the already-latched subscriber (`takeWhile` stops
        // before its first reading) — and it must still receive `terminal`, since that is its
        // initial value. The [T] : Any bound is what lets `null` carry that meaning unambiguously.
        var lastEmitted: T? = null
        // `latched.value` re-reads the latch after `current` arrived: the latch reading may still be
        // on its way, and a source value written after the latch flipped must not get through.
        combine(source, latched) { current, isLatched -> Reading(current, isLatched || latched.value) }
            .takeWhile { !it.latched }
            .collect {
                collector.emit(it.value)
                lastEmitted = it.value
            }
        if (lastEmitted != terminal) collector.emit(terminal)
        awaitCancellation()
    }
}
