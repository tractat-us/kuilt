package us.tractat.kuilt.quilter

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onEach
import us.tractat.kuilt.core.ScopedCloseable
import us.tractat.kuilt.crdt.Fugue
import us.tractat.kuilt.crdt.FugueOp
import us.tractat.kuilt.crdt.Patch
import us.tractat.kuilt.crdt.VersionVector

private val logger = KotlinLogging.logger("us.tractat.kuilt.crdt.FugueGcCoordinator")

/**
 * Coordinator that drives tombstone GC for a [Fugue] CRDT replicated via [Quilter],
 * once every live peer has had what goes.
 *
 * Mirrors [RgaGcCoordinator] exactly, substituting [Fugue] for [Rga] and
 * [FugueOp.Compact] for [RgaOp.Compact].
 *
 * ## Role
 *
 * The [Fugue] op-log keeps the value of every removed element unless tombstones are
 * periodically garbage-collected. What is collected keeps its place, in a few bytes, so no
 * visible element moves (#4750). A value goes once every live peer has had it: the
 * condition is **causal stability**, not a scalar watermark.
 *
 * [Quilter.cutFrontier] carries that condition as the **stable cut**: what every live peer has
 * delivered. A write that has not arrived does not hold the clean-up up, whether its author is here
 * or was evicted (#4829).
 *
 * @param state live [Fugue] state (updated by [Quilter] on every incoming delta).
 * @param cutFrontier what every live peer has delivered, from [Quilter.cutFrontier].
 * @param applyCompaction called with each compaction [Patch]; the caller wires this to
 *   [Quilter.apply] so the delta propagates to all peers. It must update [state] before it
 *   returns; one that leaves [state] unchanged throws [IllegalStateException].
 *   The [IllegalStateException] escapes the GC pump: on the JVM it reaches the scope's
 *   handler; on Kotlin/Native, with no handler installed, it aborts the process.
 * @param scope the [CoroutineScope] for background coroutines.
 *
 * @see Fugue.compact
 * @see Quilter.cutFrontier
 */
public class FugueGcCoordinator<V>(
    private val state: StateFlow<Fugue<V>>,
    private val cutFrontier: StateFlow<CutFrontier>,
    private val applyCompaction: (Patch<Fugue<V>>) -> Unit,
    scope: CoroutineScope,
) : ScopedCloseable(scope) {

    private val gcJob: Job

    /** Exposed internally so tests can verify [close] cancels the GC loop. */
    internal val gcJobForTest: Job get() = gcJob

    init {
        // Re-evaluate GC on EITHER trigger: a [cutFrontier] change (the cut advanced)
        // OR a [state] change (a new tombstone appeared). A local Remove mints no author dot, so
        // it does not move [cutFrontier] — without observing [state] too, a tombstone
        // applied while the cut already covers it would never be re-considered.
        gcJob = merge(cutFrontier, state)
            .onEach { evaluate() }
            .launchIn(this.scope)
    }

    private fun evaluate() {
        compactUntilStable(cutFrontier.value.stableCut)
    }

    /**
     * Runs [Fugue.compact] in a loop until it returns null. A callback that leaves [state]
     * unchanged fails the GC job rather than looping on the same compaction.
     */
    private fun compactUntilStable(stableCut: VersionVector) {
        while (true) {
            val current = state.value
            val (_, compactOp) = current.compact(stableCut) ?: run {
                logger.debug { "[fugue-gc] nothing to compact at stableCut=$stableCut" }
                return
            }
            logger.debug { "[fugue-gc] compacting ${compactOp.positions.size} id(s) at stableCut=$stableCut" }
            val allFit = compactInParts(compactOp.positions.entries.toList()) { part ->
                applyCompaction(Patch(Fugue.empty<V>().apply(FugueOp.Compact(part.associate { it.toPair() }))))
            }
            if (!allFit) return
            checkCompactionApplied(state, current)
        }
    }
}
