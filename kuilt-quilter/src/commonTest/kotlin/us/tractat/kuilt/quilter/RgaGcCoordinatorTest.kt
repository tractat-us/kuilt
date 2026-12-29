/**
 * Unit tests for [RgaGcCoordinator]. They drive the [CutFrontier] that [Quilter] publishes as a
 * [MutableStateFlow], with no real replicator.
 *
 * All tests use [UnconfinedTestDispatcher] so coroutine launches are eager.
 */
@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package us.tractat.kuilt.quilter

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import us.tractat.kuilt.crdt.Patch
import us.tractat.kuilt.crdt.Rga
import us.tractat.kuilt.crdt.ReplicaId
import us.tractat.kuilt.crdt.RgaId
import us.tractat.kuilt.crdt.RgaOp
import us.tractat.kuilt.crdt.VersionVector
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Captures applied [Patch]es and folds them into a live state flow the coordinator reads. */
private class PatchSink<V>(initial: Rga<V>) {
    val patches = mutableListOf<Patch<Rga<V>>>()
    val stateFlow = MutableStateFlow(initial)

    fun apply(patch: Patch<Rga<V>>) {
        patches += patch
        stateFlow.value = stateFlow.value.piece(patch.delta)
    }
}

class RgaGcCoordinatorTest {

    private val alice = ReplicaId("alice")
    private val carol = ReplicaId("carol")

    private fun vv(vararg pairs: Pair<ReplicaId, Long>): VersionVector = VersionVector.of(mapOf(*pairs))

    // ---- empty cut guard ----

    @Test
    fun doesNotFireAtEmptyCut() = runTest(UnconfinedTestDispatcher()) {
        val sink = PatchSink(Rga.empty<String>())
        val cut = MutableStateFlow(CutFrontier.EMPTY)

        RgaGcCoordinator(
            state = sink.stateFlow,
            cutFrontier = cut,
            applyCompaction = sink::apply,
            scope = backgroundScope,
        )

        testScheduler.advanceUntilIdle()
        assertEquals(0, sink.patches.size, "empty cut, no tombstones → no compaction")
    }

    @Test
    fun doesNotFireWhenNoTombstones() = runTest(UnconfinedTestDispatcher()) {
        val (state0, op) = Rga.empty<String>().insertAfter(alice, RgaId.HEAD, "hello")
        val sink = PatchSink(state0)
        val seqA = op.id.seq
        val cut = MutableStateFlow(CutFrontier.EMPTY)

        RgaGcCoordinator(
            state = sink.stateFlow,
            cutFrontier = cut,
            applyCompaction = sink::apply,
            scope = backgroundScope,
        )

        cut.value = CutFrontier(stableCut = vv(alice to seqA), frontierMax = vv(alice to seqA))
        testScheduler.advanceUntilIdle()

        assertEquals(0, sink.patches.size, "no tombstones → no compaction patch")
    }

    // ---- basic compaction: fires when stableCut covers the tombstone ----

    @Test
    fun firesCompactionWhenStableCovers() = runTest(UnconfinedTestDispatcher()) {
        val (s0, opA) = Rga.empty<String>().insertAfter(alice, RgaId.HEAD, "a")
        val (s1, _) = s0.removeAt(0)!! // tombstone "a"
        val seqA = opA.id.seq

        val sink = PatchSink(s1)
        val cut = MutableStateFlow(CutFrontier.EMPTY)

        RgaGcCoordinator(
            state = sink.stateFlow,
            cutFrontier = cut,
            applyCompaction = sink::apply,
            scope = backgroundScope,
        )

        cut.value = CutFrontier(stableCut = vv(alice to seqA), frontierMax = vv(alice to seqA))
        testScheduler.advanceUntilIdle()

        assertEquals(1, sink.patches.size, "one compaction patch expected")
        assertEquals(emptyList(), sink.stateFlow.value.toList())
        assertTrue(sink.stateFlow.value.tombstones.isEmpty(), "tombstone GC'd")
    }

    @Test
    fun aRemoveOfAnElementNobodyHoldsDoesNotStopCleanUp() = runTest(UnconfinedTestDispatcher()) {
        // Same dot as "a", another Lamport time: the dot is stable, and no such insert exists (#4729).
        val (s0, opA) = Rga.empty<String>().insertAt(alice, 0, "a")
        val stray = RgaOp.Remove<String>(opA.id.copy(lamport = 99L))
        val sink = PatchSink(s0)
        val stable = vv(alice to opA.id.seq)

        RgaGcCoordinator(
            state = sink.stateFlow,
            cutFrontier = MutableStateFlow(CutFrontier(stableCut = stable, frontierMax = stable)),
            applyCompaction = sink::apply,
            scope = backgroundScope,
        )
        sink.stateFlow.value = sink.stateFlow.value.apply(stray)
        testScheduler.advanceUntilIdle()
        assertEquals(0, sink.patches.size, "the stray remove alone gives nothing to collect")

        sink.stateFlow.value = sink.stateFlow.value.apply(RgaOp.Remove(opA.id))
        testScheduler.advanceUntilIdle()

        assertEquals(1, sink.patches.size, "clean-up still runs after it")
    }

    // ---- a write that has not arrived ----

