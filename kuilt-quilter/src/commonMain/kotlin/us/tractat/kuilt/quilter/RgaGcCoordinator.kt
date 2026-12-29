package us.tractat.kuilt.quilter

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onEach
import us.tractat.kuilt.core.ScopedCloseable
import us.tractat.kuilt.crdt.Patch
import us.tractat.kuilt.crdt.Rga
import us.tractat.kuilt.crdt.RgaId
import us.tractat.kuilt.crdt.RgaOp
import us.tractat.kuilt.crdt.VersionVector

private val logger = KotlinLogging.logger("us.tractat.kuilt.crdt.RgaGcCoordinator")

/**
 * Coordinator that drives tombstone GC (and optional history windowing) for an [Rga] CRDT
 * replicated via [Quilter], once every live peer has had what goes.
 *
 * ## Role
 *
 * The [Rga] op-log keeps the value of every removed element unless tombstones are periodically
 * garbage-collected. What is collected keeps its place, in a few bytes, so no visible element moves (#4750).
 * A value goes once every live peer has had it: the condition is **causal stability**, not a
 * scalar watermark.
 *
 * [Quilter.cutFrontier] carries that condition as the **stable cut**: what every live peer has
 * delivered. This coordinator observes it and hands it to [Rga.compact] on each emission. A write that
 * has not arrived does not hold the clean-up up, whether its author is here or was evicted (#4829).
 *
 * ## Loop-until-stable
 *
 * On each cut emission the coordinator calls [Rga.compact] in a loop until it returns `null`.
 * One pass takes every tombstone that is eligible, and the next takes what a [windowPolicy] adds. [Quilter.apply] publishes [state] before it
 * returns, so `state.value` reflects each [applyCompaction] before the next loop iteration. A callback that leaves [state] unchanged fails the GC job instead of
 * repeating the same compaction forever; see `checkCompactionApplied` for why the loop ends.
 *
 * Each resulting [RgaOp.Compact] is bridged into a [Patch]`<`[Rga]`<V>>` via
 * `Rga.empty<V>().apply(compactOp)` — a minimal single-op delta that any peer merges via
 * [Rga.piece], triggering the same purge on the remote op-log.
 *
 * ## Window policy
 *
 * [windowPolicy] may return additional ids to truncate from the visible prefix (history
 * windowing). The default [WindowPolicy.never] does nothing beyond causal-stability GC.
 *
 * @param state live [Rga] state (updated by [Quilter] on every incoming delta).
 * @param cutFrontier what every live peer has delivered, from [Quilter.cutFrontier].
 * @param applyCompaction called with each compaction [Patch]; the caller wires this to
 *   [Quilter.apply] so the delta propagates to all peers. It must update [state] before it
 *   returns; one that leaves [state] unchanged throws [IllegalStateException].
 *   The [IllegalStateException] escapes the GC pump: on the JVM it reaches the scope's
 *   handler; on Kotlin/Native, with no handler installed, it aborts the process.
 * @param windowPolicy optional history-windowing policy (default [WindowPolicy.never]).
 * @param scope the [CoroutineScope] for background coroutines.
 *
 * @see Rga.compact
 * @see Quilter.cutFrontier
 * @see WindowPolicy
 */
public class RgaGcCoordinator<V>(
    private val state: StateFlow<Rga<V>>,
    private val cutFrontier: StateFlow<CutFrontier>,
    private val applyCompaction: (Patch<Rga<V>>) -> Unit,
    private val windowPolicy: WindowPolicy = WindowPolicy.never(),
    scope: CoroutineScope,
) : ScopedCloseable(scope) {

    private val gcJob: Job

    /** Exposed internally so tests can verify [close] cancels the GC loop. */
    internal val gcJobForTest: Job get() = gcJob

    init {
        // Re-evaluate GC on EITHER trigger: a [cutFrontier] change (the cut advanced)
        // OR a [state] change (a new tombstone appeared). A local Remove mints no author dot, so
        // it does not move [cutFrontier] — without observing [state] too, a tombstone
        // applied while the cut already covers it would never be re-considered (the [StateFlow]
        // dedups the unchanged cut). Both triggers read the current cut fresh.
        // `this.scope` is the owned child scope inherited from ScopedCloseable.
        gcJob = merge(cutFrontier, state)
            .onEach { evaluate() }
            .launchIn(this.scope)
    }

    private fun evaluate() {
        compactUntilStable(cutFrontier.value.stableCut)
    }

    /**
     * Runs the tombstone GC ([Rga.compact]) and the history-windowing drop ([windowPolicy]) in a
     * loop until neither yields anything further for this [stableCut]. Only the first asks for the cut:
     * windowing drops visible elements on purpose.
     *
     * [Quilter.apply] updates [StateFlow] synchronously via `StateFlow.update`, so
     * `state.value` reflects each compaction before the next loop iteration: each iteration
     * reads fresh state and terminates when nothing further can be compacted (windowing shrinks
     * its own candidate set as it drops the prefix). A callback that leaves [state] unchanged
     * fails the GC job rather than looping on the same compaction.
     */
    private fun compactUntilStable(stableCut: VersionVector) {
        while (true) {
            val current = state.value
            val windowIds = windowPolicy.idsToTruncate(current.sequence, current.tombstones)
            val (_, compactOp) = compactWithWindow(current, stableCut, windowIds) ?: run {
                logger.debug { "[rga-gc] nothing to compact at stableCut=$stableCut (stable GC + window yield nothing)" }
                return
            }
            logger.debug { "[rga-gc] compacting ${compactOp.positions.size} id(s) at stableCut=$stableCut" }
            val allFit = compactInParts(compactOp.positions.entries.toList()) { part ->
                applyCompaction(Patch(Rga.empty<V>().apply(RgaOp.Compact(part.associate { it.toPair() }))))
            }
            if (!allFit) return
            checkCompactionApplied(state, current)
        }
    }

    /**
     * Merges candidates from the **two separate** compaction paths into one unified
     * [RgaOp.Compact], or `null` if there is nothing to compact:
     *
     * - **Tombstone GC** ([Rga.compact]) — drops only tombstoned, causally-stable
     *   elements (#262). This path is *never* allowed to drop a live element.
     *
     * - **History windowing** ([windowIds]) — drops the leading
     *   prefix the [windowPolicy] selected, **including live ids** (the convergent `DROP_OLDEST`).
     *
     * Either way the element keeps its place, so what is left stays in order and a concurrent
     * `Insert(J, after=dropped-I)` stands where `I` stood (#4750). The two paths stay separate by design —
     * only the windowing path takes what a peer may not have had.
     */
    private fun compactWithWindow(
        rga: Rga<V>,
        stableCut: VersionVector,
        windowIds: Set<RgaId>,
    ): Pair<Rga<V>, RgaOp.Compact>? {
        val gcPositions = rga.compact(stableCut)?.second?.positions.orEmpty()
        val liveDropIds = windowIds.intersect(rga.sequence.toSet())
        val livePositions = rga.positionsFor(liveDropIds)
        val allPositions = gcPositions + livePositions
        if (allPositions.isEmpty()) return null
        val compactOp = RgaOp.Compact(allPositions)
        return rga.apply(compactOp) to compactOp
    }
}
