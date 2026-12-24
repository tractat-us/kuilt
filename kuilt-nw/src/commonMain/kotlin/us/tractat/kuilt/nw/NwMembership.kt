@file:OptIn(kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi::class)

package us.tractat.kuilt.nw

import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.StateFlow
import us.tractat.kuilt.core.CloseReason
import us.tractat.kuilt.core.PeerId
import us.tractat.kuilt.core.SeamState

/**
 * Who an [NwSeam] can reach and the lifecycle that follows from it, as ONE value (#4395).
 *
 * `Seam.peers` and `Seam.state` used to be two `MutableStateFlow` writes. Both were made under the
 * seam's lock, but readers do not take it, so a reader landed between them: `NwLoom.weave` returned
 * a seam with a remote in `peers` that still read `Weaving`, and the same gap opened on the last
 * remote leaving (`Woven` beside an empty roster) and on the close. Reordering the writes cannot close
 * it, because the transitions run in both directions: whichever flow goes first on the way up is the
 * wrong one to go first on the way down.
 *
 * So the pair is one value, and the type admits only the combinations a seam can hold. A [Live] seam's
 * state is not stored at all: it is `Woven` exactly when [peers] names a remote, so a roster and a
 * state that disagree cannot be written. A [Torn] seam's roster is its own id alone, which is
 * `Seam.peers`' collapse obligation (#1816/#2648) made a property of the value rather than of the
 * order of two writes.
 *
 * `NwSeam.peers` and `NwSeam.state` are [projections][Projection] of the one flow that holds this, so
 * each write moves both at once. What is consistent is ONE read: of [NwSeam.membership], or of a single
 * field. Two reads in a row can straddle a write and see #4395's pair again: `peers.value` then
 * `state.value` reads the flow twice, and `combine(seam.peers, seam.state)` runs a collector per flow,
 * so the one woken first emits beside the other's previous value. A reader inside this module that
 * needs the pair reads [NwSeam.membership] once; `NwLoom`'s weave waits on it.
 */
internal sealed interface NwMembership {
    val peers: Set<PeerId>
    val state: SeamState

    /** Not torn: `Woven` with a remote in [peers], `Weaving` with only this seam's own id. */
    data class Live(override val peers: Set<PeerId>) : NwMembership {
        override val state: SeamState get() = if (peers.size > 1) SeamState.Woven else SeamState.Weaving
    }

    /** Torn for [reason]. A torn fabric reaches nobody, so [peers] is [selfId] alone. */
    data class Torn(val selfId: PeerId, val reason: CloseReason) : NwMembership {
        override val peers: Set<PeerId> = setOf(selfId)
        override val state: SeamState = SeamState.Torn(reason)
    }
}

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
