package us.tractat.kuilt.quilter

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.yield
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
 * **Run it only on a device that is linked to every other member,** one whose [us.tractat.kuilt.core.Seam.peers] names
 * them all. It waits for nobody else. So a device that is not linked to some member can clean up before that member has
 * all of it. A move from there could then end somewhere else than it would have, though at the same place for
 * everybody (#4871). One such device is enough to do harm, since what it drops goes to everybody.
 *
 * - **Full mesh:** every device can run it.
 * - **Star:** the hub only.
 * - **Partial gossip mesh:** a device that is linked to all others, if there is one. If not, run it nowhere. The log
 *   then only grows.
 *
 * [RgaGcCoordinator] and [FugueGcCoordinator] can run on every device.
 *
 * **It needs a new replica id at each start,** which is the default of [Quilter] ([freshReplicaId]). A peer that comes back
 * under its old id with an older state still counts as having all that it told of before. Then a move of its can end
 * somewhere else, again the same for everybody. Or the clean-up waits for a write that is lost, until that peer is
 * evicted (#4863).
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
 * may stop before the end of a long log, and the next goes on from there. Between two passes other
 * coroutines get their turn, and each pass reads everything again. [Quilter.apply]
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
            .conflate() // Each pass changes the state, and one look at the end is enough for all of them.
            .onEach { compactUntilStable() }
            .launchIn(this.scope)
    }

    private suspend fun compactUntilStable() {
        while (true) {
            val cut = cutFrontier.value
            val deliveredNow = delivered.value
            logger.debug {
                "[movabletree-gc] stableCut=${cut.stableCut} frontierMax=${cut.frontierMax} " +
                    "delivered=$deliveredNow frontierComplete=${deliveredNow.dominates(cut.frontierMax)}"
            }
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
            yield()
        }
    }

    private fun compactDelta(compactOp: MoveTreeCompact): Patch<MovableTree<V>> =
        Patch(MovableTree.empty<V>().applyCompact(compactOp))
}
