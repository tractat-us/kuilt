package us.tractat.kuilt.quilter

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import us.tractat.kuilt.core.ScopedCloseable
import us.tractat.kuilt.crdt.MovableTree
import us.tractat.kuilt.crdt.MoveTreeCompact
import us.tractat.kuilt.crdt.Patch
import us.tractat.kuilt.crdt.VersionVector

private val logger = KotlinLogging.logger("us.tractat.kuilt.crdt.MovableTreeGcCoordinator")

/**
 * Coordinator that drives move-log GC for a [MovableTree] CRDT replicated via [Quilter],
 * once every live peer has had what goes.
 *
 * ## Role
 *
 * The [MovableTree] move-log grows without bound unless it is cleaned up. A `MoveOp` goes once
 * a later one has replaced it, or it was skipped, and no other op depends on it. [MovableTree.compact]
 * has the rule.
 *
 * **What it waits for.** It works through the log in order, up to the first op that is not stable:
 * `op.seq ≤ stableCut[op.replica]` for all before it. So one peer that is here but slow holds up
 * everything after the oldest op that it lacks. It also waits until nothing is on its way here,
 * `delivered.dominates(frontierMax)`. It does not wait for a peer that was evicted (#4829).
 *
 * This coordinator observes [Quilter.cutFrontier] (for cut and frontier) and
 * [Quilter.deliveredLocal] (this replica's contiguous delivered VV), then calls
 * [MovableTree.compact] in a loop until nothing further qualifies. Each resulting
 * [MoveTreeCompact] is broadcast as a [Patch] via [applyCompaction] so peers trim
 * their own logs.
 *
 * ## Loop-until-stable
 *
 * Compaction runs in a loop until [MovableTree.compact] returns `null`. One pass
 * may stop before the end of a long log, and the next goes on from there. [Quilter.apply]
 * updates [state] synchronously, so `state.value` reflects each application before the next
 * iteration. A callback that leaves [state] unchanged fails the GC job instead of repeating
 * the same compaction forever; see `checkCompactionApplied` for why the loop ends.
 *
 * ## Triggering
 *
 * Re-evaluates on EITHER trigger: a [cutFrontier] change (cut advanced or frontier changed)
 * OR a [state] change (a new move op appeared that may now be compactable). Without the
 * [state] trigger, an op applied while the cut already covers it would never be re-evaluated
 * (the [StateFlow] deduplicates unchanged cuts).
 *
 * @param state live [MovableTree] state (updated by [Quilter] on every incoming delta).
 * @param cutFrontier the atomically-published causal-stability cut + frontier from
 *   [Quilter.cutFrontier].
 * @param delivered this replica's contiguous delivered VV from [Quilter.deliveredLocal].
 * @param applyCompaction called with each compaction [Patch]; wire this to [Quilter.apply]
 *   so the delta propagates to all peers. It must update [state] before it returns; one
 *   that leaves [state] unchanged throws [IllegalStateException].
 *   The [IllegalStateException] escapes the GC pump: on the JVM it reaches the scope's
 *   handler; on Kotlin/Native, with no handler installed, it aborts the process.
 * @param scope the [CoroutineScope] for background coroutines.
 *
 * @see MovableTree.compact
 * @see Quilter.cutFrontier
 * @see Quilter.deliveredLocal
 */
public class MovableTreeGcCoordinator<V>(
    private val state: StateFlow<MovableTree<V>>,
    private val cutFrontier: StateFlow<CutFrontier>,
    private val delivered: StateFlow<VersionVector>,
    private val applyCompaction: (Patch<MovableTree<V>>) -> Unit,
    scope: CoroutineScope,
) : ScopedCloseable(scope) {

    private val gcJob: Job

    /** Exposed internally so tests can verify [close] cancels the GC loop. */
    internal val gcJobForTest: Job get() = gcJob

    init {
        gcJob = merge(cutFrontier, state)
            .onEach { evaluate() }
            .launchIn(this.scope)
    }

    private fun evaluate() {
        val cut = cutFrontier.value
        val deliveredNow = delivered.value
        val frontierComplete = deliveredNow.dominates(cut.frontierMax)
        logger.debug {
            "[movabletree-gc] stableCut=${cut.stableCut} frontierMax=${cut.frontierMax} " +
                "delivered=$deliveredNow frontierComplete=$frontierComplete"
        }
        compactUntilStable(cut, deliveredNow)
    }

    private fun compactUntilStable(cut: CutFrontier, deliveredNow: VersionVector) {
        while (true) {
            val current = state.value
            val (_, compactOp) = current.compact(
                stableCut = cut.stableCut,
                frontierMax = cut.frontierMax,
                delivered = deliveredNow,
            ) ?: run {
                logger.debug { "[movabletree-gc] nothing to compact at cut=$cut" }
                return
            }
            logger.debug {
                "[movabletree-gc] compacting ${compactOp.droppedDots.size} op(s) at " +
                    "stableCut=${cut.stableCut} frontierMax=${cut.frontierMax}"
            }
            // In the order that compact gives, so that a part is a clean-up by itself, here and at a peer that has only that.
            val allFit = compactInParts(compactOp.droppedDots.toList()) { part ->
                applyCompaction(compactDelta(MoveTreeCompact(part.toSet())))
            }
            if (!allFit) return
            checkCompactionApplied(state, current)
        }
    }

    private fun compactDelta(compactOp: MoveTreeCompact): Patch<MovableTree<V>> =
        Patch(MovableTree.empty<V>().applyCompact(compactOp))
}
