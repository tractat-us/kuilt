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
 * replicated via [Quilter], gated by the **eviction-safe causal-stability barrier**
 * (ADR-003 addendum v3, #262).
 *
 * ## Role
 *
 * The [Rga] op-log grows without bound unless tombstones are periodically garbage-collected,
 * but a tombstoned `Insert(I, …)` cannot be purged while a concurrent `Insert(J, after=I)`
 * minted by a *different* author may still exist undelivered — purging `I` would orphan `J`
 * everywhere (#262). The sound condition is **causal stability**, not a scalar watermark.
 *
 * [Quilter] publishes the two version-vector quantities the barrier needs:
 * - [Quilter.cutFrontier] — an atomically-published [CutFrontier] carrying both the
 *   **stable cut** `S` (`min` over live peers — every peer has delivered everything at-or-below
 *   it) and the **frontier** `F = max(F_live, retainedFrontier)` (the highest dot any peer,
 *   live or evicted-but-retained, has told us exists). Published together (wiring invariant W1)
 *   so a compactor never observes a half-update where `F` has fallen below a known-to-exist dot.
 * - [Quilter.deliveredLocal] — this replica's own contiguous **delivered** version vector.
 *
 * This coordinator observes [cutFrontier] and, on each emission, hands `S`, `F`, and the fresh
 * [delivered] value to [Rga.compact]`(stableCut, frontierMax, delivered)`. That method refuses GC
 * unless the frontier is complete (`delivered.dominates(F)` — this replica has delivered every
 * known-to-exist dot, so any concurrent successor of a tombstone is already visible), the
 * tombstone is causally stable (`S.contains(I.dot)`), and it has no surviving local successor.
 *
 * [cutFrontier] is republished whenever [deliveredLocal] **or** the matrix clock changes, and the
 * two are published in one view with the state they were computed from (see `recomputeCut`), so
 * reading [delivered]`.value` on each emission sees that cut's delivered vector or a later one,
 * which only ever covers more.
 *
 * ## Loop-until-stable
 *
 * On each cut emission the coordinator calls [Rga.compact] in a loop until it returns `null`.
 * This handles the two-pass chain case: removing a tombstone may unblock a structural
 * predecessor, making it eligible on the next pass. [Quilter.apply] publishes [state] before it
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
 * @param cutFrontier the atomically-published causal-stability cut + frontier from
 *   [Quilter.cutFrontier].
 * @param delivered this replica's contiguous delivered VV from [Quilter.deliveredLocal].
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
 * @see Quilter.deliveredLocal
 * @see WindowPolicy
 */
public class RgaGcCoordinator<V>(
    private val state: StateFlow<Rga<V>>,
    private val cutFrontier: StateFlow<CutFrontier>,
    private val delivered: StateFlow<VersionVector>,
    private val applyCompaction: (Patch<Rga<V>>) -> Unit,
    private val windowPolicy: WindowPolicy = WindowPolicy.never(),
    scope: CoroutineScope,
) : ScopedCloseable(scope) {

    private val gcJob: Job

    /** Exposed internally so tests can verify [close] cancels the GC loop. */
    internal val gcJobForTest: Job get() = gcJob

    init {
        // Re-evaluate GC on EITHER trigger: a [cutFrontier] change (the cut/frontier advanced)
        // OR a [state] change (a new tombstone appeared). A local Remove mints no author dot, so
        // it does not move [delivered] / [cutFrontier] — without observing [state] too, a tombstone
        // applied while the cut already covers it would never be re-considered (the [StateFlow]
        // dedups the unchanged cut). Both triggers read the current cut + delivered fresh.
        // `this.scope` is the owned child scope inherited from ScopedCloseable.
        gcJob = merge(cutFrontier, state)
            .onEach { evaluate() }
            .launchIn(this.scope)
    }

    /**
     * Read the current cut and fresh [delivered] value (consistent with the cut — the replicator
     * updates `deliveredLocal` before publishing `cutFrontier`), log the GC-decision inputs, and
     * run compaction to stable.
     */
    private fun evaluate() {
        val cut = cutFrontier.value
        val deliveredNow = delivered.value
        val frontierComplete = deliveredNow.dominates(cut.frontierMax)
        logger.debug {
            "[rga-gc] cut: stableCut=${cut.stableCut} frontierMax=${cut.frontierMax} " +
                "delivered=$deliveredNow frontierComplete=$frontierComplete"
        }
        compactUntilStable(cut, deliveredNow)
    }

    /**
     * Runs the barrier-gated tombstone GC ([Rga.compact]) and the un-gated history-windowing
     * drop ([windowPolicy]) in a loop until neither yields anything further for this [cut].
     * Handles the two-pass chain-GC case: removing a tombstone may unblock a structural
     * predecessor, making it eligible on the next pass.
     *
     * The frontier-completeness check is **not** applied here: it gates only tombstone GC, and
     * [Rga.compact] already enforces it internally (returning `null` when `delivered` does not
     * dominate `frontierMax`). Windowing must run regardless — it forgets position and relies on
     * reroot-to-HEAD, so it is safe even when the frontier is incomplete (#254). Keeping the gate
     * inside [Rga.compact] is what holds the two paths apart.
     *
     * [Quilter.apply] updates [StateFlow] synchronously via `StateFlow.update`, so
     * `state.value` reflects each compaction before the next loop iteration: each iteration
     * reads fresh state and terminates when nothing further can be compacted (windowing shrinks
     * its own candidate set as it drops the prefix). A callback that leaves [state] unchanged
     * fails the GC job rather than looping on the same compaction.
     */
    private fun compactUntilStable(cut: CutFrontier, delivered: VersionVector) {
        while (true) {
            val current = state.value
            val windowIds = windowPolicy.idsToTruncate(current.sequence, current.tombstones)
            val (_, compactOp) = compactWithWindow(current, cut, delivered, windowIds) ?: run {
                logger.debug { "[rga-gc] nothing to compact at cut=$cut (stable GC + window yield nothing)" }
                return
            }
            logger.debug {
                "[rga-gc] compacting ${compactOp.positions.size} id(s) at " +
                    "stableCut=${cut.stableCut} frontierMax=${cut.frontierMax}"
            }
            applyCompaction(Patch(Rga.empty<V>().apply(compactOp)))
            checkCompactionApplied(state, current)
        }
    }

    /**
     * Merges candidates from the **two separate** compaction paths into one unified
     * [RgaOp.Compact], or `null` if there is nothing to compact:
     *
     * - **Tombstone GC** ([Rga.compact]) — barrier-gated and **position-preserving**. Drops only
     *   tombstoned, causally-stable elements with no surviving local successor (#262/#275). This
     *   path is *never* allowed to drop a live element; the causal-stability barrier is exactly
     *   what keeps a concurrent `Insert(J, after=I)` from being orphaned.
     *
     * - **History windowing** ([windowIds]) — **un-gated and reroot-safe**. Drops the leading
     *   prefix the [windowPolicy] selected, **including live ids** (the convergent `DROP_OLDEST`).
     *   Windowing deliberately *forgets position*, so it does **not** need the causal-stability
     *   gate: reroot-to-HEAD (#254) keeps the retained window reachable, and a concurrent
     *   `Insert(J, after=window-dropped-I)` resurfaces at the window boundary rather than being
     *   lost. The two paths stay separate by design — only the windowing path is gate-free.
     */
    private fun compactWithWindow(
        rga: Rga<V>,
        cut: CutFrontier,
        delivered: VersionVector,
        windowIds: Set<RgaId>,
    ): Pair<Rga<V>, RgaOp.Compact>? {
        val gcPositions = rga.compact(
            stableCut = cut.stableCut,
            frontierMax = cut.frontierMax,
            delivered = delivered,
        )?.second?.positions.orEmpty()
        val liveDropIds = windowIds.intersect(rga.sequence.toSet())
        val livePositions = rga.positionsFor(liveDropIds)
        val allPositions = gcPositions + livePositions
        if (allPositions.isEmpty()) return null
        val compactOp = RgaOp.Compact(allPositions)
        return rga.apply(compactOp) to compactOp
    }
}
