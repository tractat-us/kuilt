package us.tractat.kuilt.quilter

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.flow.StateFlow
import us.tractat.kuilt.crdt.MoveTreeCompact

private val logger = KotlinLogging.logger("us.tractat.kuilt.crdt.CompactionProgress")

internal const val STALLED_CALLBACK: String =
    "applyCompaction did not update state; wire it to the Quilter.apply that publishes state"

/**
 * Fails a GC coordinator's compact-until-null loop when its `applyCompaction` callback left
 * [state] at [before].
 *
 * Each coordinator ([RgaGcCoordinator], [FugueGcCoordinator], [MovableTreeGcCoordinator]) re-reads
 * [state] after every pass, and the CRDT's `compact` is a function of that state and the cut. A
 * callback that does not update [state] synchronously — a no-op, one that launches the apply
 * elsewhere, or one wired to a different `Quilter` than the one publishing [state] — hands the
 * next pass the same state, so `compact` returns the same op and the loop never ends (#2816).
 *
 * With this check, a callback that does what the contract asks ([Quilter.apply], a join into
 * [state]) makes the loop terminate: every pass strictly raises [state] in the lattice, and the
 * joined compaction deltas name only ids already in the state the evaluation started from, so
 * there are finitely many states to climb through. Concurrent writers can keep the loop busy, but
 * only by supplying new work.
 */
internal fun <S> checkCompactionApplied(state: StateFlow<S>, before: S) {
    check(state.value != before) { STALLED_CALLBACK }
}

/**
 * Applies a compaction of [items] with [apply], in halves where the whole is more than the connection promises to carry
 * in one message ([WriteTooLarge]).
 *
 * The parts go in the order of [items], and any of them may be the last: the app closes, or no more fits. So what has gone
 * by then must be a compaction by itself. In a list each element can go alone. In a tree the order decides ([MoveTreeCompact]).
 *
 * Returns `false` when not even one item fits. What was not applied then stays for a later evaluation.
 */
internal fun <T> compactInParts(items: List<T>, apply: (List<T>) -> Unit): Boolean {
    try {
        apply(items)
        return true
    } catch (tooLarge: WriteTooLarge) {
        if (items.size == 1) {
            logger.warn { "a compaction stops, since not one element of it fits: ${tooLarge.message}" }
            return false
        }
    }
    val half = items.size / 2
    return compactInParts(items.take(half), apply) && compactInParts(items.drop(half), apply)
}