    @Test
    fun collectsWhileAWriteIsOnItsWay() = runTest(UnconfinedTestDispatcher()) {
        // Carol has told of a write that is not here. "I" keeps its place, so that write stands right when it comes (#4829).
        val (s0, opI) = Rga.empty<String>().insertAfter(alice, RgaId.HEAD, "I")
        val (s1, _) = s0.removeAt(0)!!
        val seqI = opI.id.seq

        val sink = PatchSink(s1)
        val cut = MutableStateFlow(CutFrontier.EMPTY)

        RgaGcCoordinator(
            state = sink.stateFlow,
            cutFrontier = cut,
            applyCompaction = sink::apply,
            scope = backgroundScope,
        )

        cut.value = CutFrontier(
            stableCut = vv(alice to seqI),
            frontierMax = vv(alice to seqI, carol to 1L), // known-but-undelivered (carol, 1)
        )
        testScheduler.advanceUntilIdle()

        assertEquals(1, sink.patches.size, "nothing waits for carol's write")
    }

    // ---- chain GC ----

    @Test
    fun collectsAChainOfTombstonesInOnePass() = runTest(UnconfinedTestDispatcher()) {
        // Insert "a", "b" after "a", remove both. "a" goes although "b" stands after it, so both go together.
        val (s0, opA) = Rga.empty<String>().insertAfter(alice, RgaId.HEAD, "a")
        val (s1, opB) = s0.insertAfter(alice, opA.id, "b")
        val (s2, _) = s1.removeAt(0)!! // remove "a"
        val (s3, _) = s2.removeAt(0)!! // remove "b"
        val seqB = opB.id.seq

        val sink = PatchSink(s3)
        val cut = MutableStateFlow(CutFrontier.EMPTY)

        RgaGcCoordinator(
            state = sink.stateFlow,
            cutFrontier = cut,
            applyCompaction = sink::apply,
            scope = backgroundScope,
        )

        cut.value = CutFrontier(stableCut = vv(alice to seqB), frontierMax = vv(alice to seqB))
        testScheduler.advanceUntilIdle()

        val finalState = sink.stateFlow.value
        assertEquals(emptyList(), finalState.toList())
        assertEquals(1, sink.patches.size, "one pass takes the whole chain")
        assertFalse(finalState.tombstones.contains(opA.id), "opA should be GC'd")
        assertFalse(finalState.tombstones.contains(opB.id), "opB should be GC'd")
    }

    // ---- compaction patch bridges correctly ----

    @Test
    fun compactionDeltaIsMinimalRgaContainingCompactOp() = runTest(UnconfinedTestDispatcher()) {
        val (s0, opA) = Rga.empty<String>().insertAfter(alice, RgaId.HEAD, "a")
        val (s1, _) = s0.removeAt(0)!!
        val seqA = opA.id.seq

        val sink = PatchSink(s1)
        val cut = MutableStateFlow(CutFrontier.EMPTY)

        RgaGcCoordinator(
            state = sink.stateFlow,
            cutFrontier = cut,
            applyCompaction = sink::apply,
            scope = backgroundScope,
        )

        cut.value = CutFrontier(stableCut = vv(alice to seqA), frontierMax = vv(alice to seqA))
        testScheduler.advanceUntilIdle()

        val delta = sink.patches.single().delta
        assertEquals(emptyList<String>(), delta.toList(), "minimal Rga with only a Compact op is empty")
        val merged = s1.piece(delta)
        assertEquals(emptyList<String>(), merged.toList())
        assertFalse(merged.tombstones.contains(opA.id), "opA tombstone cleared after piece")
    }

    // ---- WindowPolicy ----

    @Test
    fun neverPolicyReturnsEmptySet() {
        val ids = WindowPolicy.never().idsToTruncate(emptyList(), emptySet())
        assertEquals(emptySet(), ids)
    }

    @Test
    fun windowPolicyTruncatesAdditionalTombstones() = runTest(UnconfinedTestDispatcher()) {
        // A tombstone that is NOT yet causally stable (stableCut does not cover it) is still
        // dropped when the WindowPolicy names it — proving the window path is honoured.
        val (s0, opA) = Rga.empty<String>().insertAfter(alice, RgaId.HEAD, "a")
        val (s1, _) = s0.removeAt(0)!!
        val seqA = opA.id.seq

        val sink = PatchSink(s1)
        val cut = MutableStateFlow(CutFrontier.EMPTY)
        val windowPolicy = WindowPolicy { _, tombstones -> tombstones }

        RgaGcCoordinator(
            state = sink.stateFlow,
            cutFrontier = cut,
            applyCompaction = sink::apply,
            windowPolicy = windowPolicy,
            scope = backgroundScope,
        )

        // stableCut does NOT cover opA.
        cut.value = CutFrontier(stableCut = VersionVector.EMPTY, frontierMax = VersionVector.EMPTY)
        testScheduler.advanceUntilIdle()

        assertEquals(1, sink.patches.size, "WindowPolicy must truncate even when not causally stable")
        assertFalse(sink.stateFlow.value.tombstones.contains(opA.id), "opA dropped by window")
    }

    @Test
    fun neverPolicyDoesNotBlockGcCompaction() = runTest(UnconfinedTestDispatcher()) {
        val (s0, opA) = Rga.empty<String>().insertAfter(alice, RgaId.HEAD, "a")
        val (s1, _) = s0.removeAt(0)!!
        val seqA = opA.id.seq

        val sink = PatchSink(s1)
        val cut = MutableStateFlow(CutFrontier.EMPTY)

        RgaGcCoordinator(
            state = sink.stateFlow,
            cutFrontier = cut,
            applyCompaction = sink::apply,
            windowPolicy = WindowPolicy.never(),
            scope = backgroundScope,
        )

        cut.value = CutFrontier(stableCut = vv(alice to seqA), frontierMax = vv(alice to seqA))
        testScheduler.advanceUntilIdle()

        assertEquals(1, sink.patches.size, "never() policy must still allow causal-stability GC")
    }

    // Lifecycle (close) tests live in RgaGcCoordinatorLifecycleTest via CloseableLifecycleConformanceSuite.
}
